package nexora

import (
	"bytes"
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
	"regexp"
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
	ctx     context.Context
	mux     *http.ServeMux
	mu      sync.Mutex
	updates map[string]updateSnapshot
	jobs    []updateJob
	jobPath string
	busy    bool
}

type updateSnapshot struct {
	Items          []json.RawMessage `json:"items"`
	Jobs           []updateJob       `json:"jobs"`
	Checking       bool              `json:"checking"`
	CheckedAtMS    int64             `json:"checked_at_ms"`
	Failure        string            `json:"failure,omitempty"`
	AllChecked     bool              `json:"all_checked"`
	AttemptedAtMS  int64             `json:"attempted_at_ms,omitempty"`
	Stale          bool              `json:"stale,omitempty"`
	AvailableCount int               `json:"available_count"`
	target         string
}

type updateJob struct {
	ID            string   `json:"id"`
	Context       string   `json:"context"`
	ContainerID   string   `json:"container_id"`
	ContainerName string   `json:"container_name,omitempty"`
	State         string   `json:"state"`
	Error         string   `json:"error,omitempty"`
	StartedAtMS   int64    `json:"started_at_ms"`
	UpdatedAtMS   int64    `json:"updated_at_ms"`
	Logs          []string `json:"logs,omitempty"`
}

func NewAppsAPI(client podmanClient, jobPath string) http.Handler {
	return NewAppsAPIWithContext(nil, client, jobPath)
}

func NewAppsAPIWithContext(ctx context.Context, client podmanClient, jobPath string) http.Handler {
	a := &appsAPI{client: client, ctx: ctx, jobPath: jobPath, mux: http.NewServeMux(), updates: make(map[string]updateSnapshot)}
	a.restoreJobs()
	a.restoreUpdates()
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
	for _, kind := range []string{"containers", "pods", "services", "images", "volumes", "networks"} {
		path := "/api/v1/podman/" + kind + "/{id}"
		a.mux.HandleFunc("GET "+path, a.route("detail", kind, ""))
		actions := map[string][]string{
			"containers": {"start", "stop", "restart", "pause", "resume", "remove"},
			"pods":       {"start", "stop", "restart", "remove"},
			"services":   {"start", "stop", "restart"},
			"images":     {"remove"},
			"volumes":    {"size", "remove"},
			"networks":   {"remove"},
		}
		for _, action := range actions[kind] {
			a.mux.HandleFunc("POST "+path+"/"+action, a.route("action", kind, action))
		}
	}
	a.mux.HandleFunc("POST /api/v1/podman/images/pull", a.createResource("images", "pull"))
	a.mux.HandleFunc("POST /api/v1/podman/volumes/create", a.createResource("volumes", "create"))
	a.mux.HandleFunc("POST /api/v1/podman/networks/create", a.createResource("networks", "create"))
	a.mux.HandleFunc("GET /api/v1/podman/containers/{id}/stats", a.route("stats", "containers", ""))
	a.mux.HandleFunc("GET /api/v1/podman/containers/{id}/logs", a.route("logs", "containers", ""))
	a.mux.HandleFunc("GET /api/v1/podman/services/{id}/logs", a.route("logs", "services", ""))
	a.mux.HandleFunc("GET /api/v1/podman/updates", a.updateStatus)
	a.mux.HandleFunc("POST /api/v1/podman/updates/check", a.checkUpdates)
	a.mux.HandleFunc("POST /api/v1/podman/updates/apply", a.applyUpdate)
	a.mux.HandleFunc("GET /api/v1/podman/jobs/{id}", a.jobStatus)
	if ctx != nil && client != nil {
		for _, job := range slices.Clone(a.jobs) {
			if activeUpdate(job.State) {
				go a.trackUpdate(job)
			}
		}
		go a.scheduleChecks(ctx)
	}
	return a.mux
}

var newPodmanResourceName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)

