package podman

import (
	"context"
	"path/filepath"
	"slices"
	"strings"
)

const systemdLabel = "PODMAN_SYSTEMD_UNIT"
const rootlessNetworkWait = "podman-user-wait-network-online.service"
const immichComposeUnit = "nexora-immich.service"
const immichApplicationLabel = "io.nexora.app"
const composeProjectLabel = "io.podman.compose.project"

func isImmichComposeContainer(row containerRow) bool {
	return row.Labels[immichApplicationLabel] == "immich" &&
		row.Labels[composeProjectLabel] == "nexora-immich"
}

func (u serviceUnit) isImmichCompose(owner Context) bool {
	if owner.UID == 0 || u.ID != immichComposeUnit || u.DropIns != "" || u.Load != "loaded" {
		return false
	}
	const command = "{ path=/usr/local/bin/nexora-apps ; argv[]=/usr/local/bin/nexora-apps autostart ;"
	record := strings.TrimSpace(u.ExecStart)
	return strings.HasPrefix(record, command) && strings.Count(record, "{ path=") == 1
}

func immichComposeService(owner Context, row containerRow, units []serviceUnit) string {
	if isImmichComposeContainer(row) && slices.ContainsFunc(units, func(u serviceUnit) bool { return u.isImmichCompose(owner) }) {
		return immichComposeUnit
	}
	return ""
}

type serviceUnit struct {
	ID, Description, Load, Active, Sub, Source, Fragment   string
	ExecStart, ExecStartPre, User, Dependencies, Activated string
	DropIns                                                string
	NetworkWait                                            bool
	CanStart, CanStop                                      bool
}

func (u serviceUnit) state() string {
	switch u.Active {
	case "active":
		return "running"
	case "inactive", "failed", "activating", "deactivating", "reloading", "refreshing", "maintenance":
		return u.Active
	default:
		return "unknown"
	}
}

func (r *Runtime) manager(ctx context.Context, owner Context, args ...string) ([]byte, error) {
	scope := "--system"
	if owner.UID != 0 {
		scope = "--user"
	}
	return r.command(ctx, owner, "systemctl", append([]string{scope, "--no-pager", "--no-ask-password", "--plain"}, args...)...)
}

func (r *Runtime) units(ctx context.Context, owner Context) ([]serviceUnit, error) {
	loaded, err := r.manager(ctx, owner, "list-units", "--all", "--type=service", "--output=json")
	if err != nil {
		return nil, err
	}
	files, err := r.manager(ctx, owner, "list-unit-files", "--type=service", "--output=json")
	if err != nil {
		return nil, err
	}
	activeRows, err := decodeRows[struct{ Unit, Load string }](loaded)
	if err != nil {
		return nil, err
	}
	fileRows, err := decodeRows[struct {
		Unit string `json:"unit_file"`
	}](files)
	if err != nil {
		return nil, err
	}
	ids := map[string]bool{}
	for _, row := range activeRows {
		if row.Load != "not-found" && isConcreteService(row.Unit) {
			ids[row.Unit] = true
		}
	}
	for _, row := range fileRows {
		id := filepath.Base(row.Unit)
		if isConcreteService(id) {
			ids[id] = true
		}
	}
	if len(ids) > maxInventory {
		return nil, unavailable()
	}

	list := make([]serviceUnit, 0, len(ids))
	for batch := range slices.Chunk(sortedKeys(ids), 64) {
		part, err := r.showUnits(ctx, owner, batch...)
		if err != nil {
			return nil, err
		}
		list = append(list, part...)
	}
	return list, nil
}

