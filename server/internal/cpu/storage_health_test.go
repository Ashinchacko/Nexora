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

func TestTemperatureUsesOnlyDriveHwmon(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sda/diskseq":                         "2",
		"sys/class/block/sda/device/hwmon/hwmon0/name":        "drivetemp",
		"sys/class/block/sda/device/hwmon/hwmon0/temp1_input": "38750",
		"sys/class/block/sdb/device/hwmon/hwmon1/name":        "coretemp",
		"sys/class/block/sdb/device/hwmon/hwmon1/temp1_input": "60000",
		"sys/class/block/sdc/device/hwmon/hwmon2/name":        "drivetemp",
		"sys/class/block/sdc/device/hwmon/hwmon2/temp1_input": "150000",
		"sys/class/nvme/nvme0/hwmon/hwmon3/name":              "nvme",
		"sys/class/nvme/nvme0/hwmon/hwmon3/temp1_input":       "42000",
		"run/nexora-smart/2.json":                             `{"status":"Warning","temperature_c":null,"power_on_hours":815}`,
	})
	r := NewReader(root)
	sata := r.StorageHealthFor(StorageDevice{Name: "sda"})
	if sata == nil || sata.TemperatureC == nil || *sata.TemperatureC != 38.75 ||
		sata.Status != "Warning" || sata.PowerOnHours == nil || *sata.PowerOnHours != 815 {
		t.Fatalf("expected SATA temperature and cached SMART health, got %+v", sata)
	}
	nvme := r.StorageHealthFor(StorageDevice{Name: "nvme0n1"})
	if nvme == nil || nvme.TemperatureC == nil || *nvme.TemperatureC != 42 || nvme.Status != "Unavailable" {
		t.Fatalf("expected NVMe controller temperature, got %+v", nvme)
	}
	for _, name := range []string{"sdb", "sdc", "sdd"} {
		if health := r.StorageHealthFor(StorageDevice{Name: name}); health != nil {
			t.Errorf("expected no reading for %s, got %+v", name, health)
		}
	}
}

func TestTemperatureDoesNotReadSleepingOrRotatingDriveHwmon(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sda/diskseq":                         "2",
		"sys/class/block/sda/queue/rotational":                "1",
		"sys/class/block/sda/device/hwmon/hwmon0/name":        "drivetemp",
		"sys/class/block/sda/device/hwmon/hwmon0/temp1_input": "36000",
		"run/nexora-smart/2.json":                             `{"status":"Unavailable","reason":"sleeping"}`,
		"sys/class/block/sdb/queue/rotational":                "1",
		"sys/class/block/sdb/device/hwmon/hwmon1/name":        "drivetemp",
		"sys/class/block/sdb/device/hwmon/hwmon1/temp1_input": "41000",
	})
	r := NewReader(root)
	sleeping := r.StorageHealthFor(StorageDevice{Name: "sda"})
	if sleeping == nil || sleeping.Reason != "sleeping" || sleeping.TemperatureC != nil {
		t.Fatalf("sleeping drive health: %+v", sleeping)
	}
	if got := r.StorageHealthFor(StorageDevice{Name: "sdb"}); got != nil {
		t.Fatalf("unguarded rotating drive health: %+v", got)
	}
}
