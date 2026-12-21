package podman

import (
	"context"
	"encoding/json"
	"maps"
	"net/netip"
	"slices"
	"strings"
)

func sortedKeys[V any](entries map[string]V) []string { return slices.Sorted(maps.Keys(entries)) }

type PodMember struct {
	ID    string `json:"id"`
	Name  string `json:"name"`
	State string `json:"state"`
}

type podRow struct {
	ID, Name, Status, State, InfraID string
	Labels                           map[string]string
	Containers                       []struct {
		ID, Names, Status string
	}
}

func (r *Runtime) pods(ctx context.Context, owner Context) ([]podRow, error) {
	out, err := r.command(ctx, owner, "podman", "pod", "ps", "--no-trunc", "--format", "json")
	if err != nil {
		return nil, err
	}
	rows, err := decodeRows[podRow](out)
	if err != nil {
		return nil, err
	}
	return slices.DeleteFunc(rows, func(row podRow) bool { return !fullID.MatchString(row.ID) }), nil
}

func podResource(owner Context, row podRow, containers []containerRow, units []serviceUnit, verified bool) Resource {
	item := base(owner, row.ID, row.Name)
	item.State = podState(row.Status)
	if item.State == "unknown" {
		item.State = podState(row.State)
	}
	for _, row := range row.Containers {
		if fullID.MatchString(row.ID) {
			item.ContainerIDs = append(item.ContainerIDs, row.ID)
		}
	}
	if len(item.ContainerIDs) == 0 {
		for _, container := range containers {
			if container.Pod == row.ID {
				item.ContainerIDs = append(item.ContainerIDs, container.ID)
			}
		}
	}
	count := len(item.ContainerIDs)
	item.MemberCount = &count

	protected := protectedWorkload(item.Name, "") || slices.ContainsFunc(containers, func(container containerRow) bool {
		return (container.Pod == row.ID || slices.Contains(item.ContainerIDs, container.ID)) &&
			(protectedWorkload(container.name(), container.Image) || composeManaged(container.Labels))
	})
	protected = protected || composeManaged(row.Labels)
	unit, suspect := associatedUnit(units, "pods", row.ID, row.Name, row.Labels[systemdLabel])
	if unit != nil && unitMatchesContext(owner, *unit) {
		item.Service = unit.ID
		if verified && !protected && serviceAllowed(owner, *unit, false) {
			item.Actions = serviceActions(*unit)
		}
	} else if unit == nil && verified && !suspect && !protected &&
		(slices.Contains(owner.PodActions, row.ID) || resourceManagement(owner)) {
		for _, member := range containers {
			managed, uncertain := associatedUnit(units, "containers", member.ID, member.name(), member.Labels[systemdLabel])
			if member.Pod == row.ID && (managed != nil || uncertain) {
				return item
			}
		}
		item.Actions = lifecycleActions(item.State)
		if resourceManagement(owner) && (item.State == "created" || item.State == "exited" || item.State == "stopped") {
			item.Actions = append(item.Actions, "remove")
		}
	}
	return item
}

func podState(value string) string {
	switch strings.ToLower(value) {
	case "running", "created", "exited", "stopped", "paused", "degraded", "dead", "error":
		return strings.ToLower(value)
	default:
		return "unknown"
	}
}

func (r *Runtime) podInventory(ctx context.Context, owner Context) ([]Resource, error) {
	rows, err := r.pods(ctx, owner)
	if err != nil {
		return nil, err
	}
	containers, containerErr := r.ps(ctx, owner)
	units, unitErr := r.units(ctx, owner)
	result := make([]Resource, 0, len(rows))
	for _, row := range rows {
		result = append(result, podResource(owner, row, containers, units, unitErr == nil && containerErr == nil))
	}
	return result, nil
}

func (r *Runtime) podDetail(ctx context.Context, owner Context, id string) (Resource, error) {
	pods, err := r.pods(ctx, owner)
	if err != nil {
		return Resource{}, err
	}
	for _, pod := range pods {
		if pod.ID != id {
			continue
		}
		containers, containerErr := r.ps(ctx, owner)
		units, unitErr := r.units(ctx, owner)
		item := podResource(owner, pod, containers, units, containerErr == nil && unitErr == nil)
		for _, member := range pod.Containers {
			if fullID.MatchString(member.ID) && len(item.Members) < maxInventory {
				item.Members = append(item.Members, PodMember{member.ID, textField(member.Names, 255), containerState(member.Status)})
			}
		}
		if len(item.Members) == 0 {
			for _, member := range containers {
				if member.Pod == id {
					item.Members = append(item.Members, PodMember{member.ID, textField(member.name(), 255), containerState(member.State)})
				}
			}
		}
		return item, nil
	}
	return Resource{}, absent()
}

