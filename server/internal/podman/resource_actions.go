package podman

import (
	"context"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
)

func resourceManagement(owner Context) bool {
	return owner.UID != 0 && owner.ManageResources
}

func composeManaged(labels map[string]string) bool {
	for _, key := range []string{composeProjectLabel, "com.docker.compose.project", "io.nexora.app"} {
		if labels[key] != "" {
			return true
		}
	}
	return false
}

func markUsage(item *Resource, verified, removable bool) {
	if verified {
		inUse := len(item.ContainerIDs) > 0
		item.InUse = &inUse
		if !inUse && removable {
			item.Actions = append(item.Actions, "remove")
		}
	}
}

func (r *Runtime) storageResource(ctx context.Context, owner Context, kind, id string) (Resource, error) {
	items, err := r.inventory(ctx, owner, kind)
	if err != nil {
		return Resource{}, err
	}
	for _, item := range items {
		if item.ID == id || kind == "images" && strings.TrimPrefix(item.ID, "sha256:") == strings.TrimPrefix(id, "sha256:") {
			return item, nil
		}
	}
	return Resource{}, absent()
}

func (r *Runtime) storageResourceAction(ctx context.Context, owner Context, req Request) (Resource, error) {
	if req.ID == "" {
		return r.createResource(ctx, owner, req)
	}
	item, err := r.storageResource(ctx, owner, req.Kind, req.ID)
	if err != nil {
		return Resource{}, err
	}
	if !slices.Contains(item.Actions, req.Action) {
		return Resource{}, denied()
	}
	if req.Kind == "volumes" && req.Action == "size" {
		return r.measureVolume(ctx, owner, item)
	}
	if req.Action != "remove" {
		return Resource{}, invalid()
	}
	group := strings.TrimSuffix(req.Kind, "s")
	if _, err := r.command(ctx, owner, "podman", group, "rm", "--", item.ID); err != nil {
		return Resource{}, conflict()
	}
	_, err = r.storageResource(ctx, owner, req.Kind, item.ID)
	code, ok := err.(*Error)
	if !ok || code.Code != "not_found" {
		return Resource{}, conflict()
	}
	item.State, item.Actions = "removed", []string{}
	return item, nil
}

func (r *Runtime) createResource(ctx context.Context, owner Context, req Request) (Resource, error) {
	if !resourceManagement(owner) {
		return Resource{}, denied()
	}
	if req.Kind == "images" && req.Action == "pull" {
		if !qualifiedPullReference(req.Value) {
			return Resource{}, invalid()
		}
		if _, err := r.command(ctx, owner, "podman", "pull", "--tls-verify=true", "--quiet", "--", req.Value); err != nil {
			return Resource{}, unavailable()
		}
		items, err := r.imageInventory(ctx, owner)
		if err != nil {
			return Resource{}, err
		}
		out, err := r.command(ctx, owner, "podman", "image", "inspect", "--format", "{{.Id}}", "--", req.Value)
		if err != nil {
			return Resource{}, conflict()
		}
		id := strings.TrimPrefix(imageIdentifier(strings.TrimSpace(string(out))), "sha256:")
		for _, item := range items {
			if id != "" && id == strings.TrimPrefix(item.ID, "sha256:") {
				return item, nil
			}
		}
		return Resource{}, conflict()
	}
	if req.Action != "create" || !resourceName.MatchString(req.Value) || protectedWorkload(req.Value, "") {
		return Resource{}, invalid()
	}
	var arguments []string
	switch req.Kind {
	case "volumes":
		arguments = []string{"volume", "create", "--", req.Value}
	case "networks":
		// Keep newly created networks private. No containers or host ports are attached here.
		arguments = []string{"network", "create", "--internal", "--", req.Value}
	default:
		return Resource{}, invalid()
	}
	items, err := r.inventory(ctx, owner, req.Kind)
	if err != nil {
		return Resource{}, err
	}
	if slices.ContainsFunc(items, func(item Resource) bool { return item.Name == req.Value }) {
		return Resource{}, conflict()
	}
	if _, err := r.command(ctx, owner, "podman", arguments...); err != nil {
		return Resource{}, conflict()
	}
	items, err = r.inventory(ctx, owner, req.Kind)
	if err != nil {
		return Resource{}, err
	}
	for _, item := range items {
		if item.Name == req.Value {
			return item, nil
		}
	}
	return Resource{}, conflict()
}

func qualifiedPullReference(value string) bool {
	if len(value) > 512 {
		return false
	}
	name, digest, pinned := strings.Cut(value, "@")
	registry, _, explicit := strings.Cut(name, "/")
	return explicit && (strings.ContainsAny(registry, ".:") || registry == "localhost") &&
		registryReference.MatchString(name) && !strings.Contains(name, "//") && !strings.Contains("/"+name+"/", "/../") &&
		!strings.Contains("/"+name+"/", "/./") && (!pinned || strings.HasPrefix(digest, "sha256:") && imageIdentifier(digest) != "")
}

func (r *Runtime) measureVolume(ctx context.Context, owner Context, item Resource) (Resource, error) {
	out, err := r.command(ctx, owner, "podman", "info", "--format", "{{.Store.VolumePath}}")
	if err != nil {
		return Resource{}, err
	}
	root := strings.TrimSpace(string(out))
	if !filepath.IsAbs(root) || root == "/" || filepath.Clean(root) != root ||
		item.Mountpoint != filepath.Join(root, item.ID, "_data") {
		return Resource{}, denied()
	}
	out, err = r.command(ctx, owner, "du", "--summarize", "--one-file-system", "--block-size=1", "--", item.Mountpoint)
	if err != nil {
		return Resource{}, err
	}
	size, path, found := strings.Cut(strings.TrimSuffix(string(out), "\n"), "\t")
	value, err := strconv.ParseUint(size, 10, 64)
	if !found || path != item.Mountpoint || err != nil {
		return Resource{}, unavailable()
	}
	item.SizeBytes = &value
	return item, nil
}
