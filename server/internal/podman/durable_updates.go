package podman

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sync"
	"time"
)

var updateJobID = regexp.MustCompile(`^[a-f0-9]{32}$`)

type DurableUpdateStatus struct {
	ID          string   `json:"id"`
	Context     string   `json:"context"`
	ContainerID string   `json:"container_id"`
	State       string   `json:"state"`
	Error       string   `json:"error,omitempty"`
	StartedAtMS int64    `json:"started_at_ms"`
	UpdatedAtMS int64    `json:"updated_at_ms"`
	Logs        []string `json:"logs,omitempty"`
}

type UpdateJobs struct {
	dir      string
	mu       sync.Mutex
	mutation chan struct{}
	active   string
}

func NewUpdateJobs(dir string) *UpdateJobs {
	return &UpdateJobs{dir: dir, mutation: make(chan struct{}, 1)}
}

func (jobs *UpdateJobs) tryMutation() (func(), bool) {
	select {
	case jobs.mutation <- struct{}{}:
		return func() { <-jobs.mutation }, true
	default:
		return nil, false
	}
}

func (r *Runtime) HandleUpdateJob(_ context.Context, owner Context, req Request) (any, error) {
	jobs := r.UpdateJobs
	if owner.UID == 0 {
		return nil, denied()
	}
	if jobs == nil || !updateJobID.MatchString(req.JobID) || !fullID.MatchString(req.ID) ||
		req.Kind != "containers" || req.Action != "" || req.Value != "" {
		return nil, invalid()
	}
	info, err := os.Lstat(jobs.dir)
	if err != nil || !info.IsDir() || info.Mode().Perm() != 0700 || !rootOwned(info) {
		return nil, unavailable()
	}
	jobs.mu.Lock()
	defer jobs.mu.Unlock()
	path := filepath.Join(jobs.dir, req.JobID+".json")
	status, err := loadDurableUpdate(path)
	switch {
	case err == nil:
		if status.ID != req.JobID || status.Context != owner.ID || status.ContainerID != req.ID {
			return nil, absent()
		}
		if status.State != "completed" && status.State != "failed" && jobs.active != status.ID {
			status.State = "failed"
			status.Error = "broker_restarted_outcome_unverified"
			status.UpdatedAtMS = time.Now().UnixMilli()
			if err := jobs.store(path, status); err != nil {
				return nil, unavailable()
			}
		}
		return status, nil
	case !errors.Is(err, os.ErrNotExist):
		return nil, unavailable()
	case req.Operation != "update_submit":
		return nil, absent()
	}
	unlock, ok := jobs.tryMutation()
	if !ok {
		return nil, conflict()
	}
	now := time.Now().UnixMilli()
	status = DurableUpdateStatus{
		ID: req.JobID, Context: owner.ID, ContainerID: req.ID, State: "checking",
		StartedAtMS: now, UpdatedAtMS: now, Logs: []string{"Preparing update."},
	}
	if err := jobs.store(path, status); err != nil {
		unlock()
		return nil, unavailable()
	}
	jobs.active = status.ID
	go func(status DurableUpdateStatus) {
		defer unlock()
		// An accepted job belongs to the broker, independently of the HTTPS client.
		worker, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
		defer cancel()
		worker = context.WithValue(worker, progressKey{}, func(stage string) {
			if message := knownUpdateStage(stage); message != "" {
				jobs.mu.Lock()
				defer jobs.mu.Unlock()
				status.State = stage
				status.UpdatedAtMS = time.Now().UnixMilli()
				if len(status.Logs) < 24 && status.Logs[len(status.Logs)-1] != message {
					status.Logs = append(status.Logs, message)
				}
				_ = jobs.store(path, status)
			}
		})
		result, err := r.update(worker, owner, req.ID, true)
		jobs.mu.Lock()
		defer jobs.mu.Unlock()
		defer func() { jobs.active = "" }()
		status.UpdatedAtMS = time.Now().UnixMilli()
		status.State, status.Error = "failed", "update_not_verified"
		if err == nil && result.State == "up_to_date" {
			status.State, status.Error = "completed", ""
		}
		status.Logs = append(status.Logs, knownUpdateStage(status.State))
		_ = jobs.store(path, status)
	}(status)
	return status, nil
}

func knownUpdateStage(stage string) string {
	switch stage {
	case "checking":
		return "Preparing update."
	case "downloading_and_restarting":
		return "Downloading images and restarting services."
	case "checking_health":
		return "Checking application health."
	case "completed":
		return "Update completed."
	case "failed":
		return "The update could not be verified. Review the existing service before retrying."
	default:
		return ""
	}
}

func loadDurableUpdate(path string) (DurableUpdateStatus, error) {
	var status DurableUpdateStatus
	file, err := os.Open(path)
	if err != nil {
		return status, err
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, 8193))
	if err != nil || len(data) > 8192 || json.Unmarshal(data, &status) != nil {
		return status, errors.New("invalid Podman job state")
	}
	return status, nil
}

func (jobs *UpdateJobs) store(path string, status DurableUpdateStatus) error {
	file, err := os.CreateTemp(jobs.dir, ".update-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	err = json.NewEncoder(file).Encode(status)
	if err == nil {
		err = file.Sync()
	}
	if err = errors.Join(err, file.Close()); err != nil {
		return err
	}
	if err := os.Rename(file.Name(), path); err != nil {
		return err
	}
	parent, err := os.Open(jobs.dir)
	if err != nil {
		return err
	}
	defer parent.Close()
	return parent.Sync()
}