func (r *Runtime) showUnits(ctx context.Context, owner Context, ids ...string) ([]serviceUnit, error) {
	const properties = "Id,Description,LoadState,ActiveState,SubState,SourcePath,FragmentPath,DropInPaths,ExecStart,ExecStartPre,User,CanStart,CanStop,ActiveEnterTimestampMonotonic,Requires,Requisite,Wants,BindsTo,PartOf,OnFailure,OnSuccess,RequiredBy,RequisiteOf,BoundBy,ConsistsOf,PropagatesStopTo,StopPropagatedFrom,Upholds,UpheldBy,Conflicts"
	data, err := r.manager(ctx, owner, append([]string{"show", "--property=" + properties, "--"}, ids...)...)
	if err != nil {
		return nil, err
	}
	result := make([]serviceUnit, 0, len(ids))
	for _, block := range strings.Split(string(data), "\n\n") {
		p := map[string]string{}
		for _, line := range strings.Split(block, "\n") {
			if key, value, ok := strings.Cut(line, "="); ok {
				p[key] = value
			}
		}
		id := p["Id"]
		if !isConcreteService(id) || p["LoadState"] != "loaded" || !slices.Contains(ids, id) {
			continue
		}
		keys := []string{"Requires", "Requisite", "Wants", "BindsTo", "PartOf", "OnFailure", "OnSuccess", "RequiredBy", "RequisiteOf", "BoundBy", "ConsistsOf", "PropagatesStopTo", "StopPropagatedFrom", "Upholds", "UpheldBy", "Conflicts"}
		unit := serviceUnit{
			ID: id, Description: p["Description"], Load: p["LoadState"], Active: p["ActiveState"], Sub: p["SubState"],
			Source: p["SourcePath"], Fragment: p["FragmentPath"], DropIns: p["DropInPaths"],
			ExecStart: p["ExecStart"], ExecStartPre: p["ExecStartPre"], User: p["User"],
			Activated: p["ActiveEnterTimestampMonotonic"], CanStart: p["CanStart"] == "yes", CanStop: p["CanStop"] == "yes",
		}
		var dependencies []string
		for _, key := range keys {
			for _, dependency := range strings.Fields(p[key]) {
				if key == "Wants" && dependency == rootlessNetworkWait && owner.UID != 0 &&
					filepath.Ext(unit.quadletSource()) == ".container" {
					unit.NetworkWait = true
				} else {
					dependencies = append(dependencies, dependency)
				}
			}
		}
		unit.Dependencies = strings.Join(dependencies, " ")
		result = append(result, unit)
	}
	return result, nil
}

func (u serviceUnit) quadletSource() string {
	switch filepath.Ext(u.Source) {
	case ".container", ".pod", ".kube", ".volume", ".network", ".image", ".build", ".artifact":
		// A SourcePath string alone can also be set by an ordinary unit.
		if strings.HasPrefix(u.Fragment, "/run/systemd/generator") || strings.HasPrefix(u.Fragment, "/run/user/") && strings.Contains(u.Fragment, "/systemd/generator") {
			return filepath.Base(u.Source)
		}
	}
	return ""
}

// Only commands whose executable is Podman itself supply association metadata.
// systemctl show reports argv and the resolved executable in the same record.
func podmanArgs(record string) []string {
	const prefix = "{ path="
	const marker = " ; argv[]="
	for _, segment := range strings.Split(record, " }") {
		segment = strings.TrimSpace(segment)
		segment = strings.TrimPrefix(segment, ";")
		segment = strings.TrimSpace(segment)
		executable, rest, found := strings.Cut(strings.TrimPrefix(segment, prefix), marker)
		if !found || executable != "/usr/bin/podman" {
			continue
		}
		argv, _, found := strings.Cut(rest, " ;")
		if found {
			fields := strings.Fields(argv)
			if len(fields) > 1 && filepath.Base(fields[0]) == "podman" {
				return fields[1:]
			}
		}
	}
	return nil
}

func (u serviceUnit) relates(kind, id, name string) bool {
	start := podmanArgs(u.ExecStart)
	pre := podmanArgs(u.ExecStartPre)
	target := func(value string) bool { return value == id || value == name && resourceName.MatchString(name) }
	if kind == "pods" {
		if len(pre) >= 3 && pre[0] == "pod" && pre[1] == "create" && hasNamedTarget(pre[2:], target) {
			return true
		}
		return len(start) == 3 && start[0] == "pod" && start[1] == "start" && target(start[2])
	}
	if len(start) > 0 && start[0] == "container" {
		start = start[1:]
	}
	if len(start) >= 2 && start[0] == "run" && hasNamedTarget(start[1:], target) {
		return true
	}
	return len(start) == 2 && start[0] == "start" && target(start[1])
}

