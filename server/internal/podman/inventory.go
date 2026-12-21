package podman

import (
	"context"
	"encoding/json"
	"slices"
	"strconv"
	"strings"
	"time"
)

type Resource struct {
	Context          string   `json:"context"`
	ID               string   `json:"id"`
	Name             string   `json:"name"`
	Owner            string   `json:"owner"`
	Rootless         bool     `json:"rootless"`
	State            string   `json:"state,omitempty"`
	Actions          []string `json:"actions"`
	Image            string   `json:"image,omitempty"`
	ImageID          string   `json:"image_id,omitempty"`
	Digest           string   `json:"digest,omitempty"`
	Health           string   `json:"health,omitempty"`
	Service          string   `json:"service,omitempty"`
	PodID            string   `json:"pod_id,omitempty"`
	CreatedAt        string   `json:"created_at,omitempty"`
	StartedAt        string   `json:"started_at,omitempty"`
	RestartCount     *uint64  `json:"restart_count,omitempty"`
	RestartPolicy    string   `json:"restart_policy,omitempty"`
	ExitCode         *int32   `json:"exit_code,omitempty"`
	StoppedByUser    *bool    `json:"stopped_by_user,omitempty"`
	UptimeSeconds    *uint64  `json:"uptime_seconds,omitempty"`
	MemoryLimitBytes *uint64  `json:"memory_limit_bytes,omitempty"`

	Description  string      `json:"description,omitempty"`
	ActiveState  string      `json:"active_state,omitempty"`
	SubState     string      `json:"sub_state,omitempty"`
	Source       string      `json:"source,omitempty"`
	Scope        string      `json:"scope,omitempty"`
	MemberCount  *int        `json:"member_count,omitempty"`
	ContainerIDs []string    `json:"container_ids,omitempty"`
	Members      []PodMember `json:"members,omitempty"`
	Repository   string      `json:"repository,omitempty"`
	Tag          string      `json:"tag,omitempty"`
	Tags         []string    `json:"tags,omitempty"`
	SizeBytes    *uint64     `json:"size_bytes,omitempty"`
	InUse        *bool       `json:"in_use,omitempty"`
	Driver       string      `json:"driver,omitempty"`
	Mountpoint   string      `json:"mountpoint,omitempty"`
	Mounts       []Mount     `json:"mounts,omitempty"`
	Ports        []Port      `json:"ports,omitempty"`
	Networks     []string    `json:"networks,omitempty"`
	Subnets      []Subnet    `json:"subnets,omitempty"`
}

type Mount struct {
	Type        string `json:"type"`
	Name        string `json:"name,omitempty"`
	Destination string `json:"destination"`
	ReadOnly    bool   `json:"read_only"`
}

type Port struct {
	HostIP        string `json:"host_ip,omitempty"`
	HostPort      uint16 `json:"host_port"`
	ContainerPort uint16 `json:"container_port"`
	Protocol      string `json:"protocol"`
}

type Subnet struct {
	Subnet  string `json:"subnet"`
	Gateway string `json:"gateway,omitempty"`
}

func base(owner Context, id, name string) Resource {
	return Resource{Context: owner.ID, ID: id, Name: textField(name, 255), Owner: owner.Owner, Rootless: owner.UID != 0, Actions: []string{}}
}

type containerRow struct {
	ID        string
	Names     []string
	Image     string
	ImageID   string
	Pod       string
	State     string
	Status    string
	Created   json.RawMessage
	CreatedAt json.RawMessage
	StartedAt json.RawMessage
	Restarts  *uint64
	ExitCode  *int32
	Exited    bool
	Labels    map[string]string
	IsInfra   bool
	Networks  []string
	Mounts    []string
}

func (row containerRow) name() string {
	if len(row.Names) > 0 {
		return row.Names[0]
	}
	return row.ID
}

func (r *Runtime) ps(ctx context.Context, owner Context) ([]containerRow, error) {
	out, err := r.command(ctx, owner, "podman", "ps", "--all", "--no-trunc", "--pod", "--format", "json")
	if err != nil {
		return nil, err
	}
	rows, err := decodeRows[containerRow](out)
	if err != nil {
		return nil, err
	}
	rows = slices.DeleteFunc(rows, func(row containerRow) bool { return !fullID.MatchString(row.ID) })
	return rows, nil
}

