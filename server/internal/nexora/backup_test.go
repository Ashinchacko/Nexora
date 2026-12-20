package nexora

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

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
