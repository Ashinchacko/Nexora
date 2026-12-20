package nexora

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type fakePower struct {
	allowed bool
	block   string
	err     error
	called  chan powerAction
}

func (f fakePower) permit(context.Context, powerAction) bool   { return f.allowed }
func (f fakePower) blocked(context.Context) string             { return f.block }
func (f fakePower) run(_ context.Context, a powerAction) error { f.called <- a; return f.err }

func TestPowerDetectsPackageDatabaseLock(t *testing.T) {
	path := filepath.Join(t.TempDir(), "db.lck")
	if packageUpdateActive(path) {
		t.Fatal("missing lock treated as active")
	}
	if err := os.WriteFile(path, nil, 0600); err != nil {
		t.Fatal(err)
	}
	if !packageUpdateActive(path) {
		t.Fatal("present package lock missed")
	}
}

func TestPowerRejectsMaintenanceAndMissingPermission(t *testing.T) {
	key := [32]byte{1}
	for _, tc := range []struct {
		allowed bool
		block   string
		code    int
		reason  string
	}{
		{false, "", 403, "power_not_authorized"},
		{true, "package_update_active", 409, "package_update_active"},
		{true, "shutdown_inhibited", 409, "shutdown_inhibited"},
	} {
		p := powerController{executor: fakePower{allowed: tc.allowed, block: tc.block}, bootID: "boot",
			tickets: map[[32]byte]powerTicket{key: {"secret", time.Now().Add(time.Minute)}}}
		if _, code, why := p.accept(context.Background(), key, reboot, "secret"); code != tc.code || why != tc.reason {
			t.Fatalf("%d %s", code, why)
		}
		if _, code, _ := p.accept(context.Background(), key, reboot, "secret"); code != 409 {
			t.Fatal("ticket reused")
		}
	}
}

func TestPowerAPIAndFailure(t *testing.T) {
	store, err := OpenStore(filepath.Join(t.TempDir(), "db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	if _, err := store.Provision(Credentials{"owner", "a long fixture password"}); err != nil {
		t.Fatal(err)
	}
	a := &api{store: store, now: time.Now, hashing: make(chan struct{}, 2)}
	f := fakePower{allowed: true, err: errors.New("auth refused"), called: make(chan powerAction, 2)}
	p := powerController{executor: f, bootID: "old-boot", tickets: make(map[[32]byte]powerTicket)}
	handler := http.NewServeMux()
	a.registerPower(handler, &p)
	handler.HandleFunc("POST /api/v1/auth/login", a.login)
	request := func(method, path, token, body string, want int) map[string]any {
		t.Helper()
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s %s returned %d: %s", method, path, w.Code, w.Body.String())
		}
		var response map[string]any
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		return response
	}
	const status = "/api/v1/power/status"
	const restart = "/api/v1/power/reboot"
	request("GET", status, "", "", 401)
	request("POST", restart, "", `{"request_id":"x"}`, 401)
	token := request("POST", "/api/v1/auth/login", "", `{"username":"owner","password":"a long fixture password"}`, 200)["token"].(string)
	st := request("GET", status, token, "", 200)
	if st["boot_id"] != "old-boot" {
		t.Fatal(st)
	}
	id := st["request_id"].(string)
	payload := `{"request_id":"` + id + `"}`
	ack := request("POST", restart, token, payload, 202)
	if ack["state"] != "accepted" || ack["id"] != id {
		t.Fatal(ack)
	}
	request("POST", "/api/v1/power/shutdown", token, payload, 409)
	select {
	case command := <-f.called:
		if command != reboot {
			t.Fatal(command)
		}
	case <-time.After(time.Second):
		t.Fatal("mock executor was not called")
	}
	deadline := time.Now().Add(time.Second)
	for {
		op := request("GET", status, token, "", 200)["operation"].(map[string]any)
		if op["state"] == "failed" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal(op)
		}
		time.Sleep(time.Millisecond)
	}
	request("POST", restart, token, payload, 409)
	select {
	case command := <-f.called:
		t.Fatal("replayed power operation", command)
	default:
	}
}