func (r *Runtime) podAction(ctx context.Context, owner Context, req Request) (Resource, error) {
	item, err := r.podDetail(ctx, owner, req.ID)
	if err != nil {
		return Resource{}, err
	}
	if !slices.Contains(item.Actions, req.Action) {
		return Resource{}, denied()
	}
	if req.Action == "remove" {
		if _, err := r.command(ctx, owner, "podman", "pod", "rm", "--", item.ID); err != nil {
			return Resource{}, conflict()
		}
		after, err := r.pods(ctx, owner)
		if err != nil || slices.ContainsFunc(after, func(row podRow) bool { return row.ID == item.ID }) {
			return Resource{}, conflict()
		}
		item.State, item.Actions = "removed", []string{}
		return item, nil
	}
	started := map[string]string{}
	if item.Service != "" {
		if _, err := r.serviceAction(ctx, owner, item.Service, req.Action); err != nil {
			return Resource{}, err
		}
	} else {
		if req.Action == "restart" {
			containers, err := r.ps(ctx, owner)
			if err != nil {
				return Resource{}, err
			}
			for _, container := range containers {
				if container.Pod == item.ID && containerState(container.State) == "running" {
					if at := firstTimestamp(container.StartedAt); at != "" {
						started[container.ID] = at
					}
				}
			}
			if len(started) == 0 {
				return Resource{}, conflict()
			}
		}
		if _, err := r.command(ctx, owner, "podman", "pod", req.Action, "--", item.ID); err != nil {
			return Resource{}, conflict()
		}
	}
	after, err := r.podInventory(ctx, owner)
	if err != nil {
		return Resource{}, conflict()
	}
	for _, candidate := range after {
		if candidate.ID != item.ID && (item.Service == "" || candidate.Service != item.Service || candidate.Name != item.Name) {
			continue
		}
		if !verifiesAction(req.Action, candidate.State) {
			return Resource{}, conflict()
		}
		if len(started) > 0 {
			rows, err := r.ps(ctx, owner)
			if err != nil {
				return Resource{}, conflict()
			}
			for _, row := range rows {
				if at, known := started[row.ID]; known && row.Pod == item.ID && containerState(row.State) == "running" {
					if after := firstTimestamp(row.StartedAt); after != "" && at != after {
						delete(started, row.ID)
					}
				}
			}
			if len(started) > 0 {
				return Resource{}, conflict()
			}
		}
		return candidate, nil
	}
	if item.Service != "" && req.Action == "stop" {
		item.State, item.Actions = "stopped", []string{}
		return item, nil
	}
	return Resource{}, conflict()
}

type imageRow struct {
	ID, Digest, Repository, Tag string
	Names, RepoTags             []string
	Size                        *int64
	Created, CreatedAt          json.RawMessage
}

