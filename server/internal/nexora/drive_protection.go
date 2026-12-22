package nexora

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"time"

	"golang.org/x/sys/unix"
)

const protectionReportLimit = 256_000

// The privileged unit owns this projection. HTTPS only reads it.
func readProtectionReport(directory string, now time.Time) (json.RawMessage, error) {
	dir, err := unix.Open(directory, unix.O_RDONLY|unix.O_CLOEXEC|unix.O_DIRECTORY|unix.O_NOFOLLOW, 0)
	if err != nil {
		return nil, err
	}
	defer unix.Close(dir)
	var metadata unix.Stat_t
	if err := unix.Fstat(dir, &metadata); err != nil {
		return nil, err
	}
	if metadata.Uid != 0 || metadata.Mode&0077 != 0050 {
		return nil, os.ErrPermission
	}
	fd, err := unix.Openat(dir, "status.json", unix.O_RDONLY|unix.O_CLOEXEC|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	file := os.NewFile(uintptr(fd), "drive-protection-report")
	defer file.Close()
	if err := unix.Fstat(fd, &metadata); err != nil {
		return nil, err
	}
	if metadata.Mode&unix.S_IFMT != unix.S_IFREG || metadata.Uid != 0 || metadata.Nlink != 1 ||
		metadata.Mode&0077 != 0040 || metadata.Size > protectionReportLimit {
		return nil, os.ErrPermission
	}
	buffer, err := io.ReadAll(io.LimitReader(file, protectionReportLimit+1))
	if err != nil || len(buffer) > protectionReportLimit {
		return nil, errors.New("drive protection report unavailable")
	}
	var header struct {
		Version    int   `json:"version"`
		ObservedAt int64 `json:"observed_at"`
	}
	if err := json.Unmarshal(buffer, &header); err != nil || header.Version != 1 {
		return nil, errors.New("invalid drive protection report")
	}
	age := now.Sub(time.Unix(header.ObservedAt, 0))
	if age < -5*time.Second || age > 3*time.Minute {
		return nil, errors.New("drive protection report is stale")
	}
	return buffer, nil
}

func (a *api) driveProtectionRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/drive-protection", a.authenticated(func(w http.ResponseWriter, _ *http.Request, _ administrator, _ []byte) {
		report, err := readProtectionReport("/run/nexora-drive-protection", time.Now())
		if err != nil {
			apiError(w, http.StatusServiceUnavailable, "drive_protection_unavailable")
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		reply(w, http.StatusOK, report)
	}))
}
