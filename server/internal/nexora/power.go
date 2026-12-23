package nexora

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"
)

type powerAction string

const (
	reboot   powerAction = "reboot"
	shutdown powerAction = "shutdown"
)

type powerExecutor interface {
	permit(context.Context, powerAction) bool
	blocked(context.Context) string
	run(context.Context, powerAction) error
}

type logindPower struct{}

func logindCall(ctx context.Context, args ...string) ([]byte, error) {
	command := append([]string{"--system", "--no-pager", "--allow-interactive-authorization=no", "call", "org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager"}, args...)
	cmd := exec.CommandContext(ctx, "/usr/bin/busctl", command...)
	cmd.Env = []string{"PATH=/usr/bin", "LC_ALL=C"}
	return cmd.Output()
}

func (logindPower) permit(ctx context.Context, action powerAction) bool {
	if os.Geteuid() == 0 {
		return false
	}
	method := "CanReboot"
	if action == shutdown {
		method = "CanPowerOff"
	}
	data, err := logindCall(ctx, method)
	return err == nil && strings.TrimSpace(string(data)) == `s "yes"`
}

func (logindPower) run(ctx context.Context, action powerAction) error {
	if os.Geteuid() == 0 {
		return errors.New("power executor requires an unprivileged user")
	}
	var method string
	switch action {
	case reboot:
		method = "Reboot"
	case shutdown:
		method = "PowerOff"
	default:
		return errors.New("unknown power operation")
	}
	_, err := logindCall(ctx, method, "b", "false")
	return err
}

func fileInUse(path string, locks []byte) bool {
	var st unix.Stat_t
	err := unix.Stat(path, &st)
	if errors.Is(err, unix.ENOENT) {
		return false
	}
	if err != nil {
		return true
	}
	for line := range strings.Lines(string(locks)) {
		for _, field := range strings.Fields(line) {
			parts := strings.Split(field, ":")
			if len(parts) != 3 {
				continue
			}
			major, merr := strconv.ParseUint(parts[0], 16, 32)
			minor, nerr := strconv.ParseUint(parts[1], 16, 32)
			inode, ierr := strconv.ParseUint(parts[2], 10, 64)
			if merr == nil && nerr == nil && ierr == nil && uint32(major) == unix.Major(uint64(st.Dev)) && uint32(minor) == unix.Minor(uint64(st.Dev)) && inode == st.Ino {
				return true
			}
		}
	}
	return false
}

func logindProperty(ctx context.Context, property string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, "/usr/bin/busctl", "--system", "--no-pager", "get-property",
		"org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager", property)
	cmd.Env = []string{"PATH=/usr/bin", "LC_ALL=C"}
	return cmd.Output()
}

func packageUpdateActive(path string) bool {
	_, err := os.Lstat(path)
	return !errors.Is(err, os.ErrNotExist)
}

func (logindPower) blocked(ctx context.Context) string {
	preparing, err := logindProperty(ctx, "PreparingForShutdown")
	if err != nil {
		return "maintenance_status_unavailable"
	}
	switch strings.TrimSpace(string(preparing)) {
	case "b true":
		return "power_operation_pending"
	case "b false":
	default:
		return "maintenance_status_unavailable"
	}
	inhibited, err := logindProperty(ctx, "BlockInhibited")
	if err != nil {
		return "maintenance_status_unavailable"
	}
	prefix, quoted, ok := strings.Cut(strings.TrimSpace(string(inhibited)), " ")
	inhibitors, err := strconv.Unquote(quoted)
	if !ok || prefix != "s" || err != nil {
		return "maintenance_status_unavailable"
	}
	for _, what := range strings.Split(inhibitors, ":") {
		if what == "shutdown" {
			return "shutdown_inhibited"
		}
	}

	if packageUpdateActive("/var/lib/pacman/db.lck") {
		return "package_update_active"
	}
	locks, err := os.ReadFile("/proc/locks")
	if err != nil {
		return "maintenance_status_unavailable"
	}
	_, updatesRunnerErr := os.Lstat("/usr/local/libexec/nexora-system-update")
	if updatesRunnerErr != nil && !errors.Is(updatesRunnerErr, os.ErrNotExist) {
		return "maintenance_status_unavailable"
	}
	for _, path := range []string{"/run/nexora-update.lock", "/run/nexora-update-admission.lock"} {
		if updatesRunnerErr == nil {
			var info unix.Stat_t
			if unix.Lstat(path, &info) != nil || info.Uid != 0 ||
				info.Mode&unix.S_IFMT != unix.S_IFREG || info.Mode&0o022 != 0 {
				return "maintenance_status_unavailable"
			}
		}
		if fileInUse(path, locks) {
			return "package_update_active"
		}
	}
	for _, path := range []string{"/run/nexora-storage.lock", "/run/nexora-deploy.lock"} {
		if fileInUse(path, locks) {
			return "nexora_maintenance_active"
		}
	}
	md, err := os.ReadFile("/proc/mdstat")
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return "maintenance_status_unavailable"
	}
	for _, op := range []string{"resync", "recovery", "reshape", "check", "repair"} {
		for line := range strings.Lines(string(md)) {
			if strings.Contains(line, op+" =") {
				return "raid_maintenance_active"
			}
		}
	}
	cmd := exec.CommandContext(ctx, "/usr/bin/systemctl", "--system", "--no-pager", "--no-ask-password",
		"list-units", "--type=service", "--state=active,activating", "--output=json")
	cmd.Env = []string{"PATH=/usr/bin", "LC_ALL=C"}
	body, err := cmd.Output()
	if err != nil {
		return "maintenance_status_unavailable"
	}
	var units []struct{ Unit, Sub string }
	if json.Unmarshal(body, &units) != nil {
		return "maintenance_status_unavailable"
	}
	for _, u := range units {
		if u.Sub == "exited" {
			continue
		}
		for _, name := range []string{"backup", "restic", "borg", "rsnapshot", "snapper", "pacman", "btrfs-scrub"} {
			if strings.Contains(strings.ToLower(u.Unit), name) {
				return "system_maintenance_active"
			}
		}
	}
	// logind revalidates authorization and inhibitors atomically when executing.
	return ""
}

