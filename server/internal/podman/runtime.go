package podman

import (
	"context"
	"encoding/json"
	"regexp"
	"slices"
	"strings"
	"time"
)

const maxInventory = 512
const maxCLIBytes = 4 << 20

var fullID = regexp.MustCompile(`^[a-f0-9]{64}$`)
var contextID = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$`)
var unitID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.@:-]{0,180}\.service$`)
var resourceName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,254}$`)

type Request struct {
	Operation string `json:"operation"`
	Context   string `json:"context,omitempty"`
	Kind      string `json:"kind,omitempty"`
	ID        string `json:"id,omitempty"`
	Action    string `json:"action,omitempty"`
}

// Context is supplied by local, trusted configuration. The status endpoint uses a separate DTO.
type Context struct {
	ID               string   `json:"id"`
	Owner            string   `json:"owner"`
	UID              int      `json:"uid"`
	ContainerActions []string `json:"container_actions,omitempty"`
	PodActions       []string `json:"pod_actions,omitempty"`
	ServiceActions   []string `json:"service_actions,omitempty"`
	UpdateServices   []string `json:"update_services,omitempty"`
}

type RuntimeContext struct {
	ID       string `json:"id"`
	Owner    string `json:"owner"`
	Rootless bool   `json:"rootless"`
}

type Status struct {
	Installed bool             `json:"installed"`
	Contexts  []RuntimeContext `json:"contexts"`
}

type Error struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func (e *Error) Error() string { return e.Message }

func invalid() *Error { return &Error{"invalid_request", "Invalid Podman request."} }
func unavailable() *Error {
	return &Error{"unavailable", "Podman information is unavailable in this context."}
}
func absent() *Error {
	return &Error{"not_found", "The Podman resource is unavailable or no longer exists."}
}
func denied() *Error {
	return &Error{"forbidden", "This operation is not authorized for the resource."}
}
func conflict() *Error {
	return &Error{"conflict", "The operation could not be verified. Refresh the resource before retrying."}
}

type Runner func(ctx context.Context, owner Context, program string, args ...string) ([]byte, error)

type Runtime struct {
	Contexts  []Context
	Run       Runner
	Installed func() bool
	Progress  func(context.Context, string)
}

func (r *Runtime) Handle(ctx context.Context, req Request) (any, error) {
	installed := r.Installed != nil && r.Installed()
	if req.Operation == "status" {
		contexts := make([]RuntimeContext, 0, len(r.Contexts))
		for _, owner := range r.Contexts {
			if contextID.MatchString(owner.ID) {
				contexts = append(contexts, RuntimeContext{owner.ID, owner.Owner, owner.UID != 0})
			}
		}
		return Status{installed, contexts}, nil
	}
	if !installed {
		return nil, &Error{"podman_not_installed", "Podman is not installed."}
	}
	ownerIndex := slices.IndexFunc(r.Contexts, func(c Context) bool { return c.ID == req.Context })
	if !contextID.MatchString(req.Context) || ownerIndex < 0 {
		return nil, &Error{"context_unavailable", "This Podman context is not configured."}
	}
	owner := r.Contexts[ownerIndex]
	switch req.Operation {
	case "inventory":
		if req.ID != "" || req.Action != "" {
			return nil, invalid()
		}
		return r.inventory(ctx, owner, req.Kind)
	case "detail", "stats", "logs", "action", "update_check", "update_apply":
		if req.Operation != "action" && req.Action != "" {
			return nil, invalid()
		}
		if (req.Kind == "containers" || req.Kind == "pods") && !fullID.MatchString(req.ID) {
			return nil, invalid()
		}
		if req.Kind == "services" && !isConcreteService(req.ID) {
			return nil, invalid()
		}
	default:
		return nil, invalid()
	}

	switch req.Operation {
	case "detail":
		switch req.Kind {
		case "containers":
			return r.containerDetail(ctx, owner, req.ID)
		case "pods":
			return r.podDetail(ctx, owner, req.ID)
		case "services":
			return r.serviceDetail(ctx, owner, req.ID)
		}
	case "stats":
		if req.Kind == "containers" {
			return r.containerStats(ctx, owner, req.ID)
		}
	case "logs":
		if req.Kind == "containers" || req.Kind == "services" {
			return r.logs(ctx, owner, req.Kind, req.ID)
		}
	case "action":
		if req.Action != "start" && req.Action != "stop" && req.Action != "restart" {
			return nil, invalid()
		}
		switch req.Kind {
		case "containers":
			return r.containerAction(ctx, owner, req)
		case "pods":
			return r.podAction(ctx, owner, req)
		case "services":
			return r.serviceAction(ctx, owner, req.ID, req.Action)
		}
	case "update_check", "update_apply":
		if req.Kind == "containers" {
			return r.update(ctx, owner, req.ID, req.Operation == "update_apply")
		}
	}
	return nil, invalid()
}

func (r *Runtime) command(ctx context.Context, owner Context, program string, args ...string) ([]byte, error) {
	if r.Run == nil {
		return nil, unavailable()
	}
	timeout := 12 * time.Second
	switch {
	case program == "podman" && len(args) > 0 && args[0] == "auto-update":
		if slices.Contains(args, "--dry-run") {
			timeout = 20 * time.Second
		} else {
			timeout = 3*time.Minute + 30*time.Second
		}
	case program == "podman" && len(args) > 1 && isLifecycle(args[1]),
		program == "systemctl" && len(args) > 1 && slices.ContainsFunc(args, isLifecycle):
		timeout = 90 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	out, err := r.Run(ctx, owner, program, args...)
	if err != nil || len(out) > maxCLIBytes {
		return nil, unavailable()
	}
	return out, nil
}

func isLifecycle(arg string) bool { return arg == "start" || arg == "stop" || arg == "restart" }

func decodeRows[T any](out []byte) ([]T, error) {
	var rows []T
	if err := json.Unmarshal(out, &rows); err != nil || len(rows) > maxInventory {
		return nil, unavailable()
	}
	if rows == nil {
		rows = []T{}
	}
	return rows, nil
}

func textField(value string, maxRunes int) string {
	var b strings.Builder
	n := 0
	for _, ch := range value {
		if ch < 32 || ch >= 127 && ch <= 159 || ch >= 0x202a && ch <= 0x202e || ch >= 0x2066 && ch <= 0x2069 {
			continue
		}
		if n == maxRunes {
			break
		}
		b.WriteRune(ch)
		n++
	}
	return b.String()
}

func isConcreteService(name string) bool {
	return unitID.MatchString(name) && !strings.HasSuffix(name, "@.service")
}

func safeService(name string) bool {
	if !isConcreteService(name) {
		return false
	}
	name = strings.ToLower(name)
	for _, prefix := range []string{"nexora", "netbird", "systemd-", "user@", "dbus", "polkit", "sshd", "ssh.", "podman.", "podman-auto-update", "nftables", "firewalld", "networkmanager"} {
		if strings.HasPrefix(name, prefix) {
			return false
		}
	}
	return true
}

func protectedWorkload(name, image string) bool {
	image = image[strings.LastIndexByte(image, '/')+1:]
	image, _, _ = strings.Cut(image, ":")
	// Ordinary Quadlet containers use systemd-<container-name>.
	name = strings.TrimPrefix(strings.ToLower(name), "systemd-")
	for _, candidate := range []string{name, image} {
		candidate = strings.ToLower(candidate)
		for _, prefix := range []string{"nexora", "netbird", "sshd", "openssh", "dbus", "systemd", "polkit", "nftables", "firewalld"} {
			if candidate == prefix || strings.HasPrefix(candidate, prefix+"-") || strings.HasPrefix(candidate, prefix+"_") {
				return true
			}
		}
	}
	return false
}
