package nexora

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestProcessSnapshotLifecycle(t *testing.T) {
	root := t.TempDir()
	write := func(pid int, start, ticks int) {
		t.Helper()
		dir := filepath.Join(root, fmt.Sprint(pid))
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
		stat := fmt.Sprintf("%d (sleep ) tricky) S 0 0 0 0 0 0 0 0 0 0 %d 0 0 0 0 0 0 0 %d", pid, ticks, start)
		if err := os.WriteFile(filepath.Join(dir, "stat"), []byte(stat), 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "status"), []byte("Uid:\t1000\t1000\t1000\t1000\nVmRSS:\t500 kB\n"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	passwd := filepath.Join(root, "passwd")
	if err := os.WriteFile(passwd, []byte("tester:x:1000:1000::/:/bin/sh\n"), 0600); err != nil {
		t.Fatal(err)
	}
	m := processMonitor{proc: root, passwd: passwd, ticksPerSecond: 100}
	write(31, 4, 10)
	s, err := m.read(context.Background())
	if err != nil || s.Total != 1 {
		t.Fatalf("%+v %v", s, err)
	}
	p := s.Processes[0]
	if p.Name != "sleep ) tricky" || p.Owner != "tester" || p.Start != 4 || p.CPU != nil || p.RSS == nil || *p.RSS != 512000 {
		t.Fatalf("%+v", p)
	}
	m.at = time.Time{}
	m.previous[31] = processSample{start: 4, ticks: 10, at: time.Now().Add(-3 * time.Second)}
	write(31, 4, 610)
	present, _ := m.read(context.Background())
	if cpu := present.Processes[0].CPU; cpu == nil || *cpu < 195 || *cpu > 205 {
		t.Fatal(present)
	}
	m.at = time.Time{}
	write(31, 9, 1)
	write(32, 10, 0)
	replaced, _ := m.read(context.Background())
	if replaced.Total != 2 || replaced.Processes[0].CPU != nil || replaced.Processes[1].CPU != nil {
		t.Fatal(replaced)
	}
	m.at = time.Time{}
	if err := os.Remove(filepath.Join(root, "31", "stat")); err != nil {
		t.Fatal(err)
	}
	gone, _ := m.read(context.Background())
	if gone.Total != 1 || gone.Processes[0].PID != 32 || gone.Processes[0].CPU == nil || *gone.Processes[0].CPU != 0 {
		t.Fatal(gone)
	}
}

func TestProcessRouteRejectsAnonymous(t *testing.T) {
	mux := http.NewServeMux()
	(&api{}).processRoutes(mux)
	response := httptest.NewRecorder()
	mux.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/api/v1/processes", nil))
	if response.Code != http.StatusUnauthorized {
		t.Fatal(response.Code)
	}
}

func TestProcessRestrictedReadings(t *testing.T) {
	row := processRow{}
	fillProcessStatus(&row, "Uid:\t2000\t2001\t2002\t2003\nVmRSS: invalid kB\n", nil)
	if row.Owner != "2001" || row.RSS != nil {
		t.Fatal(row)
	}
	before := processSample{start: 9, ticks: 10, at: time.Now()}
	after := processSample{start: 9, ticks: 9, at: before.at.Add(3 * time.Second)}
	if processCPU(before, after, 100) != nil {
		t.Fatal("counter reset was accepted")
	}
}
