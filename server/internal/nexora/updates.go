package nexora

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	updateCheckInterval = 6 * time.Hour
	updateCheckCooldown = 15 * time.Second
	updateRetryInterval = 30 * time.Minute
	updateResultLimit   = 2 << 20
)

type archPackageUpdate struct {
	Name             string   `json:"name"`
	InstalledVersion string   `json:"installed_version"`
	AvailableVersion string   `json:"available_version"`
	SecurityFix      bool     `json:"security_fix"`
	Severity         string   `json:"severity,omitempty"`
	CVEs             []string `json:"cves,omitempty"`
}

type archVulnerability struct {
	Name             string   `json:"package"`
	InstalledVersion string   `json:"installed_version,omitempty"`
	FixedVersion     string   `json:"fixed_version,omitempty"`
	Severity         string   `json:"severity,omitempty"`
	CVEs             []string `json:"cves,omitempty"`
	AdvisoryURL      string   `json:"advisory_url,omitempty"`
}

type archUpdateSecurity struct {
	Status    string              `json:"status"`
	CheckedAt *time.Time          `json:"checked_at,omitempty"`
	FixCount  *int                `json:"fix_count"`
	Fixed     []archVulnerability `json:"fixed"`
	Unfixed   []archVulnerability `json:"unfixed"`
	Unknown   []archVulnerability `json:"unknown"`
}

type archUpdateSnapshot struct {
	Status        string              `json:"status"`
	CheckedAt     *time.Time          `json:"checked_at,omitempty"`
	Packages      []archPackageUpdate `json:"packages"`
	Available     *int                `json:"available_count"`
	Security      archUpdateSecurity  `json:"security"`
	Announcements archUpdateNews      `json:"announcements"`
	Error         string              `json:"error,omitempty"`
}

type archCommand func(context.Context, []string, string, ...string) ([]byte, []byte, int)

type archUpdateMonitor struct {
	mu        sync.Mutex
	load      sync.Once
	run       archCommand
	tracker   func(context.Context) ([]byte, error)
	news      func(context.Context, time.Time) archUpdateNews
	now       func() time.Time
	stateDir  string
	lastCheck time.Time
	running   bool
	current   archUpdateSnapshot
}

var systemUpdateMonitor = archUpdateMonitor{
	run:     runArchCommand,
	tracker: fetchArchSecurityTracker,
	news:    fetchArchUpdateNews,
	now:     time.Now,
}

// startUpdateChecks starts the process-owned read-only check loop.
func startUpdateChecks(ctx context.Context) {
	go func() {
		systemUpdateMonitor.read(ctx, false)
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				systemUpdateMonitor.read(ctx, false)
			}
		}
	}()
}

func (a *api) updateRoutes(mux *http.ServeMux) {
	for _, route := range []string{"GET /api/v1/updates", "POST /api/v1/updates/check"} {
		mux.HandleFunc(route, a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
			if !validArchUpdateRequest(r) {
				apiError(w, http.StatusBadRequest, "invalid_update_request")
				return
			}
			snapshot, err := checkerSnapshot(r.Context(), checkerSocket, r.Method == http.MethodPost)
			if err != nil {
				apiError(w, http.StatusServiceUnavailable, "update_checker_unavailable")
				return
			}
			reply(w, http.StatusOK, snapshot)
		}))
	}
}

func validArchUpdateRequest(r *http.Request) bool {
	if r.URL.RawQuery != "" {
		return false
	}
	if r.Method == http.MethodGet {
		return r.ContentLength == 0
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, 33))
	trimmed := bytes.TrimSpace(body)
	return err == nil && len(body) <= 32 && (len(trimmed) == 0 || bytes.Equal(trimmed, []byte("{}")))
}

func (m *archUpdateMonitor) read(ctx context.Context, manual bool) archUpdateSnapshot {
	m.load.Do(func() {
		m.current = archUpdateSnapshot{
			Status:        "checking",
			Packages:      []archPackageUpdate{},
			Security:      unavailableArchSecurity(),
			Announcements: unavailableArchNews(),
		}
		if m.stateDir == "" {
			m.stateDir = os.Getenv("STATE_DIRECTORY")
		}
		if filepath.IsAbs(m.stateDir) {
			m.restore()
		}
	})
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.now()
	age := now.Sub(m.lastCheck)
	interval := updateCheckInterval
	if m.current.Error != "" {
		interval = updateRetryInterval
	}
	if !m.running && (m.lastCheck.IsZero() || age < 0 || age >= interval ||
		(manual && age >= updateCheckCooldown)) && ctx.Err() == nil {
		m.running = true
		m.lastCheck = now
		m.current.Status = "checking"
		m.current.Error = ""
		go m.check(ctx)
	}
	return m.current
}