// Only option positions before the image or the command count. Unknown
// separate-value flags fail closed so application argv cannot spoof --name.
func hasNamedTarget(args []string, target func(string) bool) bool {
	values := []string{
		"--annotation", "--authfile", "--cap-add", "--cap-drop", "--cgroups", "--cidfile", "--conmon-pidfile",
		"--device", "--dns", "--dns-option", "--dns-search", "--entrypoint", "--env", "--env-file",
		"--exit-policy", "--group-add", "--health-cmd", "--health-interval", "--health-on-failure", "--health-retries",
		"--health-start-period", "--health-startup-cmd", "--health-startup-interval", "--health-startup-retries",
		"--health-startup-success", "--health-startup-timeout", "--health-timeout", "--hostname", "--infra-conmon-pidfile",
		"--infra-image", "--infra-name", "--ip", "--ip6", "--label", "--label-file", "--log-driver", "--log-opt",
		"--memory", "--mount", "--name", "--network", "--network-alias", "--pids-limit", "--pod", "--pod-id-file",
		"--publish", "--pull", "--restart", "--retry", "--retry-delay", "--sdnotify", "--secret",
		"--security-opt", "--shm-size", "--stop-signal", "--stop-timeout", "--sysctl", "--tmpfs", "--tz", "--uidmap",
		"--ulimit", "--unsetenv", "--user", "--userns", "--volume", "--workdir", "-e", "-p", "-u", "-v", "-w",
	}
	flags := []string{"--detach", "--env-host", "--init", "--interactive", "--no-healthcheck", "--no-hosts", "--privileged", "--quiet", "--read-only", "--replace", "--rm", "--tty", "-d", "-i", "-q", "-t", "-it"}
	name := ""
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--" || !strings.HasPrefix(arg, "-") {
			break
		}
		key, value, assigned := strings.Cut(arg, "=")
		if !assigned && slices.Contains(values, key) && i+1 < len(args) {
			i++
			value, assigned = args[i], true
		}
		if !assigned && !slices.Contains(flags, key) {
			return false
		}
		if key == "--name" {
			if name != "" || !resourceName.MatchString(value) {
				return false
			}
			name = value
		}
	}
	return name != "" && target(name)
}

func (u serviceUnit) podmanRelated() bool {
	return u.quadletSource() != "" || len(podmanArgs(u.ExecStart)) != 0 || len(podmanArgs(u.ExecStartPre)) != 0
}

func associatedUnit(units []serviceUnit, kind, id, name, label string) (*serviceUnit, bool) {
	var match *serviceUnit
	for i := range units {
		unit := &units[i]
		if unit.relates(kind, id, name) {
			if match != nil || label != "" && label != unit.ID {
				return nil, true
			}
			match = unit
		}
	}
	return match, match == nil && label != ""
}

func (u serviceUnit) managesWorkload() bool {
	if source := u.quadletSource(); source != "" && filepath.Ext(source) != ".container" && filepath.Ext(source) != ".pod" {
		return false
	}
	cmd := podmanArgs(u.ExecStart)
	if len(cmd) >= 2 && cmd[0] == "container" {
		cmd = cmd[1:]
	}
	userWorkload := func(value string) bool { return resourceName.MatchString(value) && !protectedWorkload(value, "") }
	switch {
	case len(cmd) >= 2 && cmd[0] == "run":
		return hasNamedTarget(cmd[1:], userWorkload)
	case len(cmd) == 2 && cmd[0] == "start":
		return userWorkload(cmd[1])
	case len(cmd) >= 3 && cmd[0] == "pod" && cmd[1] == "start":
		if source := u.quadletSource(); filepath.Ext(source) == ".pod" {
			pre := podmanArgs(u.ExecStartPre)
			return len(pre) >= 3 && pre[0] == "pod" && pre[1] == "create" && hasNamedTarget(pre[2:], userWorkload)
		}
		return len(cmd) == 3 && userWorkload(cmd[2])
	default:
		return false
	}
}

func serviceAllowed(owner Context, unit serviceUnit, update bool) bool {
	if !safeService(unit.ID) || !unit.managesWorkload() || unit.Load != "loaded" || !unitMatchesContext(owner, unit) {
		return false
	}
	for _, dep := range strings.Fields(unit.Dependencies) {
		if isConcreteService(dep) {
			// A deployment with additional services is not safe for isolated remote updates.
			if update || !safeService(dep) && !compatibleSystemDependency(dep) {
				return false
			}
		} else if update && dep != "shutdown.target" && dep != "basic.target" && dep != "default.target" && dep != "sysinit.target" && dep != "network.target" && dep != "network-online.target" && dep != "-.mount" && !strings.HasSuffix(dep, ".slice") {
			return false
		}
	}
	if update {
		return slices.Contains(owner.UpdateServices, unit.ID)
	}
	return slices.Contains(owner.ServiceActions, unit.ID)
}

