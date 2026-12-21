package podman

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
)

// RegistryScan reports known registry results separately from completeness.
// A failed check must never be interpreted as an empty successful scan.
type RegistryScan struct {
	Items     []Update  `json:"items"`
	CheckedAt time.Time `json:"checked_at"`
	Complete  bool      `json:"complete"`
}

type RegistryImage struct {
	Name            string `json:"name"`
	Image           string `json:"image"`
	State           string `json:"state"`
	CurrentDigest   string `json:"current_digest,omitempty"`
	AvailableDigest string `json:"available_digest,omitempty"`
	Reason          string `json:"reason,omitempty"`
}

type imagePlatform struct {
	OS           string `json:"os"`
	Architecture string `json:"architecture"`
	Variant      string `json:"variant"`
}

func (p imagePlatform) valid() bool { return p.OS != "" && p.Architecture != "" }

func (p imagePlatform) matches(q imagePlatform) bool {
	if p.OS != q.OS || p.Architecture != q.Architecture {
		return false
	}
	if p.Architecture == "arm64" {
		if p.Variant == "" {
			p.Variant = "v8"
		}
		if q.Variant == "" {
			q.Variant = "v8"
		}
	}
	return p.Variant == q.Variant
}

func configDigest(value string) string {
	value = strings.TrimPrefix(value, "sha256:")
	if !fullID.MatchString(value) {
		return ""
	}
	return "sha256:" + value
}

var registryComponent = regexp.MustCompile(`^[a-z0-9]+(?:(?:[.]|_{1,2}|-+)[a-z0-9]+)*$`)

func canonicalRegistryImage(reference string) (string, string, bool) {
	if len(reference) > 512 || !registryReference.MatchString(reference) {
		return "", "", false
	}
	registry, path, _ := strings.Cut(reference, "/")
	if registry != "localhost" && !strings.ContainsAny(registry, ".:") {
		return "", "", false
	}
	path, _, _ = strings.Cut(path, ":")
	for segment := range strings.SplitSeq(path, "/") {
		if !registryComponent.MatchString(segment) {
			return "", "", false
		}
	}
	return reference, registry + "/" + path, true
}

type registryManifest struct {
	Schema    int    `json:"schemaVersion"`
	MediaType string `json:"mediaType"`
	Config    struct {
		Digest string `json:"digest"`
	} `json:"config"`
	Manifests []struct {
		Digest   string        `json:"digest"`
		Platform imagePlatform `json:"platform"`
	} `json:"manifests"`
}

func validManifestDigest(value string) bool {
	return strings.HasPrefix(value, "sha256:") && configDigest(value) != ""
}

var incompleteManifest = &Error{"registry_unavailable", "A comparable registry manifest could not be verified."}

func decodeManifest(data []byte) (registryManifest, error) {
	var manifest registryManifest
	if len(data) == 0 || len(data) > 2<<20 || json.Unmarshal(data, &manifest) != nil || manifest.Schema != 2 {
		return manifest, incompleteManifest
	}
	if manifest.MediaType == "" {
		switch {
		case manifest.Config.Digest == "" && len(manifest.Manifests) > 0:
			manifest.MediaType = "application/vnd.oci.image.index.v1+json"
		case manifest.Config.Digest != "" && manifest.Manifests == nil:
			manifest.MediaType = "application/vnd.oci.image.manifest.v1+json"
		}
	}
	return manifest, nil
}

