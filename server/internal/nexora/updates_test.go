package nexora

import (
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestArchUpdateChecksSeparateEmptyAndFailure(t *testing.T) {
	for _, tc := range []struct {
		name, output, diagnostic string
		code                     int
		want                     string
	}{
		{"available", "linux 1:6.12.1-2 -> 1:6.12.2-1\n", "", 0, "available"},
		{"empty", "", "", 2, "current"},
		{"repository", "", "==> ERROR: Cannot fetch updates", 1, "repository_unavailable"},
		{"generic error", "", "", 1, "failed"},
		{"missing utility", "", "", -2, "failed"},
		{"invalid records", "not package output", "", 0, "failed"},
		{"unexpected empty success", "", "", 0, "failed"},
		{"unexpected records", "linux 6.12.1 -> 6.12.2", "", 2, "failed"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			m := archUpdateMonitor{stateDir: dir, run: func(_ context.Context, env []string, path string, args ...string) ([]byte, []byte, int) {
				if path == "/usr/bin/pacman-conf" {
					return []byte("[options]\n"), nil, 0
				}
				if path == "/usr/bin/fakeroot" {
					return nil, nil, 0
				}
				validDB := filepath.Join(dir, "checkupdates")
				if path != "/usr/bin/checkupdates" || !slices.Equal(args, []string{"--nosync", "--nocolor"}) ||
					!slices.Equal(env, []string{"CHECKUPDATES_DB=" + validDB}) {
					t.Errorf("unexpected command: %v %s %v", env, path, args)
				}
				if stat, err := os.Stat(validDB); err != nil || stat.Mode().Perm()&0o077 != 0 {
					t.Errorf("isolated database directory: %v", err)
				}
				return []byte(tc.output), []byte(tc.diagnostic), tc.code
			}}
			_, status, reason := m.packages(context.Background())
			if status != tc.want || ((status == "current" || status == "available") != (reason == "")) {
				t.Fatalf("got %s (%s), want %s", status, reason, tc.want)
			}
		})
	}
}