func unitMatchesContext(owner Context, unit serviceUnit) bool {
	return owner.UID != 0 || unit.User == "" || unit.User == "root" || unit.User == "0"
}

func verifiedNetworkWait(unit serviceUnit, units []serviceUnit) bool {
	return !unit.NetworkWait || slices.ContainsFunc(units, func(candidate serviceUnit) bool {
		return candidate.ID == rootlessNetworkWait && candidate.Load == "loaded" &&
			candidate.Fragment == "/usr/lib/systemd/user/"+rootlessNetworkWait && candidate.DropIns == ""
	})
}

func compatibleSystemDependency(dep string) bool {
	return dep == "systemd-journald.service" || dep == "systemd-user-sessions.service"
}

func serviceResource(owner Context, unit serviceUnit) Resource {
	item := base(owner, unit.ID, unit.ID)
	item.Description = textField(unit.Description, 512)
	item.ActiveState = textField(unit.Active, 32)
	item.SubState = textField(unit.Sub, 32)
	item.State = unit.state()
	item.Source = unit.quadletSource()
	item.Scope = "system"
	if owner.UID != 0 {
		item.Scope = "user"
	}
	if unit.isImmichCompose(owner) {
		item.Source = "Rootless Podman Compose"
	}
	if serviceAllowed(owner, unit, false) {
		item.Actions = serviceActions(unit)
	}
	return item
}

func serviceActions(unit serviceUnit) []string {
	actions := []string{}
	for _, candidate := range lifecycleActions(unit.state()) {
		if candidate == "start" && unit.CanStart || candidate == "stop" && unit.CanStop || candidate == "restart" && unit.CanStart && unit.CanStop {
			actions = append(actions, candidate)
		}
	}
	return actions
}

func (r *Runtime) serviceInventory(ctx context.Context, owner Context) ([]Resource, error) {
	units, err := r.units(ctx, owner)
	if err != nil {
		return nil, err
	}
	containers, containerErr := r.ps(ctx, owner)
	pods, podErr := r.pods(ctx, owner)
	result := make([]Resource, 0)
	for _, unit := range units {
		if (!unit.podmanRelated() && !unit.isImmichCompose(owner)) || !unitMatchesContext(owner, unit) {
			continue
		}
		item := serviceResource(owner, unit)
		if containerErr == nil {
			for _, row := range containers {
				if !row.IsInfra && (unit.relates("containers", row.ID, row.name()) ||
					unit.isImmichCompose(owner) && isImmichComposeContainer(row)) {
					item.ContainerIDs = append(item.ContainerIDs, row.ID)
				}
			}
		}
		if podErr == nil {
			for _, row := range pods {
				if unit.relates("pods", row.ID, row.Name) && item.PodID == "" {
					item.PodID = row.ID
				}
			}
		}
		result = append(result, item)
	}
	return result, nil
}

func (r *Runtime) serviceDetail(ctx context.Context, owner Context, id string) (Resource, error) {
	rows, err := r.serviceInventory(ctx, owner)
	if err != nil {
		return Resource{}, err
	}
	for _, row := range rows {
		if row.ID == id {
			return row, nil
		}
	}
	return Resource{}, absent()
}

func (r *Runtime) serviceAction(ctx context.Context, owner Context, id, action string) (Resource, error) {
	rows, err := r.showUnits(ctx, owner, id)
	if err != nil {
		return Resource{}, err
	}
	if len(rows) != 1 || !serviceAllowed(owner, rows[0], false) || !slices.Contains(serviceActions(rows[0]), action) {
		return Resource{}, denied()
	}
	if _, err := r.manager(ctx, owner, action, "--", id); err != nil {
		return Resource{}, conflict()
	}
	after, err := r.showUnits(ctx, owner, id)
	if err != nil || len(after) != 1 || !verifiesAction(action, after[0].state()) {
		return Resource{}, conflict()
	}
	if action == "restart" && (after[0].Activated == "" || after[0].Activated == rows[0].Activated) {
		return Resource{}, conflict()
	}
	return serviceResource(owner, after[0]), nil
}