func (r *Runtime) imageInventory(ctx context.Context, owner Context) ([]Resource, error) {
	out, err := r.command(ctx, owner, "podman", "images", "--no-trunc", "--digests", "--format", "json")
	if err != nil {
		return nil, err
	}
	rows, err := decodeRows[imageRow](out)
	if err != nil {
		return nil, err
	}
	containers, usageErr := r.ps(ctx, owner)
	result := make([]Resource, 0, len(rows))
	byID := map[string]int{}
	for _, row := range rows {
		id := imageIdentifier(row.ID)
		if id == "" {
			continue
		}
		key := strings.TrimPrefix(id, "sha256:")
		index, found := byID[key]
		if !found {
			index = len(result)
			byID[key] = index
			item := base(owner, id, id)
			item.ImageID, item.Digest = id, imageIdentifier(row.Digest)
			item.CreatedAt = firstTimestamp(row.CreatedAt, row.Created)
			if row.Size != nil && *row.Size >= 0 {
				size := uint64(*row.Size)
				item.SizeBytes = &size
			}
			for _, container := range containers {
				if strings.TrimPrefix(container.ImageID, "sha256:") == key {
					item.ContainerIDs = append(item.ContainerIDs, container.ID)
				}
			}
			result = append(result, item)
		}
		item := &result[index]
		tags := append(row.Names, row.RepoTags...)
		if row.Repository != "" && row.Repository != "<none>" {
			reference := row.Repository
			if row.Tag != "" && row.Tag != "<none>" {
				reference += ":" + row.Tag
			}
			tags = append(tags, reference)
		}
		for _, reference := range tags {
			if ref := safeImage(reference); ref != "" && ref != "<none>:<none>" && !slices.Contains(item.Tags, ref) && len(item.Tags) < 64 {
				item.Tags = append(item.Tags, ref)
			}
		}
	}
	for i := range result {
		item := &result[i]
		markUsage(item, usageErr == nil, resourceManagement(owner))
		if len(item.Tags) == 0 {
			continue
		}
		slices.Sort(item.Tags)
		item.Name = item.Tags[0]
		item.Repository = item.Name
		if colon := strings.LastIndexByte(item.Name, ':'); colon > strings.LastIndexByte(item.Name, '/') && !strings.Contains(item.Name, "@") {
			item.Repository, item.Tag = item.Name[:colon], item.Name[colon+1:]
		}
	}
	return result, nil
}

func (r *Runtime) volumeInventory(ctx context.Context, owner Context) ([]Resource, error) {
	out, err := r.command(ctx, owner, "podman", "volume", "ls", "--format", "json")
	if err != nil {
		return nil, err
	}
	rows, err := decodeRows[struct {
		Name, Driver, Mountpoint string
		Labels                   map[string]string
		Options                  map[string]string
	}](out)
	if err != nil {
		return nil, err
	}
	result := make([]Resource, 0, len(rows))
	containers, usageErr := r.ps(ctx, owner)
	// List output uses Podman's mounted volume names. Absolute bind or
	// engine-generated paths never compare equal to a named volume.
	for _, row := range rows {
		if !resourceName.MatchString(row.Name) {
			continue
		}
		item := base(owner, row.Name, row.Name)
		item.Driver, item.Mountpoint = textField(row.Driver, 128), textField(row.Mountpoint, 512)
		for _, container := range containers {
			if slices.Contains(container.Mounts, row.Name) {
				item.ContainerIDs = append(item.ContainerIDs, container.ID)
			}
		}
		markUsage(&item, usageErr == nil, resourceManagement(owner) && !composeManaged(row.Labels))
		if row.Driver == "local" && len(row.Options) == 0 && row.Mountpoint != "" && owner.UID != 0 {
			item.Actions = append(item.Actions, "size")
		}
		result = append(result, item)
	}
	return result, nil
}

func (r *Runtime) networkInventory(ctx context.Context, owner Context) ([]Resource, error) {
	out, err := r.command(ctx, owner, "podman", "network", "ls", "--format", "json")
	if err != nil {
		return nil, err
	}
	rows, err := decodeRows[struct {
		ID, Name, Driver string
		Subnets          []Subnet
		Labels           map[string]string
	}](out)
	if err != nil {
		return nil, err
	}
	containers, usageErr := r.ps(ctx, owner)
	result := make([]Resource, 0, len(rows))
	for _, row := range rows {
		if !fullID.MatchString(row.ID) || !resourceName.MatchString(row.Name) {
			continue
		}
		item := base(owner, row.ID, row.Name)
		item.Driver = textField(row.Driver, 128)
		for _, subnet := range row.Subnets {
			if len(item.Subnets) == 64 {
				break
			}
			if prefix, err := netip.ParsePrefix(subnet.Subnet); err == nil {
				value := Subnet{Subnet: prefix.String()}
				if gateway, err := netip.ParseAddr(subnet.Gateway); err == nil {
					value.Gateway = gateway.String()
				}
				item.Subnets = append(item.Subnets, value)
			}
		}
		for _, row := range containers {
			if slices.Contains(row.Networks, item.Name) {
				item.ContainerIDs = append(item.ContainerIDs, row.ID)
			}
		}
		protected := composeManaged(row.Labels) || slices.Contains([]string{"podman", "bridge", "host", "none", "default"}, item.Name)
		markUsage(&item, usageErr == nil, resourceManagement(owner) && !protected)
		result = append(result, item)
	}
	return result, nil
}
