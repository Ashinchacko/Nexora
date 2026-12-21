package nexora

import (
	"context"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestIsolatedUpdateChecker(t *testing.T) {
	dir := t.TempDir()
	socket := filepath.Join(dir, "checker.sock")
	listener, err := net.Listen("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	var clock, calls atomic.Int64
	clock.Store(time.Now().Unix())
	m := archUpdateMonitor{
		stateDir: dir,
		now:      func() time.Time { return time.Unix(clock.Load(), 0) },
		news:     func(context.Context, time.Time) archUpdateNews { return unavailableArchNews() },
		run: func(_ context.Context, _ []string, path string, _ ...string) ([]byte, []byte, int) {
			if path == "/usr/bin/pacman-conf" {
				return []byte("[options]\n"), nil, 0
			}
			if path == "/usr/bin/fakeroot" {
				return nil, nil, 0
			}
			if path == "/usr/bin/checkupdates" {
				if calls.Add(1) == 1 {
					return nil, nil, 2
				}
				return []byte("demo 1 -> 2"), nil, 0
			}
			return nil, nil, -2
		},
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- serveUpdateCache(ctx, listener, &m) }()
	read := func(refresh bool) archUpdateSnapshot {
		t.Helper()
		s, err := checkerSnapshot(ctx, socket, refresh)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	if read(false).Status != "checking" {
		t.Fatal("did not launch initial check")
	}
	waitArchUpdateStatus(t, &m, ctx, "current")
	if got := read(true); got.Available == nil || *got.Available != 0 || calls.Load() != 1 {
		t.Fatal("incorrect empty result or cooldown")
	}
	clock.Add(20)
	c, err := net.Dial("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	_ = c.SetDeadline(time.Now().Add(time.Second))
	_, _ = c.Write([]byte("X"))
	if b, err := io.ReadAll(c); err != nil || len(b) != 0 {
		t.Fatal("unexpected operation accepted")
	}
	c.Close()
	if read(false).Status != "current" || calls.Load() != 1 {
		t.Fatal("unauthorized refresh")
	}
	if read(true).Status != "checking" {
		t.Fatal("refresh did not start")
	}
	waitArchUpdateStatus(t, &m, ctx, "available")
	if got := read(false); len(got.Packages) != 1 || got.Packages[0].Name != "demo" {
		t.Fatal(got)
	}
	info, err := os.Stat(filepath.Join(dir, "system-updates.json"))
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatal("missing or insecure private cache")
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if _, err := checkerSnapshot(t.Context(), socket, false); err == nil {
		t.Fatal("missing checker treated as success")
	}
}

func TestCheckerRejectsInvalidSnapshot(t *testing.T) {
	for _, body := range []string{"{}", "broken", `{"status":"current","checked_at":"2026-01-01T00:00:00Z","available_count":1,"packages":[]}`} {
		path := filepath.Join(t.TempDir(), "socket")
		l, err := net.Listen("unix", path)
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			c, err := l.Accept()
			if err != nil {
				return
			}
			defer c.Close()
			_, _ = io.ReadFull(c, make([]byte, 1))
			_, _ = io.WriteString(c, body)
		}()
		_, err = checkerSnapshot(t.Context(), path, false)
		l.Close()
		if err == nil {
			t.Fatal("accepted invalid cache")
		}
	}
}

func TestCheckerPrivatePacmanConfig(t *testing.T) {
	dir := t.TempDir()
	var config string
	const original = "[options]\nDBPath = /var/lib/pacman/\nDownloadUser = alpm\nSigLevel = Required\n[core]\nServer = https://mirror.invalid/core\n"
	run := func(_ context.Context, _ []string, path string, args ...string) ([]byte, []byte, int) {
		if path == "/usr/bin/pacman-conf" {
			return []byte(original), nil, 0
		}
		if path != "/usr/bin/fakeroot" || len(args) != 10 || args[1] != "/usr/bin/pacman" || args[2] != "-Sy" || args[3] != "--config" || args[6] != "--dbpath" || args[7] != dir {
			t.Fatalf("unsafe sync command %s %v", path, args)
		}
		config = args[4]
		data, err := os.ReadFile(config)
		if err != nil || string(data) != strings.Replace(original, "DownloadUser = alpm\n", "", 1) {
			t.Fatal("configuration mismatch")
		}
		return nil, nil, 0
	}
	if err := syncArchDatabases(t.Context(), dir, run); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(config); !os.IsNotExist(err) {
		t.Fatal("temporary config not removed")
	}
	if target, err := os.Readlink(filepath.Join(dir, "local")); err != nil || target != "/var/lib/pacman/local" {
		t.Fatal(target, err)
	}
	if err := syncArchDatabases(t.Context(), dir, run); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		link  string
		valid bool
	}{
		{"/var/lib/pacman//local", true},
		{"/var/lib/pacman-other/local", false},
		{"/var/lib/link/../pacman/local", false},
	} {
		link := filepath.Join(dir, "local")
		if err := os.Remove(link); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(tc.link, link); err != nil {
			t.Fatal(err)
		}
		if err := syncArchDatabases(t.Context(), dir, run); (err == nil) != tc.valid {
			t.Fatal(tc.link, err)
		}
	}
	if err := syncArchDatabases(t.Context(), "/var/lib/pacman", run); err == nil {
		t.Fatal("accepted host database")
	}
}

func TestCheckerSyncFailureNeverReportsCurrent(t *testing.T) {
	m := archUpdateMonitor{stateDir: t.TempDir(), run: func(_ context.Context, _ []string, path string, _ ...string) ([]byte, []byte, int) {
		switch path {
		case "/usr/bin/pacman-conf":
			return []byte("[options]\nDownloadUser = alpm\n"), nil, 0
		case "/usr/bin/fakeroot":
			return nil, []byte("failed to chown temporary download directory"), 1
		default:
			t.Fatalf("unexpected command after failed sync: %s", path)
			return nil, nil, 1
		}
	}}
	_, status, reason := m.packages(t.Context())
	if status != "repository_unavailable" || reason != "repository_check_failed" {
		t.Fatal(status, reason)
	}
}