// Compare the image ID (the installed image configuration digest) to the
// selected platform's configuration digest. An OCI index digest is a different
// object, and may change while this platform's image stays unchanged.
func (r *Runtime) registryDigest(ctx context.Context, owner Context, reference, repository string, platform imagePlatform) (string, error) {
	raw, err := r.command(ctx, owner, "skopeo", "inspect", "--tls-verify=true", "--raw", "docker://"+reference)
	if err != nil {
		return "", err
	}
	manifest, err := decodeManifest(raw)
	if err != nil {
		return "", err
	}
	switch manifest.MediaType {
	case "application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json":
		selected := ""
		for _, entry := range manifest.Manifests {
			if !platform.matches(entry.Platform) {
				continue
			}
			if !validManifestDigest(entry.Digest) || (selected != "" && selected != entry.Digest) {
				return "", incompleteManifest
			}
			selected = entry.Digest
		}
		if selected == "" {
			return "", incompleteManifest
		}
		raw, err = r.command(ctx, owner, "skopeo", "inspect", "--tls-verify=true", "--raw", "docker://"+repository+"@"+selected)
		if err != nil {
			return "", err
		}
		if fmt.Sprintf("sha256:%x", sha256.Sum256(raw)) != selected {
			return "", incompleteManifest
		}
		manifest, err = decodeManifest(raw)
		if err != nil {
			return "", err
		}
	case "application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json":
		// A single manifest does not itself identify its platform. Inspect its
		// configuration by immutable manifest digest, without copying layers.
		pinned := fmt.Sprintf("docker://%s@sha256:%x", repository, sha256.Sum256(raw))
		data, inspectErr := r.command(ctx, owner, "skopeo", "inspect", "--tls-verify=true", "--config", "--raw", pinned)
		if inspectErr != nil {
			return "", inspectErr
		}
		var remote imagePlatform
		if fmt.Sprintf("sha256:%x", sha256.Sum256(data)) != manifest.Config.Digest ||
			json.Unmarshal(data, &remote) != nil || !platform.matches(remote) {
			return "", incompleteManifest
		}
	default:
		return "", incompleteManifest
	}
	if manifest.MediaType != "application/vnd.oci.image.manifest.v1+json" &&
		manifest.MediaType != "application/vnd.docker.distribution.manifest.v2+json" {
		return "", incompleteManifest
	}
	if !validManifestDigest(manifest.Config.Digest) {
		return "", incompleteManifest
	}
	return manifest.Config.Digest, nil
}

func (r *Runtime) registryImage(ctx context.Context, owner Context, row containerRow) RegistryImage {
	item := RegistryImage{Name: textField(row.name(), 255), Image: safeImage(row.Image),
		CurrentDigest: configDigest(row.ImageID), State: "manual_required"}
	if isImmichComposeContainer(row) {
		item.Reason = "This component follows the official Immich application release."
		return item
	}
	if strings.Contains(item.Image, "@") {
		item.Reason = "This deployment pins an immutable image digest."
		return item
	}
	reference, repository, ok := canonicalRegistryImage(item.Image)
	if !ok || item.CurrentDigest == "" {
		item.Reason = "The deployment does not identify a verifiable registry reference and local image."
		return item
	}
	data, err := r.command(ctx, owner, "podman", "image", "inspect", item.CurrentDigest)
	images, parseErr := decodeRows[imagePlatform](data)
	if err != nil || parseErr != nil || len(images) != 1 || !images[0].valid() {
		item.State, item.Reason = "unknown", "The installed image platform could not be verified."
		return item
	}
	digest, err := r.registryDigest(ctx, owner, reference, repository, images[0])
	if err != nil {
		item.State, item.Reason = "registry_unavailable", "The registry manifest could not be checked."
		var failure *Error
		if errors.As(err, &failure) {
			switch failure.Code {
			case "registry_authentication":
				item.Reason = "The registry denied access. Check the Podman owner's registry login."
			case "registry_rate_limit":
				item.Reason = "The registry rate limit was reached. Retry later."
			}
		}
		return item
	}
	item.State, item.AvailableDigest = "up_to_date", digest
	if digest != item.CurrentDigest {
		item.State = "available"
	}
	return item
}

func composeKey(row containerRow) (key, name string) {
	if isImmichComposeContainer(row) {
		return "nexora:immich", "Immich"
	}
	for _, namespace := range []string{"com.docker.compose.", "io.podman.compose."} {
		if project := row.Labels[namespace+"project"]; resourceName.MatchString(project) {
			return fmt.Sprintf("%s:%x", namespace, sha256.Sum256([]byte(project+"\x00"+
				row.Labels[namespace+"project.working_dir"]+"\x00"+row.Labels[namespace+"project.config_files"]))), project
		}
	}
	if fullID.MatchString(row.Pod) {
		return "pod:" + row.Pod, "Pod"
	}
	return "", ""
}