func (a *appsAPI) createResource(kind, action string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		contextID, _, ok := scopedQuery(r, false)
		body, err := io.ReadAll(io.LimitReader(r.Body, 513))
		var input struct {
			Value string `json:"value"`
		}
		if !ok || err != nil || len(body) > 512 || DecodeJSON(bytes.NewReader(body), &input) != nil ||
			(kind == "images" && (len(input.Value) == 0 || len(input.Value) > 255)) ||
			(kind != "images" && !newPodmanResourceName.MatchString(input.Value)) {
			apiError(w, http.StatusBadRequest, "invalid_request")
			return
		}
		a.call(w, r, podman.Request{Operation: "action", Kind: kind, Context: contextID, Action: action, Value: input.Value})
	}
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
		case "podman_not_installed", "context_unavailable", "podman_broker_unavailable", "podman_policy_unavailable", "unavailable":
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
	if id == "" {
		if !a.beginRegistryCheck(context.WithoutCancel(r.Context()), contextID, true) {
			apiError(w, http.StatusConflict, "update_in_progress")
			return
		}
		reply(w, http.StatusAccepted, map[string]bool{"accepted": true})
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
			target: id, Failure: failure, AvailableCount: countAvailable(items),
		}
		a.busy = false
		a.mu.Unlock()
	}()
	reply(w, http.StatusAccepted, map[string]bool{"accepted": true})
}

