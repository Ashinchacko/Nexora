package nexora

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestIndependentBackupReportKeepsMostRecentRestorePoints(t *testing.T) {
	detail := strings.Repeat("x", 140*1024)
	point := func(id string) string {
		return `{"id":` + id + `,"description":"` + detail + `"}`
	}
	metadata := map[string]json.RawMessage{
		"snapshot_count": json.RawMessage("10"),
		"snapshots":      json.RawMessage("[" + point("3") + "," + point("2") + "," + point("1") + "]"),
	}
	independent := json.RawMessage(`{"status":"active","jobs":[{"id":"independent","detail":"` + detail + `"}]}`)
	addIndependentBackups(metadata, independent, len(metadata["snapshots"]))
	if string(metadata["independent"]) != string(independent) ||
		string(metadata["snapshots_truncated"]) != "true" || string(metadata["snapshot_count"]) != "10" {
		t.Fatal("independent backup metadata or authoritative count was lost")
	}
	var points []struct{ ID int }
	if err := json.Unmarshal(metadata["snapshots"], &points); err != nil ||
		len(points) != 2 || points[0].ID != 3 || points[1].ID != 2 {
		t.Fatalf("did not preserve the newest restore points: %v, %v", points, err)
	}
	data, err := json.Marshal(metadata)
	if err != nil || len(data) > backupReportLimit {
		t.Fatal("combined report exceeds its response budget")
	}
}

func TestRootBackupReportHidesLegacyServerBackupMetadata(t *testing.T) {
	raw := json.RawMessage(`{"status":"configured","generated_at_ms":42,"version":1,"jobs":[
		{"id":"replica","kind":"btrfs","source":"/","destination":"/archive","history":[{"status":"succeeded"}]},
		{"id":"root","kind":"snapshot","source":"/","destination":"/"},
		{"id":"data","kind":"btrfs","source":"/Storage/main","destination":"/archive"},
		{"id":"folder","kind":"folder","source":"/srv","destination":"/private"},
		{"id":"application","kind":"application","source":"/","destination":"/"},
		{"id":"unsafe","kind":"btrfs","source":"/","destination":"/archive/../other"}
	]}`)
	var got struct {
		Status string
		Jobs   []struct {
			ID      string
			History []json.RawMessage
		}
	}
	if err := json.Unmarshal(rootBackupReport(raw), &got); err != nil {
		t.Fatal(err)
	}
	if got.Status != "configured" || len(got.Jobs) != 2 || got.Jobs[0].ID != "replica" ||
		len(got.Jobs[0].History) != 1 || got.Jobs[1].ID != "root" {
		t.Fatalf("unexpected root report: %+v", got)
	}
	raw = json.RawMessage(`{"status":"configured","jobs":[{"id":"data","kind":"snapshot","source":"/data","destination":"/data"}]}`)
	if err := json.Unmarshal(rootBackupReport(raw), &got); err != nil ||
		got.Status != "not_configured" || len(got.Jobs) != 0 {
		t.Fatalf("retired-only report should be unconfigured: %+v, %v", got, err)
	}
}

func TestBackupRouteReadOnlyAndAuthenticated(t *testing.T) {
	handler := Handler(nil, nil, "fixture", nil)
	for method, expected := range map[string]int{
		http.MethodGet: http.StatusUnauthorized, http.MethodPost: http.StatusMethodNotAllowed,
	} {
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(method, "/api/v1/backup", nil))
		if response.Code != expected {
			t.Errorf("%s returned %d, want %d", method, response.Code, expected)
		}
	}
}

func TestBackupRootFilesystemUsesRootMount(t *testing.T) {
	path := filepath.Join(t.TempDir(), "mountinfo")
	body := "24 19 0:23 /@ / rw,relatime - ext4 /dev/root rw\n" +
		"25 24 0:24 /@data /Storage/main rw,relatime - btrfs /dev/data rw\n"
	if err := os.WriteFile(path, []byte(body), 0600); err != nil {
		t.Fatal(err)
	}
	if got := backupRootFilesystem(path); got != "ext4" {
		t.Fatalf("reported filesystem %q, want ext4", got)
	}
	if report := readBackupReport(path, time.Now()); report != nil {
		t.Fatal("non-root-owned or invalid report was accepted")
	}
}
