package nexora

import (
	"context"
	"encoding/binary"
	"math"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
)

const (
	processSampleCache = 2500 * time.Millisecond
	processWarmup      = 350 * time.Millisecond
	processMaxInterval = 30 * time.Second
)

type processRow struct {
	State    string   `json:"state"`
	Control  string   `json:"control"`
	Name     string   `json:"name"`
	PID      int      `json:"pid"`
	Start    uint64   `json:"start_ticks"`
	OwnerUID *uint64  `json:"owner_uid"`
	Owner    string   `json:"owner"`
	CPU      *float64 `json:"cpu_percent"`
	RSS      *uint64  `json:"rss_bytes"`
}

type processSnapshot struct {
	Boot      string       `json:"boot_id"`
	Timestamp int64        `json:"timestamp_ms"`
	Total     int          `json:"total"`
	Processes []processRow `json:"processes"`
}

type processSample struct {
	start, ticks uint64
	at           time.Time
}

type processMonitor struct {
	mu             sync.Mutex
	boot           string
	proc           string
	passwd         string
	ticksPerSecond uint64
	at             time.Time
	current        processSnapshot
	previous       map[int]processSample
}

func (a *api) processRoutes(mux *http.ServeMux) {
	boot, _ := os.ReadFile("/proc/sys/kernel/random/boot_id")
	monitor := &processMonitor{
		boot: strings.TrimSpace(string(boot)),
		proc: "/proc", passwd: "/etc/passwd", ticksPerSecond: processClockTicks("/proc/self/auxv"),
	}
	mux.HandleFunc("GET /api/v1/processes", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		state, err := monitor.read(r.Context())
		if err != nil {
			apiError(w, http.StatusServiceUnavailable, "processes_unavailable")
			return
		}
		reply(w, http.StatusOK, state)
	}))
}

func processClockTicks(path string) uint64 {
	data, err := os.ReadFile(path)
	if err != nil {
		return 0
	}
	word := strconv.IntSize / 8
	readWord := func(b []byte) uint64 {
		if word == 4 {
			return uint64(binary.NativeEndian.Uint32(b))
		}
		return binary.NativeEndian.Uint64(b)
	}
	for len(data) >= word*2 {
		tag, value := readWord(data), readWord(data[word:])
		if tag == 0 {
			break
		}
		if tag == 17 {
			return value
		} // Linux AT_CLKTCK, the units used in procfs.
		data = data[word*2:]
	}
	return 0
}

func parseProcessStat(stat string, pid int) (processRow, uint64, bool) {
	prefix := strconv.Itoa(pid) + " ("
	right := strings.LastIndexByte(stat, ')')
	if !strings.HasPrefix(stat, prefix) || right < len(prefix) {
		return processRow{}, 0, false
	}
	fields := strings.Fields(stat[right+1:])
	// Field 3 (state) begins at index 0 after the parenthesized comm field.
	if len(fields) < 20 {
		return processRow{}, 0, false
	}
	user, uerr := strconv.ParseUint(fields[11], 10, 64)
	system, serr := strconv.ParseUint(fields[12], 10, 64)
	start, terr := strconv.ParseUint(fields[19], 10, 64)
	if uerr != nil || serr != nil || terr != nil || user > math.MaxUint64-system {
		return processRow{}, 0, false
	}
	name := strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return '�'
		}
		return r
	}, stat[len(prefix):right])
	state := fields[0]
	if len(state) != 1 || !strings.Contains("RSITtDZ", state) {
		state = "?"
	}
	row := processRow{Name: name, PID: pid, Start: start, State: state, Control: "protected"}
	// stat field 24 is resident memory in pages. Kernel threads have
	// a measured zero here even though status omits their VmRSS field.
	if len(fields) > 21 {
		pages, err := strconv.ParseUint(fields[21], 10, 64)
		pageSize := uint64(os.Getpagesize())
		if err == nil && pages <= math.MaxUint64/pageSize {
			rss := pages * pageSize
			row.RSS = &rss
		}
	}
	return row, user + system, true
}

func localProcessOwners(path string) map[uint64]string {
	names := map[uint64]string{}
	body, _ := os.ReadFile(path)
	for _, line := range strings.Split(string(body), "\n") {
		fields := strings.SplitN(line, ":", 4)
		if len(fields) < 3 || fields[0] == "" {
			continue
		}
		if uid, err := strconv.ParseUint(fields[2], 10, 32); err == nil {
			if _, exists := names[uid]; !exists {
				names[uid] = fields[0]
			}
		}
	}
	return names
}

func fillProcessStatus(row *processRow, data string, names map[uint64]string) {
	for line := range strings.Lines(data) {
		if strings.HasPrefix(line, "Uid:") {
			fields := strings.Fields(strings.TrimPrefix(line, "Uid:"))
			if len(fields) > 1 {
				if uid, err := strconv.ParseUint(fields[1], 10, 32); err == nil {
					row.OwnerUID = &uid
					row.Owner = names[uid]
					if row.Owner == "" {
						row.Owner = strconv.FormatUint(uid, 10)
					}
				}
			}
		}
		if strings.HasPrefix(line, "VmRSS:") {
			fields := strings.Fields(strings.TrimPrefix(line, "VmRSS:"))
			if len(fields) == 2 && fields[1] == "kB" {
				if rss, err := strconv.ParseUint(fields[0], 10, 64); err == nil && rss <= math.MaxUint64/1024 {
					rss *= 1024
					row.RSS = &rss
				}
			}
		}
	}
}