func (a *appsAPI) scheduleChecks(ctx context.Context) {
	ticker := time.NewTicker(time.Minute)
	defer ticker.Stop()
	for {
		a.checkDueContexts(ctx)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (a *appsAPI) checkDueContexts(ctx context.Context) {
	statusCtx, cancel := context.WithTimeout(ctx, 8*time.Second)
	response, err := a.client.Call(statusCtx, podman.Request{Operation: "status"}, nil)
	cancel()
	var status podman.Status
	if err != nil || json.Unmarshal(response, &status) != nil || !status.Installed {
		return
	}
	for _, owner := range status.Contexts {
		if owner.Rootless && podman.ValidContextID(owner.ID) {
			a.importRegistryCache(ctx, owner.ID)
			a.beginRegistryCheck(ctx, owner.ID, false)
		}
	}
}

type registryScanResponse struct {
	Items     []json.RawMessage `json:"items"`
	Complete  bool              `json:"complete"`
	CheckedAt time.Time         `json:"checked_at"`
}

func validRegistryScan(result registryScanResponse) bool {
	return result.Items != nil && len(result.Items) <= 512 && !result.CheckedAt.IsZero()
}

func (a *appsAPI) importRegistryCache(ctx context.Context, owner string) {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	raw, err := a.client.Call(ctx, podman.Request{Operation: "registry_cached", Kind: "containers", Context: owner}, nil)
	var result registryScanResponse
	if err != nil || json.Unmarshal(raw, &result) != nil || !validRegistryScan(result) {
		return
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	snapshot, exists := a.updates[owner]
	if (!exists && len(a.updates) >= 8) || a.busy || snapshot.Checking ||
		result.CheckedAt.UnixMilli() <= snapshot.AttemptedAtMS || time.Since(result.CheckedAt) > 6*time.Hour {
		return
	}
	snapshot.AttemptedAtMS = result.CheckedAt.UnixMilli()
	a.recordRegistryScan(owner, snapshot, result, true, nil)
}

func (a *appsAPI) beginRegistryCheck(ctx context.Context, owner string, manual bool) bool {
	now := time.Now()
	a.mu.Lock()
	snapshot := a.updates[owner]
	interval := 6 * time.Hour
	if manual {
		interval = 30 * time.Second
	} else if snapshot.Stale || snapshot.Failure != "" {
		interval = 15 * time.Minute
	}
	if snapshot.Checking || snapshot.AttemptedAtMS > 0 &&
		now.Sub(time.UnixMilli(snapshot.AttemptedAtMS)) < interval {
		a.mu.Unlock()
		return true
	}
	if a.busy {
		a.mu.Unlock()
		return false
	}
	if _, exists := a.updates[owner]; !exists && len(a.updates) >= 8 {
		a.mu.Unlock()
		return false
	}
	snapshot.Checking = true
	snapshot.AttemptedAtMS = now.UnixMilli()
	a.updates[owner] = snapshot
	a.mu.Unlock()
	go a.scanRegistries(ctx, owner)
	return true
}

func (a *appsAPI) scanRegistries(ctx context.Context, owner string) {
	ctx, cancel := context.WithTimeout(ctx, 7*time.Minute)
	defer cancel()
	raw, err := a.client.Call(ctx, podman.Request{Operation: "registry_scan", Kind: "containers", Context: owner}, nil)
	var result registryScanResponse
	valid := err == nil && json.Unmarshal(raw, &result) == nil && validRegistryScan(result)
	a.mu.Lock()
	defer a.mu.Unlock()
	a.recordRegistryScan(owner, a.updates[owner], result, valid, err)
}

// recordRegistryScan is called with a.mu held.
func (a *appsAPI) recordRegistryScan(owner string, snapshot updateSnapshot, result registryScanResponse, valid bool, err error) {
	snapshot.Checking = false
	snapshot.AllChecked = valid && result.Complete
	snapshot.Stale = !snapshot.AllChecked
	switch {
	case snapshot.AllChecked:
		snapshot.CheckedAtMS = result.CheckedAt.UnixMilli()
		snapshot.Items = result.Items
		snapshot.Failure = ""
	case valid:
		snapshot.Items = retainRegistryItems(result.Items, snapshot.Items)
		snapshot.Failure = "registry_check_incomplete"
	default:
		_, snapshot.Failure = podmanFailure(err)
		snapshot.Items = slices.Clone(snapshot.Items)
		for i, raw := range snapshot.Items {
			var item map[string]any
			if json.Unmarshal(raw, &item) == nil && item != nil {
				item["can_apply"] = false
				item["stale"] = true
				snapshot.Items[i], _ = json.Marshal(item)
			}
		}
	}
	snapshot.AvailableCount = countAvailable(snapshot.Items)
	a.updates[owner] = snapshot
	_ = a.saveUpdates()
}

func retainRegistryItems(latest, previous []json.RawMessage) []json.RawMessage {
	byID := make(map[string]json.RawMessage, len(previous))
	for _, raw := range previous {
		var item podman.Update
		if json.Unmarshal(raw, &item) == nil && item.State == "available" {
			byID[item.ID] = raw
		}
	}
	for i, raw := range latest {
		var item podman.Update
		if json.Unmarshal(raw, &item) != nil || (item.State != "registry_unavailable" && item.State != "unknown") {
			continue
		}
		if prior, ok := byID[item.ID]; ok {
			var retained map[string]any
			if json.Unmarshal(prior, &retained) == nil {
				retained["can_apply"] = false
				retained["stale"] = true
				if item.Reason != "" {
					retained["reason"] = item.Reason
				}
				latest[i], _ = json.Marshal(retained)
			}
		}
	}
	return latest
}

func countAvailable(items []json.RawMessage) int {
	count := 0
	for _, raw := range items {
		var item podman.Update
		if json.Unmarshal(raw, &item) == nil && item.State == "available" {
			count++
		}
	}
	return count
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
	if snapshot.Checking || !eligible {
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
	ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), 15*time.Second)
	raw, err := a.client.Call(ctx, updateJobRequest("update_submit", job), nil)
	cancel()
	if err == nil {
		a.recordBrokerJob(job, raw)
	} else {
		// An absent reply can hide an accepted job. Reconcile only this original
		// ID; never send another mutation automatically.
		var declared *podman.Error
		if errors.As(err, &declared) && (declared.Code == "invalid_request" ||
			declared.Code == "forbidden" || declared.Code == "conflict") {
			a.finishUpdate(job, "failed", declared.Code)
		}
	}
	go a.trackUpdate(job)
	reply(w, http.StatusAccepted, job)
}

func eligibleUpdate(items []json.RawMessage, id string) (podman.Update, bool) {
	for _, item := range items {
		var update podman.Update
		var freshness struct {
			Stale bool `json:"stale"`
		}
		if json.Unmarshal(item, &update) == nil && json.Unmarshal(item, &freshness) == nil &&
			update.ID == id && update.State == "available" && update.CanApply && !freshness.Stale &&
			!update.CheckedAt.IsZero() && time.Since(update.CheckedAt) >= 0 && time.Since(update.CheckedAt) <= 6*time.Hour {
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

func updateJobRequest(operation string, job updateJob) podman.Request {
	return podman.Request{
		Operation: operation, Kind: "containers", Context: job.Context,
		ID: job.ContainerID, JobID: job.ID,
	}
}

func activeUpdate(state string) bool {
	return state != "completed" && state != "failed"
}

func (a *appsAPI) trackUpdate(job updateJob) {
	ctx := a.ctx
	if ctx == nil {
		ctx = context.Background()
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		a.mu.Lock()
		index := slices.IndexFunc(a.jobs, func(candidate updateJob) bool { return candidate.ID == job.ID })
		active := index >= 0 && activeUpdate(a.jobs[index].State)
		a.mu.Unlock()
		if !active {
			return
		}
		pollCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
		raw, err := a.client.Call(pollCtx, updateJobRequest("update_status", job), nil)
		cancel()
		if err == nil {
			if a.recordBrokerJob(job, raw) {
				return
			}
		} else if _, code := podmanFailure(err); code == "not_found" {
			a.finishUpdate(job, "failed", "update_not_verified")
			return
		}
		select {
		case <-ctx.Done():
			// Preserve the receipt for a later API restart or reconnect.
			return
		case <-ticker.C:
		}
	}
}

func (a *appsAPI) recordBrokerJob(job updateJob, raw json.RawMessage) bool {
	var status updateJob
	if json.Unmarshal(raw, &status) != nil || status.ID != job.ID || status.Context != job.Context ||
		status.ContainerID != job.ContainerID {
		return false
	}
	status.ContainerName = job.ContainerName
	a.mu.Lock()
	for i := range a.jobs {
		cached := a.jobs[i]
		if cached.ID == job.ID && (cached.State != status.State || cached.UpdatedAtMS != status.UpdatedAtMS) {
			a.jobs[i] = status
			_ = a.saveJobs()
		}
	}
	finished := !activeUpdate(status.State)
	if finished {
		a.invalidateAfterUpdate(job.Context)
	}
	a.mu.Unlock()
	if finished && a.ctx != nil {
		a.beginRegistryCheck(a.ctx, job.Context, true)
	}
	return finished
}

func (a *appsAPI) finishUpdate(job updateJob, state, code string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.setJob(job.ID, state, code)
	a.invalidateAfterUpdate(job.Context)
}

func (a *appsAPI) invalidateAfterUpdate(owner string) {
	a.busy = false
	delete(a.updates, owner)
	_ = a.saveUpdates()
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
	for _, job := range jobs {
		if activeUpdate(job.State) {
			a.busy = true
		}
	}
	a.jobs = jobs
}

func (a *appsAPI) saveJobs() error {
	return saveAppsSnapshot(a.jobPath, a.jobs)
}

func (a *appsAPI) restoreUpdates() {
	if a.jobPath == "" {
		return
	}
	file, err := os.Open(a.jobPath + ".updates")
	if err != nil {
		return
	}
	defer file.Close()
	var snapshots map[string]updateSnapshot
	if json.NewDecoder(io.LimitReader(file, 4<<20)).Decode(&snapshots) == nil && len(snapshots) <= 8 {
		for owner, snapshot := range snapshots {
			if podman.ValidContextID(owner) && len(snapshot.Items) <= 512 {
				snapshot.Checking = false
				a.updates[owner] = snapshot
			}
		}
	}
}

func (a *appsAPI) saveUpdates() error {
	if a.jobPath == "" {
		return nil
	}
	return saveAppsSnapshot(a.jobPath+".updates", a.updates)
}

func saveAppsSnapshot(path string, payload any) error {
	if path == "" {
		return nil
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".podman-state-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	err = json.NewEncoder(file).Encode(payload)
	if err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err != nil || closeErr != nil {
		return errors.Join(err, closeErr)
	}
	return os.Rename(file.Name(), path)
}
