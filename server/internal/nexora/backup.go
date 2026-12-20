package nexora

import (
	"bufio"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

const backupReportPath = "/run/nexora-backup/status.json"
const backupReportLimit = 512 * 1024
const independentBackupReportPath = "/run/nexora-backup-infra/status.json"

func (a *api) backupRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/backup", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		if r.URL.RawQuery != "" {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		now := a.now()
		independent := rootBackupReport(readBackupReport(independentBackupReportPath, now))
		if report := readBackupReport(backupReportPath, now); report != nil {
			var metadata map[string]json.RawMessage
			if json.Unmarshal(report, &metadata) == nil && metadata != nil {
				delete(metadata, "independent")
				metadata["upgrade_restore_supported"] = json.RawMessage("false")
				var helper unix.Stat_t
				if unix.Lstat("/usr/local/libexec/nexora-system-backup", &helper) == nil &&
					helper.Uid == 0 && helper.Mode&unix.S_IFMT == unix.S_IFREG && helper.Mode&0o022 == 0 &&
					helper.Mode&0o111 != 0 {
					metadata["upgrade_restore_supported"] = json.RawMessage("true")
				}
				addIndependentBackups(metadata, independent, len(report))
				reply(w, http.StatusOK, metadata)
				return
			}
		}
		filesystem := backupRootFilesystem("/proc/self/mountinfo")
		status := "unavailable"
		if filesystem != "" && filesystem != "btrfs" {
			status = "unsupported"
		}
		result := map[string]any{
			"status": status, "root": map[string]string{"filesystem": filesystem, "mount_point": "/"},
		}
		if independent != nil {
			result["independent"] = independent
		}
		reply(w, http.StatusOK, result)
	}))
}

// Filter reports written by older installed collectors as well as new ones.
func rootBackupReport(raw json.RawMessage) json.RawMessage {
	if raw == nil {
		return nil
	}
	var report struct {
		Version int               `json:"version"`
		Status  string            `json:"status"`
		At      int64             `json:"generated_at_ms"`
		Jobs    []json.RawMessage `json:"jobs"`
	}
	if json.Unmarshal(raw, &report) != nil || len(report.Jobs) > 24 {
		return nil
	}
	root := make([]json.RawMessage, 0, len(report.Jobs))
	for _, rawJob := range report.Jobs {
		var job struct {
			Kind        string `json:"kind"`
			Source      string `json:"source"`
			Destination string `json:"destination"`
		}
		if json.Unmarshal(rawJob, &job) != nil || job.Source != "/" {
			continue
		}
		local := job.Kind == "snapshot" && job.Destination == "/"
		replica := job.Kind == "btrfs" && job.Destination != "/" && strings.HasPrefix(job.Destination, "/") && path.Clean(job.Destination) == job.Destination
		if local || replica {
			root = append(root, rawJob)
		}
	}
	if len(root) == 0 {
		report.Status = "not_configured"
	}
	report.Jobs = root
	body, err := json.Marshal(report)
	if err != nil {
		return nil
	}
	return body
}

// Keep the independent job report available when a large restore-point list
// would otherwise consume the response budget. The root count stays authoritative.
func addIndependentBackups(metadata map[string]json.RawMessage, independent json.RawMessage, rootSize int) {
	if independent == nil {
		return
	}
	const budget = backupReportLimit - 1024
	if rootSize+len(independent) <= budget {
		metadata["independent"] = independent
		return
	}
	var snapshots []json.RawMessage
	if json.Unmarshal(metadata["snapshots"], &snapshots) != nil || len(snapshots) == 0 {
		return
	}
	// Build the candidate separately so an oversized extension cannot erase
	// any original metadata.
	candidate := make(map[string]json.RawMessage, len(metadata)+1)
	for key, value := range metadata {
		candidate[key] = value
	}
	candidate["independent"] = independent
	candidate["snapshots"] = json.RawMessage("[]")
	candidate["snapshots_truncated"] = json.RawMessage("true")
	base, err := json.Marshal(candidate)
	if err != nil || len(base) > budget {
		return
	}
	size, keep := len(base), 0
	for _, snapshot := range snapshots {
		size += len(snapshot) + 1
		if size > budget {
			break
		}
		keep++
	}
	recent, err := json.Marshal(snapshots[:keep])
	if err != nil {
		return
	}
	metadata["independent"] = independent
	metadata["snapshots"] = recent
	metadata["snapshots_truncated"] = candidate["snapshots_truncated"]
}

func readBackupReport(path string, now time.Time) json.RawMessage {
	fd, err := unix.Open(path, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil
	}
	file := os.NewFile(uintptr(fd), path)
	defer file.Close()
	var stat unix.Stat_t
	if unix.Fstat(fd, &stat) != nil || stat.Mode&unix.S_IFMT != unix.S_IFREG || stat.Uid != 0 ||
		stat.Mode&0o022 != 0 || stat.Size > backupReportLimit {
		return nil
	}
	body, err := io.ReadAll(io.LimitReader(file, backupReportLimit+1))
	var header struct {
		Status string `json:"status"`
		At     int64  `json:"generated_at_ms"`
	}
	if err != nil || len(body) > backupReportLimit || json.Unmarshal(body, &header) != nil || header.Status == "" {
		return nil
	}
	age := now.Sub(time.UnixMilli(header.At))
	if header.At <= 0 || age < -time.Minute || age > 12*time.Minute {
		return nil
	}
	return body
}

func backupRootFilesystem(path string) string {
	file, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer file.Close()
	scanner := bufio.NewScanner(file)
	root := ""
	for scanner.Scan() {
		mount, filesystem, ok := strings.Cut(scanner.Text(), " - ")
		fields, kind := strings.Fields(mount), strings.Fields(filesystem)
		if ok && len(fields) >= 6 && fields[4] == "/" && len(kind) >= 1 {
			root = kind[0]
		}
	}
	return root
}