type powerTicket struct {
	nonce   string
	expires time.Time
}

type powerOperation struct {
	ID      string      `json:"id"`
	Action  powerAction `json:"action"`
	State   string      `json:"state"`
	Reason  string      `json:"reason,omitempty"`
	started time.Time
}

type powerController struct {
	executor powerExecutor
	bootID   string
	host     string
	mu       sync.Mutex
	tickets  map[[32]byte]powerTicket
	last     powerOperation
	delay    time.Duration
}

func (a *api) powerRoutes(mux *http.ServeMux) {
	boot, _ := os.ReadFile("/proc/sys/kernel/random/boot_id")
	host, _ := os.Hostname()
	a.registerPower(mux, &powerController{executor: logindPower{}, bootID: strings.TrimSpace(string(boot)), host: host,
		tickets: make(map[[32]byte]powerTicket), delay: 700 * time.Millisecond})
}

func (a *api) registerPower(mux *http.ServeMux, p *powerController) {
	mux.HandleFunc("GET /api/v1/power/status", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, d []byte) {
		reply(w, http.StatusOK, p.status(r.Context(), [32]byte(d)))
	}))
	for _, action := range []powerAction{reboot, shutdown} {
		mux.HandleFunc("POST /api/v1/power/"+string(action), a.authenticated(func(w http.ResponseWriter, r *http.Request, account administrator, d []byte) {
			var form struct {
				ID string `json:"request_id"`
			}
			if DecodeJSON(http.MaxBytesReader(w, r.Body, 512), &form) != nil {
				apiError(w, 400, "invalid_power_request")
				return
			}
			op, code, reason := p.accept(r.Context(), [32]byte(d), action, form.ID)
			if reason != "" {
				apiError(w, code, reason)
				return
			}
			if a.store != nil {
				ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), time.Second)
				if err := a.store.AddNotification(ctx, NotificationInput{
					Category: "system", Severity: "info", Title: "Server power operation scheduled",
					Description: "An administrator requested a graceful " + string(action) + ".",
					Actor:       account.Username, Resource: op.ID, Route: "Home", Key: "power:" + op.ID,
				}); err != nil {
					log.Print("Could not record accepted power operation")
				}
				cancel()
			}
			reply(w, http.StatusAccepted, op)
			_ = http.NewResponseController(w).Flush()
			go p.execute(op)
		}))
	}
}

func (p *powerController) expireOperation(now time.Time) {
	if (p.last.State == "accepted" || p.last.State == "dispatched") && now.Sub(p.last.started) > 2*time.Minute {
		p.last.State = "failed"
		p.last.Reason = "power_operation_unconfirmed"
	}
}

func (p *powerController) status(ctx context.Context, key [32]byte) map[string]any {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	restart, off := p.bootID != "" && p.executor.permit(ctx, reboot), p.bootID != "" && p.executor.permit(ctx, shutdown)
	p.mu.Lock()
	defer p.mu.Unlock()
	now := time.Now()
	p.expireOperation(now)
	result := map[string]any{"hostname": p.host, "boot_id": p.bootID, "can_reboot": restart, "can_shutdown": off, "operation": p.last}
	if !restart && !off || p.last.State == "accepted" || p.last.State == "dispatched" {
		return result
	}
	for id, ticket := range p.tickets {
		if !now.Before(ticket.expires) {
			delete(p.tickets, id)
		}
	}
	if t, ok := p.tickets[key]; ok {
		result["request_id"] = t.nonce
		return result
	}
	if len(p.tickets) >= 64 {
		return result
	}
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return result
	}
	id := hex.EncodeToString(nonce[:])
	p.tickets[key] = powerTicket{id, now.Add(90 * time.Second)}
	result["request_id"] = id
	return result
}

func (p *powerController) accept(ctx context.Context, key [32]byte, action powerAction, id string) (powerOperation, int, string) {
	empty := powerOperation{}
	p.mu.Lock()
	defer p.mu.Unlock()
	now := time.Now()
	p.expireOperation(now)
	if p.last.State == "accepted" || p.last.State == "dispatched" {
		return empty, 409, "power_operation_pending"
	}
	ticket, exists := p.tickets[key]
	if !exists || !now.Before(ticket.expires) || subtle.ConstantTimeCompare([]byte(id), []byte(ticket.nonce)) != 1 {
		return empty, 409, "invalid_or_expired_power_request"
	}
	delete(p.tickets, key)
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	if p.bootID == "" || !p.executor.permit(ctx, action) {
		return empty, 403, "power_not_authorized"
	}
	if reason := p.executor.blocked(ctx); reason != "" {
		return empty, 409, reason
	}
	p.last = powerOperation{ID: id, Action: action, State: "accepted", started: now}
	clear(p.tickets)
	log.Printf("Graceful power operation accepted: %s", action)
	return p.last, 202, ""
}

func (p *powerController) execute(op powerOperation) {
	time.Sleep(p.delay)
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	state, reason := "dispatched", ""
	if reason = p.executor.blocked(ctx); reason != "" {
		state = "failed"
	} else if err := p.executor.run(ctx, op.Action); err != nil {
		state, reason = "failed", "power_operation_rejected_or_unconfirmed"
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.last.ID == op.ID {
		p.last.State, p.last.Reason = state, reason
	}
	log.Printf("Graceful power operation %s: %s %s", op.Action, state, reason)
}
