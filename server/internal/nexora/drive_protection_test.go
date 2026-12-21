package nexora

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestDriveProtectionEndpointIsReadOnlyAndAuthenticated(t *testing.T) {
	handler := (&api{}).routes()
	for _, test := range []struct {
		method string
		status int
	}{{"GET", http.StatusUnauthorized}, {"POST", http.StatusMethodNotAllowed}} {
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(test.method, "/api/v1/drive-protection", nil))
		if response.Code != test.status {
			t.Fatalf("%s returned %d, want %d", test.method, response.Code, test.status)
		}
	}
}

func TestDriveProtectionReportRejectsUntrustedOrStaleEvidence(t *testing.T) {
	parent := t.TempDir()
	report := filepath.Join(parent, "report")
	if err := os.Mkdir(report, 0o750); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(report, "status.json")
	now := time.Unix(1000, 0)
	if err := os.WriteFile(path, []byte("{\"version\":1,\"observed_at\":1000}"), 0o660); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0o660); err != nil {
		t.Fatal(err)
	}
	if _, err := readProtectionReport(report, now); err == nil {
		t.Fatal("accepted writable status")
	}
	if os.Geteuid() != 0 {
		return
	}
	if err := os.Chmod(path, 0o640); err != nil {
		t.Fatal(err)
	}
	if _, err := readProtectionReport(report, now); err != nil {
		t.Fatal(err)
	}
	if _, err := readProtectionReport(report, now.Add(4*time.Minute)); err == nil {
		t.Fatal("accepted stale status")
	}
}