func (r *Runtime) registryScan(ctx context.Context, owner Context) (RegistryScan, error) {
	if owner.UID == 0 {
		return RegistryScan{}, denied()
	}
	rows, err := r.ps(ctx, owner)
	if err != nil {
		return RegistryScan{}, err
	}
	rows = slices.DeleteFunc(rows, func(row containerRow) bool { return row.IsInfra || !fullID.MatchString(row.ID) })
	slices.SortFunc(rows, func(a, b containerRow) int { return strings.Compare(a.ID, b.ID) })
	out := RegistryScan{Items: make([]Update, 0, len(rows)), Complete: true}
	results := make([]Update, len(rows))
	type sharedImage struct {
		once sync.Once
		item RegistryImage
	}
	checks := make(map[[2]string]*sharedImage)
	targets := make([]*sharedImage, len(rows))
	for index, row := range rows {
		key := [2]string{row.Image, row.ImageID}
		if isImmichComposeContainer(row) {
			key[0] = "nexora:immich:" + row.Image
		}
		if checks[key] == nil {
			checks[key] = &sharedImage{}
		}
		targets[index] = checks[key]
	}
	var workers sync.WaitGroup
	for slot := range min(4, len(rows)) {
		workers.Go(func() {
			for index := slot; index < len(rows); index += 4 {
				row := rows[index]
				imageCtx, cancel := context.WithTimeout(ctx, 24*time.Second)
				target := targets[index]
				target.once.Do(func() { target.item = r.registryImage(imageCtx, owner, row) })
				item := target.item
				item.Name = textField(row.name(), 255)
				report := Update{Context: owner.ID, ID: row.ID, Name: item.Name, Image: item.Image,
					ImageID: imageIdentifier(row.ImageID), State: item.State, Reason: item.Reason,
					CurrentDigest: item.CurrentDigest, AvailableDigest: item.AvailableDigest, CheckedAt: time.Now().UTC()}
				if item.State == "available" {
					report.Reason = "The registry image changed. Review and update this deployment manually."
					group, _ := composeKey(row)
					if group == "" && row.Labels[updateLabel] == "registry" && row.State == "running" {
						if checked, e := r.update(imageCtx, owner, row.ID, false); e == nil && checked.CanApply {
							report.RegistryImage, report.Service, report.CanApply, report.Reason =
								checked.RegistryImage, checked.Service, true, ""
							report.ExpectedDowntime, report.Affected = checked.ExpectedDowntime, checked.Affected
						}
					}
				}
				report.Images = []RegistryImage{item}
				results[index] = report
				cancel()
			}
		})
	}
	workers.Wait()
	groups := make(map[string]int)
	for i, report := range results {
		if report.State == "unknown" || report.State == "registry_unavailable" {
			out.Complete = false
		}
		key, name := composeKey(rows[i])
		if key == "" {
			out.Items = append(out.Items, report)
			continue
		}
		pos, exists := groups[key]
		if !exists {
			pos = len(out.Items)
			groups[key] = pos
			out.Items = append(out.Items, Update{Context: owner.ID, ID: report.ID, Name: name,
				CheckedAt: report.CheckedAt, State: "up_to_date"})
		}
		group := &out.Items[pos]
		group.Images = append(group.Images, report.Images...)
		group.Affected = append(group.Affected, report.Name)
		if registryStatePriority(report.State) > registryStatePriority(group.State) {
			group.State, group.Reason = report.State, report.Reason
		}
		if group.State == "available" {
			group.Reason = "Update this Compose application or pod as a whole using its verified deployment configuration."
		}
	}
	if pos, ok := groups["nexora:immich"]; ok {
		immich := &out.Items[pos]
		immich.Service = immichComposeUnit
		if !r.immichRelease(ctx, owner, immich) {
			out.Complete = false
		}
	}
	out.CheckedAt = time.Now().UTC()
	return out, nil
}

func registryStatePriority(state string) int {
	switch state {
	case "available":
		return 4
	case "registry_unavailable":
		return 3
	case "unknown":
		return 2
	case "manual_required":
		return 1
	default:
		return 0
	}
}
