package nexora

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestServiceStates(t *testing.T) {
	for _, tc := range []struct{ active, sub, status string }{
		{"active", "running", "running"}, {"active", "exited", "active_exited"}, {"failed", "failed", "failed"},
		{"inactive", "dead", "stopped"}, {"activating", "start", "activating"}, {"deactivating", "stop", "deactivating"},
		{"reloading", "reload", "reloading"}, {"", "", "unknown"},
	} {
		if got := unitStatus(tc.active, tc.sub); got != tc.status {
			t.Errorf("%s/%s = %s", tc.active, tc.sub, got)
		}
	}
}

func TestServiceActionRouteResolvesTheUnitBeforeReadingTheBody(t *testing.T) {
	store, err := OpenStore(filepath.Join(t.TempDir(), "service-test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })
	if _, err := store.Provision(Credentials{"owner", "test-only administrator passphrase"}); err != nil {
		t.Fatal(err)
	}
	handler := Handler(store, nil, "Test", nil)
	login := httptest.NewRequest("POST", "/api/v1/auth/login", strings.NewReader(`{"username":"owner","password":"test-only administrator passphrase"}`))
	login.Header.Set("Content-Type", "application/json")
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, login)
	var session struct{ Token string }
	if err := json.Unmarshal(response.Body.Bytes(), &session); response.Code != 200 || err != nil || session.Token == "" {
		t.Fatalf("test login failed: HTTP %d", response.Code)
	}
	// An incomplete body verifies parameter dispatch without a systemd operation.
	body := strings.NewReader(`{"action":`)
	request := httptest.NewRequest("POST", "/api/v1/services/local-test-worker.service/actions", body)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Authorization", "Bearer "+session.Token)
	response = httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != 400 || body.Len() != 0 {
		t.Fatalf("service action did not resolve a valid unit path before decoding: HTTP %d", response.Code)
	}
}

func TestServiceActionConstraints(t *testing.T) {
	unit := serviceUnit{Load: "loaded", Active: "active", CanStart: true, CanStop: true}
	if !applicable(unit, "restart") || applicable(unit, "reload") || applicable(unit, "start") || applicable(unit, "enable") {
		t.Fatal("runtime action constraints")
	}
	unit.CanReload = true
	if !applicable(unit, "reload") {
		t.Fatal("reload capability lost")
	}
	unit.Masked = true
	if applicable(unit, "stop") {
		t.Fatal("masked service allowed")
	}
	for _, id := range []string{"--host=remote.service", "../../bad.service", "*.service", "example@.service", "example.socket"} {
		if validConcrete(id) {
			t.Errorf("allowed %q", id)
		}
	}
	for _, id := range []string{"nexora.service", "custom.service Enterprise SSH daemon", "nftables.service", "netbird-admin.service", "systemd-networkd.service"} {
		if !criticalUnit(id) {
			t.Errorf("unprotected %q", id)
		}
	}
}

func TestServiceEndpointsRequireAuthentication(t *testing.T) {
	a := &api{}
	handler := a.routes()
	for _, route := range [][2]string{{"GET", "/api/v1/services"}, {"GET", "/api/v1/services/local-test-worker.service/logs"}, {"POST", "/api/v1/services/local-test-worker.service/actions"}} {
		method, path := route[0], route[1]
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest(method, path, nil))
		if w.Code != 401 {
			t.Fatalf("%s %s returned %d", method, path, w.Code)
		}
	}
}

func TestCompletedOneshotRequiresSuccessfulExecution(t *testing.T) {
	for _, tc := range []struct {
		kind, active, sub, result, exit string
		completed                       bool
	}{
		{"oneshot", "inactive", "dead", "success", "512", true},
		{"oneshot", "active", "exited", "success", "512", true},
		{"oneshot", "inactive", "dead", "success", "0", false},
		{"oneshot", "failed", "failed", "exit-code", "512", false},
		{"simple", "inactive", "dead", "success", "512", false},
	} {
		u := unitFields(serviceUnit{}, map[string]string{
			"Type": tc.kind, "ActiveState": tc.active, "SubState": tc.sub,
			"Result": tc.result, "ExecMainExitTimestampMonotonic": tc.exit,
		})
		if u.Completed != tc.completed {
			t.Errorf("%+v: got completed = %v", tc, u.Completed)
		}
	}
}

func TestServiceLogReadIsBounded(t *testing.T) {
	file, err := os.CreateTemp(t.TempDir(), "service-log")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	if _, err = file.WriteString(strings.Repeat("x", maxServiceLog) + "\nlatest\x00 line\n"); err != nil {
		t.Fatal(err)
	}
	got, truncated, err := readServiceLog(file)
	if err != nil || !truncated || got != "latest line\n" {
		t.Fatalf("unexpected log tail: %q, %v, %v", got, truncated, err)
	}
}
