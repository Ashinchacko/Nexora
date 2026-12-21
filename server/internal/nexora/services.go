package nexora

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const servicePolicy = "/etc/nexora/service-management.json"

var discoveredServiceID = regexp.MustCompile(`^(?:[a-zA-Z0-9_:.@-]|\\x[0-9a-fA-F]{2})+\.service$`)

var serviceID = regexp.MustCompile(`^[a-zA-Z0-9_:][a-zA-Z0-9_:.@-]{0,246}\.service$`)

type serviceUnit struct {
	Type          string   `json:"type,omitempty"`
	Completed     bool     `json:"completed,omitempty"`
	LogsAvailable bool     `json:"logs_available,omitempty"`
	ID            string   `json:"id"`
	Description   string   `json:"description"`
	Load          string   `json:"load_state"`
	Active        string   `json:"active_state"`
	Sub           string   `json:"sub_state"`
	File          string   `json:"unit_file_state"`
	Status        string   `json:"status"`
	Enabled       *bool    `json:"enabled"`
	Masked        bool     `json:"masked"`
	CanStart      bool     `json:"can_start"`
	CanStop       bool     `json:"can_stop"`
	CanReload     bool     `json:"can_reload"`
	PID           uint64   `json:"main_pid,omitempty"`
	Since         int64    `json:"activated_at,omitempty"`
	Actions       []string `json:"allowed_actions"`
}

type serviceMonitor struct {
	mu      sync.Mutex
	at      time.Time
	units   []serviceUnit
	operate sync.Mutex
}

func systemctl(ctx context.Context, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, "/usr/bin/systemctl", append([]string{"--system", "--no-pager", "--no-ask-password", "--plain"}, args...)...)
	cmd.Env = []string{"PATH=/usr/bin", "LC_ALL=C", "TZ=UTC", "SYSTEMD_COLORS=0"}
	var output bytes.Buffer
	cmd.Stdout = &output
	if err := cmd.Run(); err != nil {
		return output.Bytes(), err
	}
	return output.Bytes(), nil
}

func unitStatus(active, sub string) string {
	switch active {
	case "active":
		switch sub {
		case "running":
			return "running"
		case "exited":
			return "active_exited"
		}
		return "active"
	case "inactive":
		return "stopped"
	case "failed", "activating", "deactivating", "reloading", "refreshing", "maintenance":
		return active
	default:
		return "unknown"
	}
}

func properties(data []byte) map[string]string {
	p := map[string]string{}
	for _, line := range strings.Split(string(data), "\n") {
		if key, value, ok := strings.Cut(line, "="); ok {
			p[key] = value
		}
	}
	return p
}

func unitFields(u serviceUnit, p map[string]string) serviceUnit {
	u.Description = p["Description"]
	u.Type = p["Type"]
	exit, _ := strconv.ParseUint(p["ExecMainExitTimestampMonotonic"], 10, 64)
	u.Completed = u.Type == "oneshot" && p["Result"] == "success" && exit > 0 &&
		(p["ActiveState"] == "inactive" || p["ActiveState"] == "active" && p["SubState"] == "exited")
	u.Load, u.Active, u.Sub = p["LoadState"], p["ActiveState"], p["SubState"]
	if p["UnitFileState"] != "" {
		u.File = p["UnitFileState"]
	}
	u.CanStart, u.CanStop, u.CanReload = p["CanStart"] == "yes", p["CanStop"] == "yes", p["CanReload"] == "yes"
	u.PID, _ = strconv.ParseUint(p["MainPID"], 10, 64)
	if u.Active == "active" || u.Active == "reloading" {
		if t, err := time.Parse("Mon 2006-01-02 15:04:05 MST", p["ActiveEnterTimestamp"]); err == nil {
			u.Since = t.Unix()
		}
	}
	return u
}

func validConcrete(id string) bool {
	return serviceID.MatchString(id) && !strings.HasSuffix(id, "@.service")
}

