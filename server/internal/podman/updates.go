package podman

import (
	"context"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

const updateLabel = "io.containers.autoupdate"

var podmanVersion = regexp.MustCompile(`(?m)^podman version ([0-9]+)\.([0-9]+)\.([0-9]+)(?:\s|$)`)
var registryReference = regexp.MustCompile(`^[a-z0-9.-]+(?::[0-9]{1,5})?/[a-z0-9][a-z0-9._/-]*(?::[A-Za-z0-9][A-Za-z0-9_.-]{0,127})?$`)
var versionTag = regexp.MustCompile(`^(?:v)?[0-9]+(?:[.-][A-Za-z0-9_.-]+)?$`)
var statefulImage = regexp.MustCompile(`(?i)(^|[-_.])(postgres(?:ql)?|mariadb|mysql|redis|valkey|mongo(?:db)?|cockroach|couchdb|elasticsearch|opensearch|etcd|rabbitmq|kafka|immich|nextcloud-aio)([-_.]|$)`)

type Update struct {
	Context          string          `json:"context"`
	ID               string          `json:"id"`
	Name             string          `json:"name"`
	Image            string          `json:"image"`
	ImageID          string          `json:"image_id,omitempty"`
	RegistryImage    string          `json:"registry_image,omitempty"`
	Service          string          `json:"service,omitempty"`
	State            string          `json:"state"`
	Reason           string          `json:"reason,omitempty"`
	CheckedAt        time.Time       `json:"checked_at"`
	CanApply         bool            `json:"can_apply"`
	ExpectedDowntime string          `json:"expected_downtime,omitempty"`
	Affected         []string        `json:"affected,omitempty"`
	CurrentDigest    string          `json:"current_digest,omitempty"`
	AvailableDigest  string          `json:"available_digest,omitempty"`
	InstalledVersion string          `json:"installed_version,omitempty"`
	AvailableVersion string          `json:"available_version,omitempty"`
	ReleaseNotesURL  string          `json:"release_notes_url,omitempty"`
	Images           []RegistryImage `json:"images,omitempty"`
}

type updateReport struct {
	ContainerID, ContainerName, Image, Policy, Unit, Updated string
}

func patchedAutoUpdateVersion(version []byte) bool {
	m := podmanVersion.FindSubmatch(version)
	if m == nil {
		return false
	}
	major, _ := strconv.Atoi(string(m[1]))
	minor, _ := strconv.Atoi(string(m[2]))
	patch, _ := strconv.Atoi(string(m[3]))
	// GitHub advisory GHSA-55rm-rwr7-q2wr documents the maintenance lines.
	return major == 5 && minor == 8 && patch >= 10 || major == 6 && minor >= 2
}

func (r *Runtime) autoUpdateSupported(ctx context.Context, owner Context) bool {
	version, err := r.command(ctx, owner, "podman", "--version")
	if err != nil || !patchedAutoUpdateVersion(version) {
		return false
	}
	help, err := r.command(ctx, owner, "podman", "auto-update", "--help")
	return err == nil && strings.Contains(string(help), "--filter") && strings.Contains(string(help), "--dry-run") && strings.Contains(string(help), "--rollback") && strings.Contains(string(help), "--tls-verify")
}

func imageForUpdate(image string) bool {
	if !registryReference.MatchString(image) || strings.Contains(image, "//") || strings.Contains(image, "/../") {
		return false
	}
	registry, name, _ := strings.Cut(image, "/")
	_, tag, _ := strings.Cut(name[strings.LastIndexByte(name, '/')+1:], ":")
	return name != "" && !versionTag.MatchString(tag) && (strings.ContainsAny(registry, ".:") || registry == "localhost")
}

func requiresCoordination(image string) bool {
	name := image[strings.LastIndexByte(image, '/')+1:]
	name, _, _ = strings.Cut(name, ":")
	return statefulImage.MatchString(name)
}

func (r *Runtime) update(ctx context.Context, owner Context, id string, apply bool) (Update, error) {
	result := Update{Context: owner.ID, ID: id, State: "unknown", CheckedAt: time.Now().UTC()}
	current, err := r.inspectContainer(ctx, owner, id)
	if err != nil {
		return result, err
	}
	row := current.toListRow()
	result.Name, result.Image, result.ImageID = textField(row.name(), 255), safeImage(row.Image), imageIdentifier(row.ImageID)
	manual := func(reason string) (Update, error) {
		result.State, result.Reason = "manual_required", reason
		if apply {
			return result, denied()
		}
		return result, nil
	}
	if isImmichComposeContainer(row) {
		result.Service = immichComposeUnit
		return manual("Immich services must be updated together using a Nexora-reviewed release procedure.")
	}
	if composeManaged(row.Labels) {
		return manual("Compose services must be updated through their deployment configuration.")
	}
	if row.IsInfra || protectedWorkload(result.Name, result.Image) || !imageForUpdate(result.Image) || result.ImageID == "" {
		return manual("The container uses a pinned or unsupported registry image reference.")
	}
	if row.Labels[updateLabel] != "registry" {
		return manual("Podman registry auto-update is not configured for this container.")
	}
	if !current.State.Running {
		return manual("Podman only checks running containers with this update policy.")
	}
	units, err := r.units(ctx, owner)
	if err != nil {
		result.Reason = "Systemd service information is unavailable."
		if apply {
			return result, err
		}
		return result, nil
	}
	unit, _ := associatedUnit(units, "containers", row.ID, row.name(), row.Labels[systemdLabel])
	if row.Pod != "" {
		if pods, err := r.pods(ctx, owner); err == nil {
			for _, pod := range pods {
				if pod.ID == row.Pod {
					if podUnit, _ := associatedUnit(units, "pods", pod.ID, pod.Name, pod.Labels[systemdLabel]); podUnit != nil {
						unit = podUnit
					}
					break
				}
			}
		}
	}
	if unit == nil || unit.state() != "running" {
		return manual("A running systemd service could not be verified for this container.")
	}
	result.Service = unit.ID
	blocked := ""
	switch {
	case row.Pod != "" || len(current.Dependencies) != 0 || requiresCoordination(result.Image) ||
		slices.ContainsFunc(current.Mounts, func(mount struct {
			Type, Name, Destination string
			RW                      *bool
		}) bool {
			return mount.Type == "bind"
		}):
		blocked = "This image or deployment requires a coordinated manual update."
	case row.Labels[systemdLabel] != unit.ID || !serviceAllowed(owner, *unit, true) || !verifiedNetworkWait(*unit, units):
		blocked = "Automatic updates require authorization for a verified single-container service."
	default:
		blocked = r.sharedUpdateWorkload(ctx, owner, row, *unit)
	}
	if !r.autoUpdateSupported(ctx, owner) {
		return manual("The installed Podman version cannot safely check a single container.")
	}
	if apply && blocked != "" {
		return manual(blocked)
	}
	result.RegistryImage = result.Image
	result.ExpectedDowntime = "Service restart. Downtime depends on this workload."
	result.Affected = []string{result.Name, result.Service}
	if apply && r.Progress != nil {
		r.Progress(ctx, "checking")
	}
	args := []string{"auto-update", "--filter", "id=" + id, "--format", "json", "--tls-verify=true", "--dry-run"}
	checked, err := r.command(ctx, owner, "podman", args...)
	if err != nil {
		result.State, result.Reason = "registry_unavailable", "Podman could not complete the registry check."
		if apply {
			return result, conflict()
		}
		return result, nil
	}
	report, err := decodeReport(checked, result)
	if err != nil {
		result.Reason = "Podman did not report an exact match for the authorized workload."
		if apply {
			return result, conflict()
		}
		return result, nil
	}
	switch report.Updated {
	case "false":
		result.State = "up_to_date"
	case "pending":
		result.State, result.CanApply, result.Reason = "available", blocked == "", blocked
	case "failed":
		result.State, result.Reason = "registry_unavailable", "Podman reported a registry check failure."
	default:
		result.Reason = "Podman returned an unknown update status."
	}
	if !apply {
		return result, nil
	}
	if !result.CanApply {
		return result, conflict()
	}
	if !r.updateSpaceAvailable(ctx, owner, result.ImageID) {
		return result, &Error{"conflict", "Nexora could not verify sufficient free space in the owner's Podman storage."}
	}
	if !r.revalidateUpdate(ctx, owner, current, *unit) {
		return result, &Error{"conflict", "The container, service or shared workloads changed during the update check."}
	}
	if r.Progress != nil {
		r.Progress(ctx, "downloading_and_restarting")
	}
	args[len(args)-1] = "--rollback=true"
	applied, err := r.command(ctx, owner, "podman", args...)
	result.CanApply = false
	if err != nil {
		return result, conflict()
	}
	report, err = decodeReport(applied, result)
	if err != nil || report.Updated != "true" {
		return result, conflict()
	}
	if r.Progress != nil {
		r.Progress(ctx, "checking_health")
	}
	newImage := r.verifyUpdate(ctx, owner, current, *unit)
	if newImage == "" {
		return result, &Error{"conflict", "Nexora could not verify the new image and workload health. Check the service before retrying."}
	}
	result.ImageID, result.State, result.Reason = newImage, "up_to_date", ""
	return result, nil
}

func (r *Runtime) updateSpaceAvailable(ctx context.Context, owner Context, imageID string) bool {
	info, err := r.command(ctx, owner, "podman", "info", "--format", "{{.Store.GraphRoot}}")
	if err != nil {
		return false
	}
	root := strings.TrimSpace(string(info))
	if !filepath.IsAbs(root) || root == "/" || filepath.Clean(root) != root || strings.ContainsAny(root, "\x00\r\n") {
		return false
	}
	bytes, err := r.command(ctx, owner, "podman", "image", "inspect", "--format", "{{.Size}}", "--", imageID)
	if err != nil {
		return false
	}
	size, err := strconv.ParseUint(strings.TrimSpace(string(bytes)), 10, 64)
	if err != nil || size == 0 {
		return false
	}
	capacity, err := r.command(ctx, owner, "df", "--block-size=1", "--output=avail", "--", root)
	if err != nil {
		return false
	}
	_, line, ok := strings.Cut(strings.TrimSpace(string(capacity)), "\n")
	free, err := strconv.ParseUint(strings.TrimSpace(line), 10, 64)
	return ok && err == nil && free >= max(size, 512<<20)
}

func (r *Runtime) sharedUpdateWorkload(ctx context.Context, owner Context, container containerRow, unit serviceUnit) string {
	containers, err := r.ps(ctx, owner)
	if err != nil {
		return "Shared container dependencies could not be verified."
	}
	if !slices.ContainsFunc(containers, func(current containerRow) bool {
		return current.ID == container.ID && current.name() == container.name()
	}) {
		return "The container changed while checking shared workloads."
	}
	for _, other := range containers {
		if other.ID == container.ID {
			continue
		}
		if strings.TrimPrefix(other.ImageID, "sha256:") == strings.TrimPrefix(container.ImageID, "sha256:") || other.Image == container.Image || other.Labels[systemdLabel] == unit.ID || unit.relates("containers", other.ID, other.name()) {
			return "The image or service is shared by other containers."
		}
	}
	return ""
}

func (r *Runtime) revalidateUpdate(ctx context.Context, owner Context, before inspectContainer, unit serviceUnit) bool {
	current, err := r.inspectContainer(ctx, owner, before.ID)
	if err != nil || !current.State.Running || current.Image != before.Image || current.ImageName != before.ImageName || current.Pod != "" || len(current.Dependencies) != 0 || composeManaged(current.Config.Labels) || current.Config.Labels[systemdLabel] != unit.ID || current.Config.Labels[updateLabel] != "registry" {
		return false
	}
	units, err := r.showUnits(ctx, owner, unit.ID)
	if err != nil || len(units) != 1 || units[0] != unit || !serviceAllowed(owner, units[0], true) {
		return false
	}
	if unit.NetworkWait {
		readiness, err := r.showUnits(ctx, owner, rootlessNetworkWait)
		if err != nil || !verifiedNetworkWait(unit, readiness) {
			return false
		}
	}
	return r.sharedUpdateWorkload(ctx, owner, current.toListRow(), unit) == ""
}

func decodeReport(data []byte, expected Update) (updateReport, error) {
	rows, err := decodeRows[updateReport](data)
	if err != nil || len(rows) != 1 {
		return updateReport{}, unavailable()
	}
	row := rows[0]
	if row.ContainerID != expected.ID || row.ContainerName != expected.Name || row.Unit != expected.Service || row.Image != expected.Image || row.Policy != "registry" {
		return updateReport{}, conflict()
	}
	return row, nil
}

func (r *Runtime) verifyUpdate(ctx context.Context, owner Context, before inspectContainer, original serviceUnit) string {
	ctx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()
	expectHealth := before.Config.Healthcheck != nil && len(before.Config.Healthcheck.Test) > 0 && before.Config.Healthcheck.Test[0] != "NONE"
	for {
		units, err := r.showUnits(ctx, owner, original.ID)
		if err == nil && len(units) == 1 && units[0].state() == "running" && units[0].Activated != "" && units[0].Activated != original.Activated {
			if rows, err := r.ps(ctx, owner); err == nil {
				for _, row := range rows {
					if row.name() != before.toListRow().name() || row.ID == before.ID || row.State != "running" || row.Image != before.ImageName || row.Labels[systemdLabel] != original.ID || row.ImageID == "" || strings.TrimPrefix(row.ImageID, "sha256:") == strings.TrimPrefix(before.Image, "sha256:") || !units[0].relates("containers", row.ID, row.name()) {
						continue
					}
					after, err := r.inspectContainer(ctx, owner, row.ID)
					if err != nil || !after.State.Running || imageIdentifier(after.Image) == "" || strings.TrimPrefix(row.ImageID, "sha256:") != strings.TrimPrefix(after.Image, "sha256:") {
						continue
					}
					configured := after.Config.Healthcheck != nil && len(after.Config.Healthcheck.Test) > 0 && after.Config.Healthcheck.Test[0] != "NONE"
					if !expectHealth && !configured {
						return after.Image
					}
					if checkedHealth(after.State.Health.Status) == "healthy" || checkedHealth(after.State.Healthcheck.Status) == "healthy" {
						return after.Image
					}
				}
			}
		}
		timer := time.NewTimer(2 * time.Second)
		select {
		case <-ctx.Done():
			timer.Stop()
			return ""
		case <-timer.C:
		}
	}
}
