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
const immichServerImage = "ghcr.io/immich-app/immich-server:"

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
		if tag, ok := strings.CutPrefix(image.Image, immichServerImage); ok {
			tag, _, _ = strings.Cut(tag, "@")
			if releaseParts(tag) == nil || (installed != "" && installed != tag) {
				return false
			}
			installed = tag
		}
	}
	if installed == "" {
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
		if item.State != "available" {
			item.State, item.Reason = "registry_unavailable", "The official Immich release could not be checked."
		}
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
	} else if slices.Equal(candidate, current) && item.State == "manual_required" {
		// The official release is the supported update source for this catalog
		// app. Its pinned dependency tags are intentionally not moved by a scan.
		item.State, item.Reason = "up_to_date", ""
	}
	return true
}