func (m *serviceMonitor) inventory(ctx context.Context, fresh bool) ([]serviceUnit, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if !fresh && !m.at.IsZero() && time.Since(m.at) < 7*time.Second {
		return m.units, nil
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	var loaded []struct{ Unit, Description, Load, Active, Sub string }
	var files []struct {
		Unit  string `json:"unit_file"`
		State string
	}
	const cols = "Id,Description,LoadState,ActiveState,SubState,UnitFileState,CanStart,CanStop,CanReload,MainPID,ActiveEnterTimestamp,Names,Type,Result,ExecMainExitTimestampMonotonic"
	for _, q := range []struct {
		args []string
		out  any
	}{
		{[]string{"list-units", "--all", "--type=service", "--output=json"}, &loaded},
		{[]string{"list-unit-files", "--type=service", "--output=json"}, &files},
	} {
		body, err := systemctl(ctx, q.args...)
		if err != nil {
			return nil, err
		}
		if err := json.Unmarshal(body, q.out); err != nil {
			return nil, err
		}
	}
	all := map[string]serviceUnit{}
	for _, f := range files {
		id := f.Unit
		if strings.HasPrefix(id, "/") {
			id = id[strings.LastIndex(id, "/")+1:]
		}
		if discoveredServiceID.MatchString(id) && len(id) <= 255 && !strings.HasPrefix(id, "-") {
			all[id] = serviceUnit{ID: id, File: f.State}
		}
	}
	var ids []string
	for _, u := range loaded {
		if !discoveredServiceID.MatchString(u.Unit) || (u.Load == "not-found" && all[u.Unit].ID == "") {
			continue
		}
		item := all[u.Unit]
		item.ID, item.Description, item.Load, item.Active, item.Sub = u.Unit, u.Description, u.Load, u.Active, u.Sub
		all[u.Unit] = item
	}
	for id := range all {
		if !strings.HasSuffix(id, "@.service") && !strings.HasPrefix(id, "-") {
			ids = append(ids, id)
		}
	}
	slices.Sort(ids)
	for chunk := range slices.Chunk(ids, 100) {
		body, err := systemctl(ctx, append([]string{"show", "--property=" + cols, "--"}, chunk...)...)
		if err != nil && len(body) == 0 {
			return nil, err
		}
		for _, block := range strings.Split(string(body), "\n\n") {
			p := properties([]byte(block))
			for _, name := range strings.Fields(p["Id"] + " " + p["Names"]) {
				if u, ok := all[name]; ok {
					all[name] = unitFields(u, p)
				}
			}
		}
	}
	policy := servicePermissions()
	list := make([]serviceUnit, 0, len(all))
	for _, u := range all {
		u.Status = unitStatus(u.Active, u.Sub)
		u.Masked = u.File == "masked" || u.File == "masked-runtime" || u.Load == "masked"
		switch u.File {
		case "enabled", "enabled-runtime":
			x := true
			u.Enabled = &x
		case "disabled", "masked", "masked-runtime":
			x := false
			u.Enabled = &x
		}
		u.Actions = []string{}
		u.LogsAvailable = serviceLogAvailable(u.ID)
		if validConcrete(u.ID) && !criticalUnit(u.ID+" "+u.Description) {
			for _, action := range policy[u.ID] {
				if applicable(u, action) {
					u.Actions = append(u.Actions, action)
				}
			}
		}
		list = append(list, u)
	}
	slices.SortFunc(list, func(a, b serviceUnit) int { return strings.Compare(a.ID, b.ID) })
	m.at, m.units = time.Now(), list
	return list, nil
}

// An administrator installs the root-owned allowlist and a separate unit-scoped
// polkit rule. Absent either, systemd denies remote mutations.
func servicePermissions() map[string][]string {
	info, err := os.Lstat(servicePolicy)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0022 != 0 || info.Size() > 16384 {
		return nil
	}
	if stat, ok := info.Sys().(*syscall.Stat_t); !ok || stat.Uid != 0 {
		return nil
	}
	data, err := os.ReadFile(servicePolicy)
	if err != nil {
		return nil
	}
	var policy map[string][]string
	if json.Unmarshal(data, &policy) != nil {
		return nil
	}
	return policy
}

func criticalUnit(s string) bool {
	s = strings.ToLower(s)
	for _, word := range []string{"nexora", "netbird", "ssh", "network", "firewall", "nftable", "iptables", "netfilter", "systemd", "dbus", "polkit", "resolved", "dns", "dhcp", "wireguard", "wg-quick", "wpa", "iwd", "connman", "openvpn", "tailscale", "wicd", "udev", "socket", "mount", "cryptsetup", "login", "audit", "routing", "routed", "bird", "quagga", "frr", "proxy", "vpn"} {
		if strings.Contains(s, word) {
			return true
		}
	}
	return false
}

func applicable(u serviceUnit, action string) bool {
	if u.Load != "loaded" || u.Masked {
		return false
	}
	switch action {
	case "start":
		return u.CanStart && (u.Active == "inactive" || u.Active == "failed")
	case "stop":
		return u.CanStop && u.Active == "active"
	case "restart":
		return u.CanStop && u.CanStart && u.Active == "active"
	case "reload":
		return u.CanReload && u.Active == "active"
	}
	return false
}

func protectService(ctx context.Context, id string) error {
	// Resolve aliases and refuse services with any system-level dependents.
	// The host owner can opt in an independently managed leaf such as a test worker.
	keys := "Id,Names,Description,Job,RequiredBy,WantedBy,RequisiteOf,BoundBy,UpheldBy,ConsistsOf,PropagatesStopTo,Triggers,TriggeredBy,OnFailure,OnSuccess,Conflicts,ConflictedBy,RefuseManualStart,RefuseManualStop"
	body, err := systemctl(ctx, "show", "--property="+keys, "--", id)
	if err != nil {
		return err
	}
	p := properties(body)
	if p["Id"] != id || p["Names"] != id || p["Job"] != "" || criticalUnit(p["Names"]+" "+p["Description"]) {
		return errors.New("protected unit")
	}
	for _, k := range strings.Split("RequiredBy WantedBy RequisiteOf BoundBy UpheldBy ConsistsOf PropagatesStopTo Triggers TriggeredBy OnFailure OnSuccess", " ") {
		for _, dependency := range strings.Fields(p[k]) {
			// Normal boot dependencies permit stopping an independently enabled service.
			if k == "WantedBy" && (dependency == "multi-user.target" || dependency == "graphical.target") {
				continue
			}
			return fmt.Errorf("protected unit relationship")
		}
	}
	for _, k := range []string{"Conflicts", "ConflictedBy"} {
		for _, dependency := range strings.Fields(p[k]) {
			if dependency != "shutdown.target" {
				return errors.New("protected unit conflict")
			}
		}
	}
	return nil
}

func (a *api) serviceRoutes(mux *http.ServeMux) {
	monitor := new(serviceMonitor)
	mux.HandleFunc("GET /api/v1/services", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		units, err := monitor.inventory(r.Context(), false)
		if err != nil {
			apiError(w, 503, "services_unavailable")
			return
		}
		reply(w, 200, map[string]any{"services": units})
	}))
	mux.HandleFunc("GET /api/v1/services/{id}/logs", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		file, err := openServiceLog(serviceLogDirectory, r.PathValue("id"))
		if err != nil {
			if serviceLogMissing(err) {
				apiError(w, 404, "service_logs_unavailable")
			} else {
				apiError(w, 503, "service_logs_unavailable")
			}
			return
		}
		defer file.Close()
		log, truncated, err := readServiceLog(file)
		if err != nil {
			apiError(w, 503, "service_logs_unavailable")
			return
		}
		reply(w, 200, map[string]any{"text": log, "truncated": truncated})
	}))
	mux.HandleFunc("POST /api/v1/services/{id}/actions", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		id := r.PathValue("id")
		var request struct {
			Action string `json:"action"`
		}
		if !validConcrete(id) || DecodeJSON(http.MaxBytesReader(w, r.Body, 1024), &request) != nil {
			apiError(w, 400, "invalid_service_action")
			return
		}
		if !monitor.operate.TryLock() {
			apiError(w, 409, "service_action_busy")
			return
		}
		defer monitor.operate.Unlock()
		units, err := monitor.inventory(r.Context(), true)
		if err != nil {
			apiError(w, 503, "services_unavailable")
			return
		}
		idx := slices.IndexFunc(units, func(u serviceUnit) bool { return u.ID == id })
		if idx < 0 {
			apiError(w, 404, "service_not_found")
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 3*time.Second)
		defer cancel()
		if !slices.Contains(units[idx].Actions, request.Action) || protectService(ctx, id) != nil {
			apiError(w, 403, "service_action_denied")
			return
		}
		// Wait for systemctl. If the command times out the job can continue;
		// never retry it or represent it as successful.
		_, err = systemctl(ctx, "--job-mode=fail", request.Action, "--", id)
		monitor.mu.Lock()
		monitor.at = time.Time{}
		monitor.mu.Unlock()
		if err != nil {
			if ctx.Err() != nil {
				apiError(w, 504, "service_job_status_unknown")
			} else {
				apiError(w, 409, "service_action_failed_or_denied")
			}
			return
		}
		reply(w, 200, map[string]bool{"completed": true})
	}))
}
