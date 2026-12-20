package nexora

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"nexora/server/internal/podman"
)

type podmanClient interface {
	Call(context.Context, podman.Request, func(string)) (json.RawMessage, error)
}

type appsAPI struct {
	client  podmanClient
	mux     *http.ServeMux
	mu      sync.Mutex
	updates map[string]updateSnapshot
	jobs    []updateJob
	jobPath string
	busy    bool
}

type updateSnapshot struct {
	Items       []json.RawMessage `json:"items"`
	Jobs        []updateJob       `json:"jobs"`
	Checking    bool              `json:"checking"`
	CheckedAtMS int64             `json:"checked_at_ms"`
	Failure     string            `json:"failure,omitempty"`
	AllChecked  bool              `json:"all_checked"`
	target      string
}

type updateJob struct {
	ID            string `json:"id"`
	Context       string `json:"context"`
	ContainerID   string `json:"container_id"`
	ContainerName string `json:"container_name,omitempty"`
	State         string `json:"state"`
	Error         string `json:"error,omitempty"`
	StartedAtMS   int64  `json:"started_at_ms"`
	UpdatedAtMS   int64  `json:"updated_at_ms"`
}

func NewAppsAPI(client podmanClient, jobPath string) http.Handler {
	a := &appsAPI{client: client, jobPath: jobPath, mux: http.NewServeMux(), updates: make(map[string]updateSnapshot)}
	a.restoreJobs()
	a.mux.HandleFunc("GET /api/v1/podman/status", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.RawQuery != "" {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		a.call(w, r, podman.Request{Operation: "status"})
	})
	for _, kind := range []string{"containers", "services", "pods", "images", "volumes", "networks"} {
		path := "/api/v1/podman/" + kind
		a.mux.HandleFunc("GET "+path, a.route("inventory", kind, ""))
	}
	for _, kind := range []string{"containers", "pods", "services"} {
		path := "/api/v1/podman/" + kind + "/{id}"
		a.mux.HandleFunc("GET "+path, a.route("detail", kind, ""))
		for _, action := range []string{"start", "stop", "restart"} {
			a.mux.HandleFunc("POST "+path+"/"+action, a.route("action", kind, action))
		}
	}
	a.mux.HandleFunc("GET /api/v1/podman/containers/{id}/stats", a.route("stats", "containers", ""))
	a.mux.HandleFunc("GET /api/v1/podman/containers/{id}/logs", a.route("logs", "containers", ""))
	a.mux.HandleFunc("GET /api/v1/podman/services/{id}/logs", a.route("logs", "services", ""))
	a.mux.HandleFunc("GET /api/v1/podman/updates", a.updateStatus)
	a.mux.HandleFunc("POST /api/v1/podman/updates/check", a.checkUpdates)
	a.mux.HandleFunc("POST /api/v1/podman/updates/apply", a.applyUpdate)
	a.mux.HandleFunc("GET /api/v1/podman/jobs/{id}", a.jobStatus)
	return a.mux
}

func (a *appsAPI) route(operation, kind, action string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		contextID, _, ok := scopedQuery(r, false)
		id := r.PathValue("id")
		if !ok || (operation != "inventory" && !podman.ValidResourceID(kind, id)) || !emptyAction(r) {
			apiError(w, http.StatusBadRequest, "invalid_request")
			return
		}
		if operation == "action" {
			a.mu.Lock()
			busy := a.busy
			if !busy {
				a.busy = true
			}
			a.mu.Unlock()
			if busy {
				apiError(w, http.StatusConflict, "update_in_progress")
				return
			}
			defer a.clearBusy()
		}
		a.call(w, r, podman.Request{Operation: operation, Kind: kind, Context: contextID, ID: id, Action: action})
	}
}

func scopedQuery(r *http.Request, withID bool) (string, string, bool) {
	q, err := url.ParseQuery(r.URL.RawQuery)
	contextID, id := q.Get("context"), q.Get("id")
	if err != nil || len(q["context"]) != 1 || !podman.ValidContextID(contextID) {
		return "", "", false
	}
	if withID {
		return contextID, id, len(q) == 2 && len(q["id"]) == 1 && podman.ValidResourceID("containers", id)
	}
	return contextID, "", len(q) == 1
}

func emptyAction(r *http.Request) bool {
	if r.Method != http.MethodPost {
		return true
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, 129))
	if err != nil || len(data) > 128 {
		return false
	}
	if len(data) == 0 {
		return true
	}
	var body map[string]json.RawMessage
	return json.Unmarshal(data, &body) == nil && body != nil && len(body) == 0
}

func (a *appsAPI) call(w http.ResponseWriter, r *http.Request, request podman.Request) {
	// Podman lifecycle commands may need more time than the common HTTPS write budget.
	_ = http.NewResponseController(w).SetWriteDeadline(time.Now().Add(36 * time.Second))
	raw, err := a.client.Call(r.Context(), request, nil)
	if err != nil {
		status, code := podmanFailure(err)
		apiError(w, status, code)
		return
	}
	reply(w, http.StatusOK, raw)
}