func processCPU(before, after processSample, hz uint64) *float64 {
	elapsed := after.at.Sub(before.at)
	if hz == 0 || elapsed <= 0 || elapsed > processMaxInterval || before.start != after.start || before.ticks > after.ticks {
		return nil
	}
	value := float64(after.ticks-before.ticks) * 100 / (float64(hz) * elapsed.Seconds())
	return &value
}

func (m *processMonitor) read(ctx context.Context) (processSnapshot, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now()
	if err := ctx.Err(); err != nil {
		return processSnapshot{}, err
	}
	if !m.at.IsZero() && now.Sub(m.at) < processSampleCache {
		return m.current, nil
	}
	previous := m.previous
	if m.ticksPerSecond > 0 && (len(previous) == 0 || now.Sub(m.at) >= processMaxInterval) {
		// Prime the CPU baseline once after an idle gap. The existing API
		// timeout is long enough to serve measured deltas on the first poll.
		_, baseline, err := m.collect(ctx, nil)
		if err != nil {
			return processSnapshot{}, err
		}
		timer := time.NewTimer(processWarmup)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return processSnapshot{}, ctx.Err()
		case <-timer.C:
			previous = baseline
		}
	}
	rows, next, err := m.collect(ctx, previous)
	if err != nil {
		return processSnapshot{}, err
	}
	now = time.Now()
	m.current = processSnapshot{Boot: m.boot, Timestamp: now.UnixMilli(), Total: len(rows), Processes: rows}
	m.at = now
	m.previous = next
	return m.current, nil
}

func (m *processMonitor) collect(ctx context.Context, previous map[int]processSample) ([]processRow, map[int]processSample, error) {
	entries, err := os.ReadDir(m.proc)
	if err != nil {
		return nil, nil, err
	}
	names := localProcessOwners(m.passwd)
	rows := make([]processRow, 0)
	next := make(map[int]processSample)
	for _, entry := range entries {
		if err := ctx.Err(); err != nil {
			return nil, nil, err
		}
		pid, err := strconv.Atoi(entry.Name())
		if err != nil || pid <= 0 || !entry.IsDir() {
			continue
		}
		// A pinned proc directory cannot resolve to a replacement process after exit.
		dir, err := os.OpenRoot(filepath.Join(m.proc, entry.Name()))
		if err != nil {
			continue
		}
		stat, statErr := dir.ReadFile("stat")
		at := time.Now()
		status, _ := dir.ReadFile("status")
		cgroup, _ := dir.ReadFile("cgroup")
		dir.Close()
		if statErr != nil {
			continue
		}
		row, ticks, ok := parseProcessStat(string(stat), pid)
		if !ok {
			continue
		}
		fillProcessStatus(&row, string(status), names)
		row.Control = processHint(row, string(cgroup))
		if row.Control == "allowed" && m.boot == "" {
			row.Control = "denied"
		}
		point := processSample{start: row.Start, ticks: ticks, at: at}
		if before, ok := previous[pid]; ok {
			row.CPU = processCPU(before, point, m.ticksPerSecond)
		}
		next[pid] = point
		rows = append(rows, row)
	}
	slices.SortFunc(rows, func(a, b processRow) int { return a.PID - b.PID })
	return rows, next, nil
}

var workloadScope = regexp.MustCompile(`^nexora-workload-[a-z][a-z0-9_]{0,39}\.scope$`)

// Hints select the appropriate UI. They never authorize an operation.
// Only the SSH-side helper can verify the configured user and executable.
func processHint(row processRow, cgroup string) string {
	if row.PID <= 1 || row.PID == os.Getpid() || row.OwnerUID == nil {
		return "protected"
	}
	path, ok := strings.CutPrefix(strings.TrimSuffix(cgroup, "\n"), "0::/")
	if !ok || strings.Contains(path, "\n") {
		return "protected"
	}
	leaf := filepath.Base(path)
	switch {
	case strings.HasPrefix(leaf, "libpod-"):
		return "podman"
	case strings.HasPrefix(leaf, "sshd"), strings.HasPrefix(leaf, "netbird"),
		strings.HasPrefix(leaf, "systemd"),
		strings.HasPrefix(leaf, "nexora-") && strings.HasSuffix(leaf, ".service"):
		return "protected"
	case strings.HasSuffix(leaf, ".service"):
		return "services"
	case workloadScope.MatchString(leaf):
		if *row.OwnerUID < 1000 || *row.OwnerUID == 65534 {
			return "protected"
		}
		uid := strconv.FormatUint(*row.OwnerUID, 10)
		if path != "user.slice/user-"+uid+".slice/user@"+uid+".service/app.slice/"+leaf {
			return "protected"
		}
		if row.Start == 0 || row.State == "?" || row.State == "t" || row.State == "Z" {
			return "denied"
		}
		return "allowed"
	}
	return "protected"
}
