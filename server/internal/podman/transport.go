package podman

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

const (
	SocketPath   = "/run/nexora-podman.sock"
	PolicyPath   = "/etc/nexora/podman/contexts.json"
	MaxResponse  = 4 << 20
	maxRequest   = 4096
	maxCLIOutput = 8 << 20
)

const podmanPath = "/usr/bin/podman"

type Caller interface {
	Handle(context.Context, Request) (any, error)
}

type Policy struct {
	Contexts []Context `json:"contexts"`
}

var contextIDPattern = regexp.MustCompile(`^[a-z][a-z0-9-]{0,31}$`)
var ownerPattern = regexp.MustCompile(`^[a-z_][a-z0-9_-]{0,31}$`)
var servicePattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.@-]{0,191}\.service$`)
var fullIDPattern = regexp.MustCompile(`^[a-f0-9]{64}$`)

func ValidContextID(id string) bool {
	return contextIDPattern.MatchString(id)
}

func ValidResourceID(kind, id string) bool {
	switch kind {
	case "services":
		return servicePattern.MatchString(id) && isConcreteService(id)
	case "containers", "pods", "networks":
		return fullIDPattern.MatchString(id)
	case "images":
		return imageIdentifier(id) == id && id != ""
	case "volumes":
		return resourceName.MatchString(id)
	}
	return false
}

func ReadPolicy(reader io.Reader) (Policy, error) {
	data, err := io.ReadAll(io.LimitReader(reader, 65537))
	var policy Policy
	if err != nil || len(data) > 65536 || decode(data, &policy) != nil || policy.Contexts == nil || len(policy.Contexts) > 8 {
		return Policy{}, errors.New("invalid Podman contexts policy")
	}
	contexts := make(map[string]bool)
	owners := make(map[int]bool)
	for _, config := range policy.Contexts {
		if !ValidContextID(config.ID) || !ownerPattern.MatchString(config.Owner) ||
			config.UID < 0 || uint64(config.UID) >= 1<<32-1 || config.UID == 65534 || (config.UID == 0) != (config.Owner == "root") ||
			config.Owner == "nexora" || contexts[config.ID] || owners[config.UID] {
			return Policy{}, errors.New("invalid or duplicate Podman owner context")
		}
		if config.ManageResources && config.UID == 0 {
			return Policy{}, errors.New("resource management requires a rootless owner")
		}
		for _, ids := range [][]string{config.ContainerActions, config.PodActions} {
			if !validList(ids, fullIDPattern) {
				return Policy{}, errors.New("invalid immutable container or pod allowlist")
			}
		}
		for _, names := range [][]string{config.ServiceActions, config.UpdateServices} {
			if !validList(names, servicePattern) {
				return Policy{}, errors.New("invalid concrete service allowlist")
			}
		}
		contexts[config.ID], owners[config.UID] = true, true
	}
	return policy, nil
}

func validList(values []string, pattern *regexp.Regexp) bool {
	if len(values) > 128 {
		return false
	}
	seen := make(map[string]bool)
	for _, value := range values {
		if !pattern.MatchString(value) || seen[value] {
			return false
		}
		seen[value] = true
	}
	return true
}

func OpenPolicy(path string) (Policy, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path {
		return Policy{}, errors.New("Podman policy path must be absolute and canonical")
	}
	for dir := filepath.Dir(path); dir != "/"; dir = filepath.Dir(dir) {
		info, err := os.Lstat(dir)
		if err != nil || !info.IsDir() || !rootOwned(info) {
			return Policy{}, errors.New("Podman policy path must use root-owned directories")
		}
	}
	fd, err := unix.Open(path, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_CLOEXEC|unix.O_NONBLOCK, 0)
	if err != nil {
		return Policy{}, errors.New("could not open Podman contexts policy")
	}
	file := os.NewFile(uintptr(fd), path)
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || !rootOwned(info) || info.Mode().Perm() != 0600 {
		return Policy{}, errors.New("Podman policy must be a root-owned mode 0600 file")
	}
	return ReadPolicy(file)
}

func rootOwned(info os.FileInfo) bool {
	stat, ok := info.Sys().(*syscall.Stat_t)
	return ok && stat.Uid == 0 && info.Mode().Perm()&0022 == 0
}

func Installed() bool {
	info, err := os.Stat(podmanPath)
	return err == nil && info.Mode().IsRegular() && info.Mode().Perm()&0111 != 0
}

func RunCommand(ctx context.Context, owner Context, program string, args ...string) ([]byte, error) {
	paths := map[string]string{
		"podman": podmanPath, "systemctl": "/usr/bin/systemctl", "journalctl": "/usr/bin/journalctl",
		"skopeo": "/usr/bin/skopeo", "curl": "/usr/bin/curl", "du": "/usr/bin/du", "df": "/usr/bin/df",
	}
	path, ok := paths[program]
	if !ok || owner.UID == 0 && (program == "skopeo" || program == "curl" || program == "du" || program == "df") {
		return nil, errors.New("unknown Podman helper program")
	}
	account, err := user.LookupId(strconv.Itoa(owner.UID))
	if err != nil || account.Username != owner.Owner || !filepath.IsAbs(account.HomeDir) {
		return nil, errors.New("configured owner no longer matches the local account")
	}
	gid, err := strconv.ParseUint(account.Gid, 10, 32)
	if err != nil {
		return nil, errors.New("invalid owner group")
	}
	systemGroups, err := account.GroupIds()
	if err != nil || len(systemGroups) > 64 {
		return nil, errors.New("invalid owner groups")
	}
	groups := make([]uint32, 0, len(systemGroups))
	for _, group := range systemGroups {
		number, err := strconv.ParseUint(group, 10, 32)
		if err != nil {
			return nil, errors.New("invalid owner group")
		}
		groups = append(groups, uint32(number))
	}
	cmd := exec.CommandContext(ctx, path, args...)
	cmd.Dir = account.HomeDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if os.Geteuid() == 0 {
		cmd.SysProcAttr.Credential = &syscall.Credential{Uid: uint32(owner.UID), Gid: uint32(gid), Groups: groups}
	} else if owner.UID != os.Geteuid() {
		return nil, errors.New("a local registry check cannot switch Linux users")
	}
	cmd.Env = []string{"PATH=/usr/bin", "LANG=C.UTF-8", "HOME=" + account.HomeDir,
		"USER=" + owner.Owner, "LOGNAME=" + owner.Owner, "SYSTEMD_COLORS=0", "SYSTEMD_PAGER=cat"}
	if owner.UID != 0 {
		runtimeDir := "/run/user/" + strconv.Itoa(owner.UID)
		info, err := os.Lstat(runtimeDir)
		if err != nil || !info.IsDir() {
			return nil, errors.New("the owner user manager is unavailable")
		}
		stat, ok := info.Sys().(*syscall.Stat_t)
		if !ok || stat.Uid != uint32(owner.UID) || info.Mode().Perm()&0022 != 0 {
			return nil, errors.New("the owner runtime directory is unsafe")
		}
		cmd.Env = append(cmd.Env, "XDG_RUNTIME_DIR="+runtimeDir, "DBUS_SESSION_BUS_ADDRESS=unix:path="+runtimeDir+"/bus")
	}
	cmd.Cancel = func() error {
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	cmd.WaitDelay = 2 * time.Second
	var output bytes.Buffer
	var diagnostic bytes.Buffer
	cmd.Stdout = &limitedOutput{buffer: &output, remaining: maxCLIOutput}
	if program == "podman" && len(args) >= 2 && args[0] == "container" && args[1] == "logs" {
		cmd.Stderr = cmd.Stdout
	}
	if program == "skopeo" {
		cmd.Stderr = &limitedOutput{buffer: &diagnostic, remaining: 4096}
	}
	if err := cmd.Run(); err != nil {
		if program == "skopeo" {
			detail := strings.ToLower(diagnostic.String())
			switch {
			case strings.Contains(detail, "unauthorized"), strings.Contains(detail, "authentication required"),
				strings.Contains(detail, "invalid username/password"), strings.Contains(detail, " 401 "):
				return nil, &Error{Code: "registry_authentication", Message: "The registry denied authentication."}
			case strings.Contains(detail, "too many requests"), strings.Contains(detail, " 429 "):
				return nil, &Error{Code: "registry_rate_limit", Message: "The registry rate limit was reached."}
			}
			return nil, &Error{Code: "registry_unavailable", Message: "The registry manifest could not be read."}
		}
		return nil, err
	}
	return output.Bytes(), nil
}

type limitedOutput struct {
	buffer    *bytes.Buffer
	remaining int
}

func (w *limitedOutput) Write(data []byte) (int, error) {
	if len(data) > w.remaining {
		return 0, errors.New("Podman helper output exceeded its limit")
	}
	w.remaining -= len(data)
	return w.buffer.Write(data)
}

type frame struct {
	Data     json.RawMessage `json:"data,omitempty"`
	Error    string          `json:"error,omitempty"`
	Progress string          `json:"progress,omitempty"`
}

type progressKey struct{}

func ReportProgress(ctx context.Context, stage string) {
	callback, _ := ctx.Value(progressKey{}).(func(string))
	if callback != nil {
		callback(stage)
	}
}

func ServeBroker(ctx context.Context, listener net.Listener, runtime Caller) error {
	defer listener.Close()
	stop := context.AfterFunc(ctx, func() { listener.Close() })
	defer stop()
	slots := make(chan struct{}, 8)
	mutation := make(chan struct{}, 1)
	for {
		connection, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		select {
		case slots <- struct{}{}:
			go func() {
				defer func() { <-slots }()
				serveRequest(ctx, connection, runtime, mutation)
			}()
		default:
			connection.Close()
		}
	}
}

func serveRequest(ctx context.Context, connection net.Conn, runtime Caller, mutation chan struct{}) {
	defer connection.Close()
	_ = connection.SetReadDeadline(time.Now().Add(2 * time.Second))
	scanner := bufio.NewScanner(connection)
	scanner.Buffer(make([]byte, 1024), maxRequest)
	var request Request
	encoder := json.NewEncoder(connection)
	if !scanner.Scan() || decode(scanner.Bytes(), &request) != nil {
		_ = connection.SetWriteDeadline(time.Now().Add(time.Second))
		_ = encoder.Encode(frame{Error: "invalid_request"})
		return
	}
	if request.Operation == "action" || request.Operation == "update_apply" {
		select {
		case mutation <- struct{}{}:
			defer func() { <-mutation }()
		default:
			_ = connection.SetWriteDeadline(time.Now().Add(time.Second))
			_ = encoder.Encode(frame{Error: "conflict"})
			return
		}
	}
	duration := requestTimeout(request)
	ctx, cancel := context.WithTimeout(ctx, duration)
	defer cancel()
	_ = connection.SetWriteDeadline(time.Now().Add(duration + 2*time.Second))
	ctx = context.WithValue(ctx, progressKey{}, func(stage string) {
		_ = encoder.Encode(frame{Progress: stage})
	})
	result, err := runtime.Handle(ctx, request)
	if err != nil {
		code := "unavailable"
		var serviceError *Error
		if errors.As(err, &serviceError) {
			code = serviceError.Code
		}
		_ = encoder.Encode(frame{Error: code})
		return
	}
	data, err := json.Marshal(result)
	if err != nil || len(data) > MaxResponse-4096 {
		_ = encoder.Encode(frame{Error: "unavailable"})
		return
	}
	_ = encoder.Encode(frame{Data: data})
}

func requestTimeout(request Request) time.Duration {
	switch request.Operation {
	case "update_apply":
		return 5 * time.Minute
	case "registry_scan":
		return 3 * time.Minute
	case "update_submit", "update_status":
		return 20 * time.Second
	case "action":
		if request.Kind == "images" && request.Action == "pull" {
			return 4*time.Minute + 10*time.Second
		}
		return 60 * time.Second
	case "update_check":
		return 30 * time.Second
	default:
		return 10 * time.Second
	}
}

type SocketClient struct {
	Path string
}

func (client SocketClient) Call(ctx context.Context, request Request, progress func(string)) (json.RawMessage, error) {
	path := client.Path
	if path == "" {
		path = SocketPath
	}
	dialer := net.Dialer{Timeout: 2 * time.Second}
	connection, err := dialer.DialContext(ctx, "unix", path)
	if err != nil {
		if request.Operation == "status" && errors.Is(err, os.ErrNotExist) && !Installed() {
			return json.Marshal(Status{Contexts: []RuntimeContext{}})
		}
		return nil, &Error{Code: "podman_broker_unavailable"}
	}
	defer connection.Close()
	stop := context.AfterFunc(ctx, func() { connection.Close() })
	defer stop()
	_ = connection.SetDeadline(time.Now().Add(requestTimeout(request) + 3*time.Second))
	if err := json.NewEncoder(connection).Encode(request); err != nil {
		return nil, &Error{Code: "unavailable"}
	}
	scanner := bufio.NewScanner(io.LimitReader(connection, MaxResponse+16384))
	scanner.Buffer(make([]byte, 4096), MaxResponse)
	for scanner.Scan() {
		var response frame
		if err := decode(scanner.Bytes(), &response); err != nil {
			break
		}
		if response.Error != "" {
			return nil, &Error{Code: response.Error}
		}
		if response.Progress != "" {
			if progress != nil {
				progress(response.Progress)
			}
			continue
		}
		if len(response.Data) != 0 {
			return response.Data, nil
		}
		break
	}
	return nil, &Error{Code: "unavailable"}
}

func decode(data []byte, destination any) error {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(destination); err != nil {
		return err
	}
	if err := decoder.Decode(new(any)); !errors.Is(err, io.EOF) {
		return fmt.Errorf("expected exactly one JSON value")
	}
	return nil
}