func podmanFailure(err error) (int, string) {
	var declared *podman.Error
	if errors.As(err, &declared) {
		switch declared.Code {
		case "invalid_request":
			return http.StatusBadRequest, declared.Code
		case "forbidden":
			return http.StatusForbidden, declared.Code
		case "not_found":
			return http.StatusNotFound, declared.Code
		case "conflict":
			return http.StatusConflict, declared.Code
		case "podman_not_installed", "context_unavailable", "unavailable":
			return http.StatusServiceUnavailable, declared.Code
		}
	}
	return http.StatusServiceUnavailable, "podman_unavailable"
}

func (a *appsAPI) updateStatus(w http.ResponseWriter, r *http.Request) {
	contextID, _, ok := scopedQuery(r, false)
	if !ok {
		apiError(w, http.StatusBadRequest, "invalid_query")
		return
	}
	a.mu.Lock()
	snapshot := a.updates[contextID]
	snapshot.Jobs = make([]updateJob, 0)
	if snapshot.Items == nil {
		snapshot.Items = make([]json.RawMessage, 0)
	}
	for i := len(a.jobs) - 1; i >= 0; i-- {
		if a.jobs[i].Context == contextID {
			snapshot.Jobs = append(snapshot.Jobs, a.jobs[i])
		}
	}
	a.mu.Unlock()
	reply(w, http.StatusOK, snapshot)
}

func (a *appsAPI) checkUpdates(w http.ResponseWriter, r *http.Request) {
	contextID, id, ok := scopedQuery(r, false)
	if !ok {
		contextID, id, ok = scopedQuery(r, true)
	}
	if !ok || !emptyAction(r) {
		apiError(w, http.StatusBadRequest, "invalid_request")
		return
	}
	a.mu.Lock()
	snapshot := a.updates[contextID]
	if snapshot.Checking || (snapshot.target == id && snapshot.CheckedAtMS != 0 && time.Since(time.UnixMilli(snapshot.CheckedAtMS)) < 30*time.Second) {
		a.mu.Unlock()
		reply(w, http.StatusAccepted, map[string]bool{"accepted": true})
		return
	}
	if a.busy {
		a.mu.Unlock()
		apiError(w, http.StatusConflict, "update_in_progress")
		return
	}
	a.busy = true
	a.mu.Unlock()

	_ = http.NewResponseController(w).SetWriteDeadline(time.Now().Add(16 * time.Second))
	raw, err := a.client.Call(r.Context(), podman.Request{Operation: "inventory", Kind: "containers", Context: contextID}, nil)
	if err != nil {
		a.clearBusy()
		status, code := podmanFailure(err)
		apiError(w, status, code)
		return
	}
	type candidate struct {
		ID    string `json:"id"`
		Name  string `json:"name"`
		Image string `json:"image"`
	}
	var containers []candidate
	if json.Unmarshal(raw, &containers) != nil || len(containers) > 512 {
		a.clearBusy()
		apiError(w, http.StatusServiceUnavailable, "podman_unavailable")
		return
	}
	if id != "" {
		index := slices.IndexFunc(containers, func(container candidate) bool { return container.ID == id })
		if index < 0 {
			a.clearBusy()
			apiError(w, http.StatusNotFound, "not_found")
			return
		}
		containers = containers[index : index+1]
	}
	a.mu.Lock()
	if _, exists := a.updates[contextID]; !exists && len(a.updates) >= 8 {
		for id := range a.updates {
			delete(a.updates, id)
			break
		}
	}
	snapshot.Checking = true
	snapshot.AllChecked = false
	snapshot.Failure = ""
	a.updates[contextID] = snapshot
	a.mu.Unlock()

	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 7*time.Minute)
		defer cancel()
		items := make([]json.RawMessage, 0, len(containers))
		for _, container := range containers {
			var result json.RawMessage
			var err error
			if ctx.Err() == nil && podman.ValidResourceID("containers", container.ID) {
				result, err = a.client.Call(ctx, podman.Request{Operation: "update_check", Kind: "containers", Context: contextID, ID: container.ID}, nil)
			}
			if err != nil || len(result) == 0 {
				result, _ = json.Marshal(map[string]any{"id": container.ID, "context": contextID, "name": container.Name,
					"image": container.Image, "state": "unknown", "reason": "Update check could not be verified."})
			}
			items = append(items, result)
		}
		failure := ""
		if ctx.Err() != nil {
			failure = "check_timed_out"
		}
		a.mu.Lock()
		a.updates[contextID] = updateSnapshot{
			Items: items, CheckedAtMS: time.Now().UnixMilli(), AllChecked: id == "" && failure == "",
			target: id, Failure: failure,
		}
		a.busy = false
		a.mu.Unlock()
	}()
	reply(w, http.StatusAccepted, map[string]bool{"accepted": true})
}