func (r *Runtime) inventory(ctx context.Context, owner Context, kind string) ([]Resource, error) {
	switch kind {
	case "containers":
		rows, err := r.ps(ctx, owner)
		if err != nil {
			return nil, err
		}
		units, unitErr := r.units(ctx, owner)
		result := make([]Resource, 0, len(rows))
		for _, row := range rows {
			if !row.IsInfra {
				result = append(result, containerResource(owner, row, units, unitErr == nil))
			}
		}
		return result, nil
	case "services":
		return r.serviceInventory(ctx, owner)
	case "pods":
		return r.podInventory(ctx, owner)
	case "images":
		return r.imageInventory(ctx, owner)
	case "volumes":
		return r.volumeInventory(ctx, owner)
	case "networks":
		return r.networkInventory(ctx, owner)
	default:
		return nil, invalid()
	}
}

func containerResource(owner Context, row containerRow, units []serviceUnit, unitsVerified bool) Resource {
	item := base(owner, row.ID, row.name())
	item.Image = safeImage(row.Image)
	item.ImageID = imageIdentifier(row.ImageID)
	item.State = containerState(row.State)
	item.Health = listedHealth(row.Status)
	if fullID.MatchString(row.Pod) {
		item.PodID = row.Pod
	}
	item.CreatedAt = firstTimestamp(row.CreatedAt, row.Created)
	item.StartedAt = firstTimestamp(row.StartedAt)
	item.RestartCount = row.Restarts
	if row.Exited || item.State == "exited" || item.State == "stopped" {
		item.ExitCode = row.ExitCode
	}
	if isImmichComposeContainer(row) {
		if unitsVerified {
			item.Service = immichComposeService(owner, row, units)
		}
		return item
	}
	if composeManaged(row.Labels) {
		return item
	}
	unit, suspect := associatedUnit(units, "containers", row.ID, row.name(), row.Labels[systemdLabel])
	if unit != nil && unitMatchesContext(owner, *unit) {
		item.Service = unit.ID
		if serviceAllowed(owner, *unit, false) && !protectedWorkload(item.Name, item.Image) {
			item.Actions = serviceActions(*unit)
		}
	} else if unit == nil && unitsVerified && !suspect && item.PodID == "" && !row.IsInfra &&
		!protectedWorkload(item.Name, item.Image) && (slices.Contains(owner.ContainerActions, row.ID) || resourceManagement(owner)) {
		item.Actions = lifecycleActions(item.State)
		if resourceManagement(owner) {
			switch item.State {
			case "running":
				item.Actions = append(item.Actions, "pause")
			case "paused":
				item.Actions = append(item.Actions, "resume")
			case "created", "configured", "initialized", "exited", "stopped":
				item.Actions = append(item.Actions, "remove")
			}
		}
	}
	return item
}

type inspectContainer struct {
	ID           string
	Name         string
	Image        string
	ImageName    string
	ImageDigest  string
	Pod          string
	Created      json.RawMessage
	RestartCount *uint64
	IsInfra      bool
	Dependencies []string
	State        struct {
		Status        string
		Running       bool
		ExitCode      *int32
		StoppedByUser *bool
		StartedAt     json.RawMessage
		Health        healthState
		Healthcheck   healthState
	}
	Config struct {
		Labels      map[string]string
		Healthcheck *struct {
			Test []string
		}
	}
	HostConfig struct {
		Memory        int64
		AutoRemove    bool
		RestartPolicy struct{ Name string }
	}
	NetworkSettings struct {
		Ports map[string][]struct {
			HostIP   string
			HostPort string
		}
		Networks map[string]json.RawMessage
	}
	Mounts []struct {
		Type, Name, Destination string
		RW                      *bool
	}
}

type healthState struct{ Status string }

func (r *Runtime) inspectContainer(ctx context.Context, owner Context, id string) (inspectContainer, error) {
	var empty inspectContainer
	out, err := r.command(ctx, owner, "podman", "container", "inspect", "--", id)
	if err != nil {
		return empty, err
	}
	rows, err := decodeRows[inspectContainer](out)
	if err != nil {
		return empty, err
	}
	if len(rows) != 1 || rows[0].ID != id {
		return empty, absent()
	}
	return rows[0], nil
}

