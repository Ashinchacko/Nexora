package nexora

import (
	"context"
	"encoding/json"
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
	write := func(pid int, start, ticks int, state string) {
		t.Helper()
		dir := filepath.Join(root, fmt.Sprint(pid))
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
		stat := fmt.Sprintf("%d (sleep ) tricky) %s 0 0 0 0 0 0 0 0 0 0 %d 0 0 0 0 0 0 0 %d", pid, state, ticks, start)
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
	m := processMonitor{proc: root, passwd: passwd}
	write(31, 4, 10, "S")
	s, err := m.read(context.Background())
	if err != nil || s.Total != 1 {
		t.Fatalf("%+v %v", s, err)
	}
	p := s.Processes[0]
	if p.Name != "sleep ) tricky" || p.Owner != "tester" || p.State != "S" || p.Start != 4 || p.CPU != nil || p.RSS == nil || *p.RSS != 512000 {
		t.Fatalf("%+v", p)
	}
	m.ticksPerSecond = 100
	m.previous[31] = processSample{start: 4, ticks: 10, at: time.Now().Add(-3 * time.Second)}
	write(31, 4, 610, "R")
	cached, err := m.read(context.Background())
	if err != nil || cached.Processes[0].State != "S" {
		t.Fatalf("changed state before cache expiry: %+v %v", cached, err)
	}
	m.at = time.Now().Add(-3 * time.Second)
	present, _ := m.read(context.Background())
	if cpu := present.Processes[0].CPU; cpu == nil || *cpu < 195 || *cpu > 205 || present.Processes[0].State != "R" {
		t.Fatal(present)
	}
	m.at = time.Now().Add(-3 * time.Second)
	write(31, 9, 1, "D")
	write(32, 10, 0, "I")
	replaced, _ := m.read(context.Background())
	if replaced.Total != 2 || replaced.Processes[0].CPU != nil || replaced.Processes[1].CPU != nil {
		t.Fatal(replaced)
	}
	m.at = time.Now().Add(-3 * time.Second)
	if err := os.Remove(filepath.Join(root, "31", "stat")); err != nil {
		t.Fatal(err)
	}
	gone, _ := m.read(context.Background())
	if gone.Total != 1 || gone.Processes[0].PID != 32 || gone.Processes[0].CPU == nil || *gone.Processes[0].CPU != 0 {
		t.Fatal(gone)
	}
}

func TestProcessStatStates(t *testing.T) {
	for _, code := range []string{"R", "S", "I", "T", "t", "D", "Z", "X", "P", "malformed", "!"} {
		t.Run(code, func(t *testing.T) {
			stat := fmt.Sprintf("31 (worker (trace) done) %s 0 0 0 0 0 0 0 0 0 0 1 2 0 0 0 0 0 0 4 0 0", code)
			row, _, ok := parseProcessStat(stat, 31)
			want := code
			if code == "malformed" || code == "!" {
				want = "?"
			}
			if !ok || row.State != want {
				t.Fatalf("parsed %+v, want state %q", row, want)
			}
		})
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
	response = httptest.NewRecorder()
	mux.ServeHTTP(response, httptest.NewRequest(http.MethodPost, "/api/v1/processes", nil))
	if response.Code != http.StatusMethodNotAllowed {
		t.Fatal(response.Code)
	}
}

func TestAuthenticatedProcessInventoryReportsLinuxState(t *testing.T) {
	store, err := OpenStore(filepath.Join(t.TempDir(), "process-fixture.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })
	credentials := Credentials{Username: "fixture", Password: "process inventory fixture passphrase"}
	if _, err := store.Provision(credentials); err != nil {
		t.Fatal(err)
	}
	_, token, err := store.login(context.Background(), credentials, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(http.MethodGet, "/api/v1/processes", nil)
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	Handler(store, nil, "Process fixture", nil).ServeHTTP(response, request)
	if response.Code != http.StatusOK {
		t.Fatalf("inventory status = %d", response.Code)
	}
	var snapshot processSnapshot
	if err := json.Unmarshal(response.Body.Bytes(), &snapshot); err != nil {
		t.Fatal(err)
	}
	for _, row := range snapshot.Processes {
		if row.PID != os.Getpid() {
			continue
		}
		if row.State == "" || row.State == "?" || row.Name == "" || row.Owner == "" || row.RSS == nil {
			t.Fatalf("current test process has incomplete readings: %+v", row)
		}
		return
	}
	t.Fatal("authenticated inventory did not include the test process")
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

func TestProcessResidentPagesFallback(t *testing.T) {
	for _, pages := range []string{"0", "17", "-1", "invalid", "18446744073709551615"} {
		stat := "31 (worker) S 0 0 0 0 0 0 0 0 0 0 1 2 0 0 0 0 0 0 4 999999 " + pages
		row, _, ok := parseProcessStat(stat, 31)
		if !ok {
			t.Fatal("invalid fixture")
		}
		switch pages {
		case "0", "17":
			want := uint64(0)
			if pages == "17" {
				want = 17 * uint64(os.Getpagesize())
			}
			if row.RSS == nil || *row.RSS != want {
				t.Fatalf("RSS for %s pages = %v, want %d", pages, row.RSS, want)
			}
		default:
			if row.RSS != nil {
				t.Fatalf("invalid RSS %s was treated as measured", pages)
			}
		}
		fillProcessStatus(&row, "VmRSS: 9 kB\n", nil)
		if row.RSS == nil || *row.RSS != 9*1024 {
			t.Fatal("status RSS did not take precedence")
		}
	}
}

func TestProcessColdRequestWarmsCPU(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "31")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "stat"), []byte("31 (worker) I 0 0 0 0 0 0 0 0 0 0 1 2 0 0 0 0 0 0 4 0 0"), 0600); err != nil {
		t.Fatal(err)
	}
	m := processMonitor{proc: root, ticksPerSecond: 100}
	s, err := m.read(context.Background())
	if err != nil || s.Total != 1 {
		t.Fatalf("%+v %v", s, err)
	}
	p := s.Processes[0]
	if p.CPU == nil || *p.CPU != 0 || p.RSS == nil || *p.RSS != 0 {
		t.Fatalf("idle task did not have measured zeros: %+v", p)
	}
}