func (a *appsAPI) applyUpdate(w http.ResponseWriter, r *http.Request) {
	contextID, id, ok := scopedQuery(r, true)
	if !ok || !emptyAction(r) {
		apiError(w, http.StatusBadRequest, "invalid_request")
		return
	}
	a.mu.Lock()
	if a.busy {
		a.mu.Unlock()
		apiError(w, http.StatusConflict, "update_in_progress")
		return
	}
	snapshot := a.updates[contextID]
	update, eligible := eligibleUpdate(snapshot.Items, id)
	if snapshot.CheckedAtMS == 0 || time.Since(time.UnixMilli(snapshot.CheckedAtMS)) > 15*time.Minute || !eligible {
		a.mu.Unlock()
		apiError(w, http.StatusConflict, "check_update_first")
		return
	}
	now := time.Now().UnixMilli()
	job := updateJob{ID: newUpdateID(), Context: contextID, ContainerID: id, ContainerName: update.Name, State: "checking", StartedAtMS: now, UpdatedAtMS: now}
	previousJobs := a.jobs
	a.jobs = append(slices.Clone(previousJobs), job)
	if len(a.jobs) > 32 {
		a.jobs = a.jobs[len(a.jobs)-32:]
	}
	if err := a.saveJobs(); err != nil {
		a.jobs = previousJobs
		a.mu.Unlock()
		apiError(w, http.StatusServiceUnavailable, "job_storage_unavailable")
		return
	}
	a.busy = true
	a.mu.Unlock()
	go a.runUpdate(job)
	reply(w, http.StatusAccepted, job)
}

func eligibleUpdate(items []json.RawMessage, id string) (podman.Update, bool) {
	for _, item := range items {
		var update podman.Update
		if json.Unmarshal(item, &update) == nil && update.ID == id && update.State == "available" && update.CanApply {
			return update, true
		}
	}
	return podman.Update{}, false
}

func newUpdateID() string {
	var data [16]byte
	_, _ = rand.Read(data[:])
	return hex.EncodeToString(data[:])
}

func (a *appsAPI) runUpdate(job updateJob) {
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Minute)
	defer cancel()
	raw, err := a.client.Call(ctx, podman.Request{
		Operation: "update_apply", Kind: "containers", Context: job.Context, ID: job.ContainerID,
	}, func(stage string) {
		if stage == "checking" || stage == "downloading_and_restarting" || stage == "checking_health" {
			a.mu.Lock()
			a.setJob(job.ID, stage, "")
			a.mu.Unlock()
		}
	})
	a.mu.Lock()
	defer a.mu.Unlock()
	defer func() { a.busy = false }()
	var outcome struct {
		State string `json:"state"`
	}
	if err != nil || json.Unmarshal(raw, &outcome) != nil || outcome.State != "up_to_date" {
		code := "update_not_verified"
		if err != nil {
			_, code = podmanFailure(err)
		}
		a.setJob(job.ID, "failed", code)
	} else {
		a.setJob(job.ID, "completed", "")
	}
	// The service may recreate the container with a new immutable ID.
	delete(a.updates, job.Context)
}

func (a *appsAPI) jobStatus(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if decoded, err := hex.DecodeString(id); err != nil || len(decoded) != 16 || r.URL.RawQuery != "" {
		apiError(w, http.StatusBadRequest, "invalid_request")
		return
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, job := range a.jobs {
		if job.ID == id {
			reply(w, http.StatusOK, job)
			return
		}
	}
	apiError(w, http.StatusNotFound, "not_found")
}

func (a *appsAPI) setJob(id, state, code string) {
	for i := range a.jobs {
		if a.jobs[i].ID == id {
			a.jobs[i].State, a.jobs[i].Error = state, code
			a.jobs[i].UpdatedAtMS = time.Now().UnixMilli()
			_ = a.saveJobs()
			return
		}
	}
}

func (a *appsAPI) clearBusy() {
	a.mu.Lock()
	a.busy = false
	a.mu.Unlock()
}

func (a *appsAPI) restoreJobs() {
	file, err := os.Open(a.jobPath)
	if err != nil {
		return
	}
	defer file.Close()
	var jobs []updateJob
	if json.NewDecoder(io.LimitReader(file, 65536)).Decode(&jobs) != nil || len(jobs) > 32 {
		return
	}
	for i := range jobs {
		if jobs[i].State != "completed" && jobs[i].State != "failed" {
			jobs[i].State, jobs[i].Error = "failed", "server_restarted_outcome_unverified"
			jobs[i].UpdatedAtMS = time.Now().UnixMilli()
		}
	}
	a.jobs = jobs
}

func (a *appsAPI) saveJobs() error {
	if a.jobPath == "" {
		return nil
	}
	file, err := os.CreateTemp(filepath.Dir(a.jobPath), ".podman-jobs-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	err = json.NewEncoder(file).Encode(a.jobs)
	if err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err != nil || closeErr != nil {
		return errors.Join(err, closeErr)
	}
	return os.Rename(file.Name(), a.jobPath)
}
