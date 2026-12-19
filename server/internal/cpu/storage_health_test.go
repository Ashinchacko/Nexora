package cpu

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestHealthCacheExpiresAndFollowsDiskSequence(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sdz/diskseq": "9",
		"run/nexora-smart/9.json":     `{"status":"Warning","temperature_c":41,"power_on_hours":815}`,
	})
	r := NewReader(root)
	d := StorageDevice{Name: "sdz"}
	h := r.StorageHealthFor(d)
	if h == nil || h.Status != "Warning" || *h.TemperatureC != 41 || *h.PowerOnHours != 815 {
		t.Fatal(h)
	}
	old := time.Now().Add(-16 * time.Minute)
	if err := os.Chtimes(filepath.Join(root, "run/nexora-smart/9.json"), old, old); err != nil {
		t.Fatal(err)
	}
	if r.StorageHealthFor(d) != nil {
		t.Fatal("stale SMART cache")
	}
	writeCPUFixture(t, root, map[string]string{"sys/class/block/sdz/diskseq": "10", "run/nexora-smart/9.json": `{"status":"Healthy"}`})
	if r.StorageHealthFor(d) != nil {
		t.Fatal("reused health of removed drive")
	}
}