func (m *archUpdateMonitor) restore() {
	f, err := os.Open(filepath.Join(m.stateDir, "system-updates.json"))
	if err != nil {
		return
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, updateResultLimit+1))
	var saved archUpdateSnapshot
	if err != nil || len(data) > updateResultLimit || json.Unmarshal(data, &saved) != nil {
		return
	}
	if saved.CheckedAt != nil && (saved.Available == nil || *saved.Available != len(saved.Packages)) {
		return
	}
	switch saved.Status {
	case "available", "current":
		if saved.CheckedAt == nil {
			return
		}
		m.lastCheck = *saved.CheckedAt
	case "failed", "repository_unavailable":
		// Schedule a retry while retaining the recorded last-success timestamp.
	default:
		return
	}
	m.current = saved
}

func (m *archUpdateMonitor) persist(snapshot archUpdateSnapshot) {
	if !filepath.IsAbs(m.stateDir) {
		return
	}
	data, err := json.Marshal(snapshot)
	if err != nil || len(data) > updateResultLimit {
		return
	}
	f, err := os.CreateTemp(m.stateDir, ".system-updates-")
	if err != nil {
		return
	}
	defer os.Remove(f.Name())
	_, writeErr := f.Write(data)
	if err = f.Close(); err == nil && writeErr == nil {
		_ = os.Rename(f.Name(), filepath.Join(m.stateDir, "system-updates.json"))
	}
}

func (m *archUpdateMonitor) check(ctx context.Context) {
	packages, status, reason := m.packages(ctx)
	m.mu.Lock()
	result := m.current
	m.mu.Unlock()
	result.Status, result.Error = status, reason
	result.Announcements = retainArchNews(m.news(ctx, m.now()), result.Announcements, m.now().UTC())
	if reason == "" {
		count, checkedAt := len(packages), m.now().UTC()
		result.Packages, result.Available, result.CheckedAt = packages, &count, &checkedAt
	} else {
		packages = nil
	}
	result.Security = retainArchSecurity(m.security(ctx, packages), result.Security, m.now().UTC())
	m.persist(result)
	m.mu.Lock()
	m.current, m.running = result, false
	m.mu.Unlock()
}

var (
	archPackageName = regexp.MustCompile(`^[A-Za-z0-9_@.+][A-Za-z0-9_@.+-]{0,253}$`)
	archVersion     = regexp.MustCompile(`^[0-9A-Za-z_+.][0-9A-Za-z_+:.~-]{0,253}$`)
)

func (m *archUpdateMonitor) packages(ctx context.Context) ([]archPackageUpdate, string, string) {
	dir, cleanup, err := m.packageCache()
	if err != nil {
		return nil, "failed", "isolated_database_unavailable"
	}
	defer cleanup()
	ctx, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	if err := syncArchDatabases(ctx, dir, m.run); err != nil {
		log.Printf("Arch update check: %v", err)
		return nil, "repository_unavailable", "repository_check_failed"
	}
	output, diagnostic, code := m.run(ctx, []string{"CHECKUPDATES_DB=" + dir}, "/usr/bin/checkupdates", "--nosync", "--nocolor")
	if code == -2 {
		return nil, "failed", "checkupdates_unavailable"
	}
	if code != 0 && code != 2 {
		if strings.Contains(strings.ToLower(string(diagnostic)), "cannot fetch updates") ||
			errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, "repository_unavailable", "repository_check_failed"
		}
		return nil, "failed", "package_check_failed"
	}
	packages, ok := parseArchPackageUpdates(string(output))
	if !ok || (code == 2 && len(packages) != 0) || (code == 0 && len(packages) == 0) {
		return nil, "failed", "invalid_package_result"
	}
	if len(packages) == 0 {
		return packages, "current", ""
	}
	return packages, "available", ""
}