func (r *Runtime) containerDetail(ctx context.Context, owner Context, id string) (Resource, error) {
	row, err := r.inspectContainer(ctx, owner, id)
	if err != nil {
		return Resource{}, err
	}
	units, unitErr := r.units(ctx, owner)
	item := containerResource(owner, row.toListRow(), units, unitErr == nil)
	item.Digest = imageIdentifier(row.ImageDigest)
	item.StartedAt = firstTimestamp(row.State.StartedAt)
	item.RestartCount = row.RestartCount
	switch row.HostConfig.RestartPolicy.Name {
	case "no", "on-failure", "always", "unless-stopped", "none":
		item.RestartPolicy = row.HostConfig.RestartPolicy.Name
	}
	item.StoppedByUser = row.State.StoppedByUser
	if item.State == "exited" || item.State == "stopped" {
		item.ExitCode = row.State.ExitCode
	}
	if row.State.Running {
		if started, err := time.Parse(time.RFC3339Nano, item.StartedAt); err == nil {
			age := time.Since(started)
			if age >= 0 {
				seconds := uint64(age / time.Second)
				item.UptimeSeconds = &seconds
			}
		}
	}
	if row.HostConfig.Memory > 0 {
		limit := uint64(row.HostConfig.Memory)
		item.MemoryLimitBytes = &limit
	}
	item.Health = checkedHealth(row.State.Health.Status)
	if item.Health == "" {
		item.Health = checkedHealth(row.State.Healthcheck.Status)
	}
	for _, mount := range row.Mounts {
		if len(item.Mounts) == 64 {
			break
		}
		if mount.Type == "volume" || mount.Type == "bind" || mount.Type == "tmpfs" || mount.Type == "image" {
			item.Mounts = append(item.Mounts, Mount{mount.Type, textField(mount.Name, 255), textField(mount.Destination, 512), mount.RW != nil && !*mount.RW})
		}
	}
	for _, name := range sortedKeys(row.NetworkSettings.Networks) {
		if len(item.Networks) == 64 {
			break
		}
		if resourceName.MatchString(name) {
			item.Networks = append(item.Networks, name)
		}
	}
	for _, key := range sortedKeys(row.NetworkSettings.Ports) {
		port, protocol, ok := strings.Cut(key, "/")
		number, err := strconv.ParseUint(port, 10, 16)
		if !ok || err != nil || number == 0 || protocol != "tcp" && protocol != "udp" && protocol != "sctp" {
			continue
		}
		for _, binding := range row.NetworkSettings.Ports[key] {
			host, err := strconv.ParseUint(binding.HostPort, 10, 16)
			if err == nil && len(item.Ports) < 64 {
				item.Ports = append(item.Ports, Port{textField(binding.HostIP, 64), uint16(host), uint16(number), protocol})
			}
		}
	}
	return item, nil
}

func (row inspectContainer) toListRow() containerRow {
	return containerRow{
		ID: row.ID, Names: []string{strings.TrimPrefix(row.Name, "/")}, Image: row.ImageName,
		ImageID: row.Image, Pod: row.Pod, State: row.State.Status, Created: row.Created, Labels: row.Config.Labels, IsInfra: row.IsInfra,
	}
}

func containerState(value string) string {
	switch strings.ToLower(value) {
	case "running", "created", "initialized", "exited", "stopped", "paused", "removing", "stopping", "configured", "restarting", "dead", "failed":
		return strings.ToLower(value)
	default:
		return "unknown"
	}
}

func checkedHealth(value string) string {
	switch strings.ToLower(value) {
	case "healthy", "unhealthy", "starting":
		return strings.ToLower(value)
	default:
		return ""
	}
}

func listedHealth(status string) string {
	for _, health := range []string{"healthy", "unhealthy", "starting"} {
		if strings.HasSuffix(strings.TrimSpace(strings.ToLower(status)), "("+health+")") {
			return health
		}
	}
	return ""
}

