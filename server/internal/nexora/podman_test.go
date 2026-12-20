package nexora

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"nexora/server/internal/cpu"
	"nexora/server/internal/podman"
)

type podmanCallFunc func(context.Context, podman.Request, func(string)) (json.RawMessage, error)

func (call podmanCallFunc) Call(ctx context.Context, request podman.Request, progress func(string)) (json.RawMessage, error) {
	return call(ctx, request, progress)
}

func TestPodmanRoutesAuthenticateAndValidate(t *testing.T) {
	store, err := OpenStore(filepath.Join(t.TempDir(), "nexora.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	if _, err := store.Provision(Credentials{"Owner", "a long administrator passphrase"}); err != nil {
		t.Fatal(err)
	}
	calls := 0
	apps := NewAppsAPI(podmanCallFunc(func(_ context.Context, request podman.Request, _ func(string)) (json.RawMessage, error) {
		calls++
		if request.Operation == "status" {
			return json.RawMessage(`{"installed":false,"contexts":[]}`), nil
		}
		if request.Operation != "inventory" || request.Kind != "containers" || request.Context != "personal" {
			t.Fatalf("unexpected runtime request %+v", request)
		}
		return json.RawMessage(`[]`), nil
	}), "")
	handler := HandlerWithApps(store, nil, "Test server", cpu.NewSampler(cpu.NewReader(t.TempDir())), apps)
	request := func(method, path, body, token string, want int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s %s returned %d, want %d (%s)", method, path, w.Code, want, w.Body)
		}
		return w
	}
	const prefix = "/api/v1/podman"
	request("GET", prefix+"/status", "", "", 401)
	request("POST", prefix+"/updates/apply?context=personal&id="+strings.Repeat("a", 64), "{}", "", 401)
	login := request("POST", "/api/v1/auth/login", `{"username":"Owner","password":"a long administrator passphrase"}`, "", 200)
	var session struct{ Token string }
	if err := json.Unmarshal(login.Body.Bytes(), &session); err != nil || session.Token == "" {
		t.Fatal("login did not return a session")
	}
	token := session.Token
	request("GET", prefix+"/status", "", token, 200)
	request("GET", prefix+"/containers?context=personal", "", token, 200)
	request("GET", prefix+"/containers?context=personal&context=root", "", token, 400)
	request("GET", prefix+"/containers?context=personal&args=inspect", "", token, 400)
	request("POST", prefix+"/containers/-a/start?context=personal", "{}", token, 400)
	request("POST", prefix+"/services/netbird.service/stop?context=personal", `{"action":"stop"}`, token, 400)
	request("POST", prefix+"/containers/"+strings.Repeat("a", 64)+"/remove?context=personal", "{}", token, 404)
	if calls != 2 {
		t.Fatalf("invalid requests reached broker, call count %d", calls)
	}
}

func TestPodmanUpdateJobIsScopedAndReconnects(t *testing.T) {
	id := strings.Repeat("c", 64)
	run := make(chan struct{})
	release := make(chan struct{})
	jobPath := filepath.Join(t.TempDir(), "jobs.json")
	apps := NewAppsAPI(podmanCallFunc(func(_ context.Context, request podman.Request, progress func(string)) (json.RawMessage, error) {
		switch request.Operation {
		case "inventory":
			return json.Marshal([]map[string]string{{"id": id, "name": "photos", "image": "example.org/photos:v1"}})
		case "update_check", "update_apply":
			if request.ID != id || request.Context != "personal" || request.Kind != "containers" {
				t.Errorf("unscoped update request %+v", request)
			}
			if request.Operation == "update_check" {
				return json.Marshal(map[string]any{"id": id, "name": "photos", "state": "available", "can_apply": true})
			}
			progress("downloading_and_restarting")
			close(run)
			<-release
			progress("checking_health")
			return json.RawMessage(`{"state":"up_to_date"}`), nil
		default:
			t.Errorf("unexpected operation %q", request.Operation)
			return nil, &podman.Error{Code: "invalid_request"}
		}
	}), jobPath)
	const prefix = "/api/v1/podman"
	request := func(handler http.Handler, method, path string, want int) *httptest.ResponseRecorder {
		t.Helper()
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest(method, path, strings.NewReader("")))
		if w.Code != want {
			t.Fatalf("%s %s returned %d, want %d (%s)", method, path, w.Code, want, w.Body)
		}
		return w
	}
	waitFor := func(handler http.Handler, path, expected string) {
		t.Helper()
		for deadline := time.Now().Add(2 * time.Second); time.Now().Before(deadline); {
			if strings.Contains(request(handler, "GET", path, 200).Body.String(), expected) {
				return
			}
			time.Sleep(time.Millisecond)
		}
		t.Fatalf("never observed %q", expected)
	}
	apply := prefix + "/updates/apply?context=personal&id=" + id
	request(apps, "POST", apply, 409)
	request(apps, "POST", prefix+"/updates/check?context=personal&id="+strings.Repeat("e", 64), 404)
	request(apps, "POST", prefix+"/updates/check?context=personal&id="+id, 202)
	waitFor(apps, prefix+"/updates?context=personal", `"state":"available"`)
	waitFor(apps, prefix+"/updates?context=personal", `"all_checked":false`)
	request(apps, "POST", prefix+"/updates/check?context=personal", 202)
	waitFor(apps, prefix+"/updates?context=personal", `"all_checked":true`)
	request(apps, "POST", prefix+"/updates/apply?context=root&id="+id, 409)
	accepted := request(apps, "POST", apply, 202)
	var job updateJob
	if err := json.Unmarshal(accepted.Body.Bytes(), &job); err != nil || job.ID == "" || job.ContainerName != "photos" {
		t.Fatalf("invalid accepted job %s", accepted.Body)
	}
	select {
	case <-run:
	case <-time.After(2 * time.Second):
		t.Fatal("job did not start")
	}
	jobRoute := prefix + "/jobs/" + job.ID
	waitFor(apps, jobRoute, `"state":"downloading_and_restarting"`)
	request(apps, "POST", apply, 409)
	close(release)
	waitFor(apps, jobRoute, `"state":"completed"`)
	recreated := NewAppsAPI(nil, jobPath)
	waitFor(recreated, jobRoute, `"state":"completed"`)
	waitFor(recreated, jobRoute, `"container_name":"photos"`)
}
