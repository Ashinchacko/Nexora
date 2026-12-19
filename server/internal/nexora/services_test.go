package nexora

import (
	"net/http/httptest"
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
	for method, path := range map[string]string{"GET": "/api/v1/services", "POST": "/api/v1/services/local-test-worker.service/actions"} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest(method, path, nil))
		if w.Code != 401 {
			t.Fatalf("%s %s returned %d", method, path, w.Code)
		}
	}
}