func TestArchUpdateChecksCacheDeduplicationAndStaleFailures(t *testing.T) {
	var calls atomic.Int32
	var clock atomic.Int64
	clock.Store(time.Now().Unix())
	unblock := make(chan struct{})
	m := archUpdateMonitor{
		stateDir: t.TempDir(),
		now:      func() time.Time { return time.Unix(clock.Load(), 0) },
		news:     func(context.Context, time.Time) archUpdateNews { return unavailableArchNews() },
		run: func(ctx context.Context, _ []string, path string, _ ...string) ([]byte, []byte, int) {
			if path == "/usr/bin/pacman-conf" {
				return []byte("[options]\n"), nil, 0
			}
			if path == "/usr/bin/fakeroot" {
				return nil, nil, 0
			}
			if path != "/usr/bin/checkupdates" {
				return nil, nil, -2
			}
			if calls.Add(1) == 1 {
				select {
				case <-unblock:
					return []byte("linux 6.12.1 -> 6.12.2"), nil, 0
				case <-ctx.Done():
					return nil, nil, -1
				}
			}
			return nil, []byte("Cannot fetch updates"), 1
		},
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	for range 5 {
		if got := m.read(ctx, true); got.Status != "checking" || got.Available != nil {
			t.Fatalf("unexpected in-progress result: %+v", got)
		}
	}
	close(unblock)
	old := waitArchUpdateStatus(t, &m, ctx, "available")
	if old.Available == nil || *old.Available != 1 || calls.Load() != 1 || old.Security.FixCount != nil {
		t.Fatalf("wrong check result or duplicate process: %+v, calls=%d", old, calls.Load())
	}
	cached := archUpdateMonitor{stateDir: m.stateDir, now: m.now}
	if got := cached.read(ctx, false); got.CheckedAt == nil || !got.CheckedAt.Equal(*old.CheckedAt) {
		t.Fatalf("cached update snapshot did not survive restart: %+v", got)
	}
	clock.Add(int64(updateCheckCooldown.Seconds()) + 1)
	m.read(ctx, true)
	stale := waitArchUpdateStatus(t, &m, ctx, "repository_unavailable")
	if stale.CheckedAt == nil || !stale.CheckedAt.Equal(*old.CheckedAt) ||
		len(stale.Packages) != 1 || stale.Available == nil || *stale.Available != 1 {
		t.Fatalf("failed check erased or retimestamped last success: %+v", stale)
	}
}

func waitArchUpdateStatus(t *testing.T, m *archUpdateMonitor, ctx context.Context, status string) archUpdateSnapshot {
	t.Helper()
	for range 300 {
		if state := m.read(ctx, false); state.Status == status {
			return state
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("timed out waiting for update status %s", status)
	return archUpdateSnapshot{}
}

func TestArchUpdateAdvisoriesCompareOfferedVersionsAndCountUniquePackages(t *testing.T) {
	m := archUpdateMonitor{tracker: func(context.Context) ([]byte, error) { return []byte(`[{}]`), nil },
		run: func(_ context.Context, _ []string, path string, args ...string) ([]byte, []byte, int) {
			switch path {
			case "/usr/bin/arch-audit":
				return []byte(`[
				{"packages":["linux"],"fixed":"6.12.2","severity":"Medium","issues":["CVE-2026-1010"]},
				{"packages":["linux"],"fixed":"6.11.1","severity":"High","issues":["CVE-2026-1020","CVE-2026-1020"]},
				{"packages":["linux"],"fixed":"7.0.0","severity":"Critical","issues":["CVE-2026-1040"]},
				{"packages":["openssl"],"fixed":null,"severity":"Low","issues":["CVE-2026-1030"]}
			]`), nil, 0
			case "/usr/bin/vercmp":
				if args[0] == "6.11.0" {
					return []byte("-1"), nil, 0
				}
				if !slices.Contains([]string{"6.12.2", "6.11.1", "7.0.0"}, args[1]) || args[0] != "6.12.2" {
					t.Fatalf("unexpected candidate or fix version: %v", args)
				}
				if args[1] == "7.0.0" {
					return []byte("-1"), nil, 0
				}
				return []byte("1"), nil, 0
			case "/usr/bin/pacman":
				return []byte("linux 6.11.0\nopenssl 1\n"), nil, 0
			default:
				return nil, nil, -2
			}
		}}
	packages := []archPackageUpdate{
		{Name: "linux", InstalledVersion: "6.11.0", AvailableVersion: "6.12.2"},
		{Name: "nano", InstalledVersion: "1", AvailableVersion: "2"},
	}
	got := m.security(t.Context(), packages)
	if got.FixCount == nil || *got.FixCount != 1 || len(got.Unfixed) != 2 ||
		got.Unfixed[0].Name != "linux" || got.Unfixed[1].Name != "openssl" ||
		!packages[0].SecurityFix || packages[0].Severity != "High" || len(packages[0].CVEs) != 2 ||
		packages[1].SecurityFix {
		t.Fatalf("incorrect advisory grouping: %+v, %+v", got, packages)
	}
	stale := retainArchSecurity(unavailableArchSecurity(),
		retainArchSecurity(got, unavailableArchSecurity(), time.Now()), time.Now().Add(time.Hour))
	if stale.Status != "stale" || stale.CheckedAt == nil || stale.FixCount == nil || *stale.FixCount != 1 {
		t.Fatalf("security source failure lost the earlier result: %+v", stale)
	}
	unverified := m.security(t.Context(), nil)
	if unverified.FixCount != nil || len(unverified.Unknown) != 1 || unverified.Unknown[0].Name != "linux" {
		t.Fatalf("unavailable package candidates were counted as confirmed fixes: %+v", unverified)
	}
}

func TestArchUpdateNewsIncludesOnlyRecentOfficialManualNotices(t *testing.T) {
	now := time.Date(2026, 1, 15, 0, 0, 0, 0, time.UTC)
	news, err := parseArchUpdateNews([]byte(`<rss><channel>
		<item><title>linux upgrade requires manual intervention</title><link>https://archlinux.org/news/linux/</link><pubDate>Wed, 14 Jan 2026 04:10:00 +0000</pubDate></item>
		<item><title>Old manual intervention</title><link>https://archlinux.org/news/old/</link><pubDate>Tue, 14 Jan 2025 04:10:00 +0000</pubDate></item>
		<item><title>Manual intervention required</title><link>https://elsewhere.example/news/fake/</link><pubDate>Wed, 14 Jan 2026 04:10:00 +0000</pubDate></item>
		<item><title>Community event</title><link>https://archlinux.org/news/event/</link><pubDate>Wed, 14 Jan 2026 04:10:00 +0000</pubDate></item>
	</channel></rss>`), now)
	if err != nil || news.Status != "available" || len(news.Items) != 1 || !news.Items[0].RequiresReview ||
		news.Items[0].URL != "https://archlinux.org/news/linux/" {
		t.Fatalf("invalid announcement result: %+v %v", news, err)
	}
}

func TestArchUpdateRoutesRequireAuthenticationAndOnlyAllowChecks(t *testing.T) {
	handler := Handler(nil, nil, "fixture", nil)
	for _, request := range []struct {
		method, path string
		code         int
	}{
		{"GET", "/api/v1/updates", http.StatusUnauthorized},
		{"POST", "/api/v1/updates/check", http.StatusUnauthorized},
		{"POST", "/api/v1/updates", http.StatusMethodNotAllowed},
		{"POST", "/api/v1/updates/upgrade", http.StatusNotFound},
	} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest(request.method, request.path, nil))
		if w.Code != request.code {
			t.Errorf("%s %s returned %d, want %d", request.method, request.path, w.Code, request.code)
		}
	}
	for _, body := range []string{"", " {}", `{"args":["--noconfirm"]}`, strings.Repeat(" ", 33)} {
		r := httptest.NewRequest(http.MethodPost, "/api/v1/updates/check", strings.NewReader(body))
		want := body == "" || body == " {}"
		if validArchUpdateRequest(r) != want {
			t.Errorf("invalid payload authorization for %q", body)
		}
	}
}