func lifecycleActions(state string) []string {
	switch state {
	case "running", "active", "degraded":
		return []string{"stop", "restart"}
	case "stopped", "exited", "inactive", "created", "initialized", "configured", "failed", "dead":
		return []string{"start"}
	default:
		return []string{}
	}
}

func firstTimestamp(values ...json.RawMessage) string {
	for _, value := range values {
		var str string
		if err := json.Unmarshal(value, &str); err == nil && str != "" {
			for _, layout := range []string{time.RFC3339Nano, "2006-01-02 15:04:05.999999999 -0700 MST", "2006-01-02 15:04:05 -0700", "2006-01-02 15:04:05Z07:00"} {
				if t, err := time.Parse(layout, str); err == nil && !t.IsZero() && t.Year() >= 1970 {
					return t.UTC().Format(time.RFC3339Nano)
				}
			}
		}
		var seconds int64
		if err := json.Unmarshal(value, &seconds); err == nil && seconds > 0 && seconds < 10_000_000_000 {
			return time.Unix(seconds, 0).UTC().Format(time.RFC3339)
		}
	}
	return ""
}

func imageIdentifier(value string) string {
	hash := strings.TrimPrefix(value, "sha256:")
	if fullID.MatchString(hash) {
		return value
	}
	return ""
}

func safeImage(value string) string {
	if strings.Contains(value, "://") || strings.ContainsAny(value, "\t\r\n ") {
		return ""
	}
	if strings.Contains(value, "@") {
		_, digest, _ := strings.Cut(value, "@")
		if !strings.HasPrefix(digest, "sha256:") || imageIdentifier(digest) == "" {
			return ""
		}
	}
	return textField(value, 512)
}

func (r *Runtime) containerAction(ctx context.Context, owner Context, req Request) (Resource, error) {
	current, err := r.inspectContainer(ctx, owner, req.ID)
	if err != nil {
		return Resource{}, err
	}
	units, err := r.units(ctx, owner)
	if err != nil {
		return Resource{}, err
	}
	row := current.toListRow()
	item := containerResource(owner, row, units, true)
	if !slices.Contains(item.Actions, req.Action) {
		return Resource{}, denied()
	}
	if item.Service != "" {
		if _, err := r.serviceAction(ctx, owner, item.Service, req.Action); err != nil {
			return Resource{}, err
		}
		// Quadlet can recreate the container, invalidating its old ID.
		rows, err := r.ps(ctx, owner)
		if err != nil {
			return Resource{}, conflict()
		}
		for _, after := range rows {
			fresh := containerResource(owner, after, units, true)
			if fresh.Name == item.Name && fresh.Service == item.Service && verifiesAction(req.Action, fresh.State) {
				return fresh, nil
			}
		}
		if req.Action == "stop" && !slices.ContainsFunc(rows, func(after containerRow) bool { return after.name() == item.Name }) {
			item.State, item.Actions = "stopped", []string{}
			return item, nil
		}
		return Resource{}, conflict()
	}
	if current.HostConfig.AutoRemove || len(current.Dependencies) != 0 {
		return Resource{}, denied()
	}
	verb := req.Action
	if req.Action == "remove" {
		verb = "rm"
	} else if req.Action == "resume" {
		verb = "unpause"
	}
	if _, err := r.command(ctx, owner, "podman", "container", verb, "--", item.ID); err != nil {
		return Resource{}, conflict()
	}
	if req.Action == "remove" {
		rows, err := r.ps(ctx, owner)
		if err != nil || slices.ContainsFunc(rows, func(row containerRow) bool { return row.ID == item.ID }) {
			return Resource{}, conflict()
		}
		item.State, item.Actions = "removed", []string{}
		return item, nil
	}
	after, err := r.containerDetail(ctx, owner, item.ID)
	if err != nil || !verifiesAction(req.Action, after.State) || req.Action == "restart" && after.StartedAt == firstTimestamp(current.State.StartedAt) {
		return Resource{}, conflict()
	}
	return after, nil
}

func verifiesAction(action, state string) bool {
	if action == "pause" {
		return state == "paused"
	}
	if action == "stop" {
		return state == "stopped" || state == "exited" || state == "inactive"
	}
	return state == "running" || state == "active"
}