// The system DownloadUser (normally alpm) may not be mapped inside
// the checker sandbox. Sync only the isolated DB as the unprivileged
// checker, retaining the host's resolved repository and signature policy.
func syncArchDatabases(ctx context.Context, dir string, run archCommand) error {
	raw, _, code := run(ctx, nil, "/usr/bin/pacman-conf")
	if code != 0 || !bytes.HasPrefix(raw, []byte("[options]")) {
		return errors.New("cannot resolve pacman configuration")
	}
	var config strings.Builder
	localDB := "/var/lib/pacman"
	for line := range strings.Lines(string(raw)) {
		key, value, _ := strings.Cut(line, "=")
		switch strings.TrimSpace(key) {
		case "DownloadUser":
			continue
		case "DBPath":
			localDB = strings.TrimSpace(value)
		}
		config.WriteString(line)
	}
	if !filepath.IsAbs(localDB) || filepath.Clean(dir) == filepath.Clean(localDB) {
		return errors.New("invalid package database path")
	}
	link := filepath.Join(dir, "local")
	target := filepath.Join(localDB, "local")
	if err := os.Symlink(target, link); err != nil {
		// checkupdates appends /local to a DBPath that often ends in /.
		// Accept redundant separators but never reinterpret traversal.
		if existing, err := os.Readlink(link); err != nil || strings.Contains(existing, "/../") || filepath.Clean(existing) != target {
			return errors.New("unexpected local package database link")
		}
	}
	file, err := os.CreateTemp(dir, "pacman-*.conf")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	_, writeErr := file.WriteString(config.String())
	if err := file.Close(); err != nil || writeErr != nil {
		return errors.New("cannot write temporary package configuration")
	}
	_, _, code = run(ctx, nil, "/usr/bin/fakeroot", "--", "/usr/bin/pacman",
		"-Sy", "--config", file.Name(), "--disable-sandbox-filesystem",
		"--dbpath", dir, "--logfile", "/dev/null")
	if code != 0 {
		return errors.New("isolated package sync failed")
	}
	return nil
}

func (m *archUpdateMonitor) packageCache() (string, func(), error) {
	if filepath.IsAbs(m.stateDir) {
		dir := filepath.Join(m.stateDir, "checkupdates")
		if err := os.Mkdir(dir, 0o700); err != nil && !errors.Is(err, os.ErrExist) {
			return "", nil, err
		}
		info, err := os.Lstat(dir)
		if err != nil {
			return "", nil, err
		}
		if !info.IsDir() || info.Mode().Perm()&0o077 != 0 {
			return "", nil, errors.New("Arch update cache is not a private directory")
		}
		return dir, func() {}, nil
	}
	dir, err := os.MkdirTemp("", "nexora-checkupdates-")
	return dir, func() { _ = os.RemoveAll(dir) }, err
}

func parseArchPackageUpdates(output string) ([]archPackageUpdate, bool) {
	packages := []archPackageUpdate{}
	seen := make(map[string]bool)
	for line := range strings.Lines(output) {
		fields := strings.Fields(line)
		if len(fields) == 0 {
			continue
		}
		if len(fields) != 4 || fields[2] != "->" || !archPackageName.MatchString(fields[0]) ||
			!archVersion.MatchString(fields[1]) || !archVersion.MatchString(fields[3]) ||
			seen[fields[0]] || len(packages) >= 4096 {
			return nil, false
		}
		seen[fields[0]] = true
		packages = append(packages, archPackageUpdate{Name: fields[0], InstalledVersion: fields[1], AvailableVersion: fields[3]})
	}
	slices.SortFunc(packages, func(a, b archPackageUpdate) int { return strings.Compare(a.Name, b.Name) })
	return packages, true
}

type archOutput struct {
	bytes.Buffer
	limit int
}

func (b *archOutput) Write(p []byte) (int, error) {
	if len(p) > b.limit-b.Len() {
		return 0, errors.New("Arch command output exceeded its limit")
	}
	return b.Buffer.Write(p)
}

func runArchCommand(ctx context.Context, env []string, path string, args ...string) ([]byte, []byte, int) {
	cmd := exec.CommandContext(ctx, path, args...)
	cmd.Env = append([]string{"PATH=/usr/bin", "LC_ALL=C", "HOME=/nonexistent"}, env...)
	// A timed-out checkupdates shell can leave fakeroot and pacman behind.
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	cmd.WaitDelay = 2 * time.Second
	out, diagnostic := &archOutput{limit: updateResultLimit}, &archOutput{limit: 64 << 10}
	cmd.Stdout, cmd.Stderr = out, diagnostic
	err := cmd.Run()
	code := 0
	if err != nil {
		code = -1
		var exit *exec.ExitError
		if errors.Is(err, os.ErrNotExist) {
			code = -2
		} else if errors.As(err, &exit) {
			code = exit.ExitCode()
		}
	}
	return out.Bytes(), diagnostic.Bytes(), code
}
