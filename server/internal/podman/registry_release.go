package podman

import (
	"context"
	"encoding/json"
	"regexp"
	"slices"
	"strconv"
	"strings"
)

const immichReleaseAPI = "https://api.github.com/repos/immich-app/immich/releases/latest"
const immichReleaseNotes = "https://github.com/immich-app/immich/releases/tag/"
const immichServerRepo = "ghcr.io/immich-app/immich-server"
const immichServerImage = immichServerRepo + ":"

var stableRelease = regexp.MustCompile(`^v(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$`)

func releaseParts(value string) []int {
	match := stableRelease.FindStringSubmatch(value)
	if match == nil {
		return nil
	}
	parts := make([]int, 3)
	for i := range parts {
		parts[i], _ = strconv.Atoi(match[i+1])
	}
	return parts
}

func (r *Runtime) immichRelease(ctx context.Context, owner Context, item *Update) bool {
	installed := ""
	for _, image := range item.Images {
		tag, tagged := strings.CutPrefix(image.Image, immichServerImage)
		pin, pinned := strings.CutPrefix(image.Image, immichServerRepo+"@")
		if !tagged && !pinned {
			continue
		}
		if pinned {
			tag = r.pinnedImmichRelease(ctx, owner, image, pin)
		} else {
			tag, _, _ = strings.Cut(tag, "@")
		}
		if releaseParts(tag) == nil || (installed != "" && installed != tag) {
			item.State, item.Reason = "unknown", "The installed Immich release could not be verified."
			return false
		}
		installed = tag
	}
	if installed == "" {
		item.State, item.Reason = "unknown", "The official Immich server image was not found."
		return false
	}
	item.InstalledVersion = installed
	raw, err := r.command(ctx, owner, "curl", "-q", "--silent", "--fail", "--proto", "=https",
		"--max-time", "10", "--max-filesize", "524288", "--header", "Accept: application/vnd.github+json",
		"--url", immichReleaseAPI)
	var release struct {
		Tag        string `json:"tag_name"`
		Draft      bool   `json:"draft"`
		Prerelease bool   `json:"prerelease"`
	}
	if err != nil || len(raw) > 524288 || json.Unmarshal(raw, &release) != nil ||
		release.Draft || release.Prerelease || releaseParts(release.Tag) == nil {
		item.State, item.Reason = "registry_unavailable", "The official Immich release could not be checked."
		return false
	}
	candidate, current := releaseParts(release.Tag), releaseParts(installed)
	if slices.Compare(candidate, current) > 0 {
		item.State, item.AvailableVersion = "available", release.Tag
		item.ReleaseNotesURL = immichReleaseNotes + release.Tag
		item.Reason = "An official Immich release is available. Review the release notes and supported upgrade path for the complete application."
		if candidate[0] != current[0] {
			item.Reason = "An Immich major release is available. Review the supported upgrade sequence and migration instructions for the complete application."
		}
	} else if slices.Equal(candidate, current) {
		// The official release is the supported update source for this catalog
		// app. Its pinned dependency tags are intentionally not moved by a scan.
		item.State, item.Reason = "up_to_date", ""
	} else {
		item.State, item.Reason = "unknown", "The installed Immich version is newer than the official stable release."
		return false
	}
	return true
}

func (r *Runtime) pinnedImmichRelease(ctx context.Context, owner Context, image RegistryImage, pin string) string {
	if !validManifestDigest(pin) || configDigest(image.CurrentDigest) == "" {
		return ""
	}
	data, err := r.command(ctx, owner, "podman", "image", "inspect", "--", image.CurrentDigest)
	installed, decodeErr := decodeRows[struct {
		imagePlatform
		ID     string
		Labels map[string]string
	}](data)
	if err != nil || decodeErr != nil || len(installed) != 1 ||
		configDigest(installed[0].ID) != image.CurrentDigest || !installed[0].valid() {
		return ""
	}
	tag := installed[0].Labels["org.opencontainers.image.version"]
	if releaseParts(tag) == nil {
		return ""
	}
	digest, err := r.registryDigest(ctx, owner, immichServerImage+tag, immichServerRepo, installed[0].imagePlatform)
	if err != nil || digest != image.CurrentDigest {
		return ""
	}
	return tag
}
