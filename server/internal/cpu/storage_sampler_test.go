package cpu

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestDiskSamplerSectorRatesAndRemoval(t *testing.T) {
	root := t.TempDir()
	now := time.Unix(1800000000, 0)
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sdx/dev":                      "8:1",
		"sys/class/block/sdx/size":                     "456",
		"sys/class/block/sdx/diskseq":                  "1",
		"sys/class/block/sdx/device/serial":            "FIXTURE",
		"sys/class/block/sdx/queue/logical_block_size": "4096",
		"proc/diskstats":                               "8 1 sdx 42 0 100 1234 5 0 200 345 0 0 0\n",
	})
	s := NewSampler(NewReader(root))
	s.now = func() time.Time { return now }
	s.sample()
	first := s.CurrentStorage()
	if len(first.Devices) != 1 || first.Devices[0].Read != nil {
		t.Fatalf("expected one collecting device, got %+v", first)
	}
	id := first.Devices[0].ID
	now = now.Add(2500 * time.Millisecond)
	writeCPUFixture(t, root, map[string]string{"proc/diskstats": "8 1 sdx 42 0 105 1234 5 0 200 345 0 0 0\n"})
	s.sample()
	current := s.CurrentStorage()
	assertMeasurement(t, current.Devices[0].Read, 1024)
	assertMeasurement(t, current.Devices[0].Write, 0)
	*current.Devices[0].Read = 0
	assertMeasurement(t, s.CurrentStorage().Devices[0].Read, 1024)
	now = now.Add(sampleInterval)
	writeCPUFixture(t, root, map[string]string{"proc/diskstats": "8 1 sdx 42 0 1 1234 5 0 203 345 0 0 0\n"})
	s.sample()
	if s.CurrentStorage().Devices[0].Read != nil {
		t.Fatal("reset yielded a spike")
	}
	history, ok := s.StorageHistory(id, "1m")
	if !ok || len(history.Samples) != 3 || history.Samples[2].Read != nil {
		t.Fatalf("unexpected history %+v", history)
	}
	assertMeasurement(t, history.Samples[2].Write, 512)
	if _, ok := s.StorageHistory(id, "1y"); ok {
		t.Fatal("accepted invalid range")
	}
	now = now.Add(sampleInterval)
	writeCPUFixture(t, root, map[string]string{"sys/class/block/sdx/diskseq": "2"})
	s.sample()
	h, ok := s.StorageHistory(id, "1m")
	if !ok || len(h.Samples) != 1 || h.Samples[0].Read != nil {
		t.Fatalf("reused old device history %+v", h)
	}
	if err := os.RemoveAll(filepath.Join(root, "sys/class/block/sdx")); err != nil {
		t.Fatal(err)
	}
	now = now.Add(sampleInterval)
	s.sample()
	if _, ok := s.StorageHistory(id, "1m"); ok || len(s.CurrentStorage().Devices) != 0 {
		t.Fatal("removed device remained visible")
	}
}

func TestStorageArrayMembersAndActivity(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/md0/md/level": "raid6", "sys/class/block/md0/md/array_state": "active",
		"sys/class/block/md0/md/raid_disks": "4", "sys/class/block/md0/md/degraded": "1",
		"sys/class/block/md0/md/sync_action": "resync", "sys/class/block/md0/md/sync_completed": "10 / 40",
		"sys/class/block/md0/md/dev-sda1/slot": "3", "sys/class/block/md0/md/dev-sda1/state": "in_sync",
		"sys/class/block/md0/md/dev-sdb/slot": "0", "sys/class/block/md0/md/dev-sdb/state": "in_sync",
		"sys/class/block/md0/md/dev-sdc/slot": "1", "sys/class/block/md0/md/dev-sdc/state": "in_sync",
		"sys/class/block/md0/md/dev-sdd/slot": "none", "sys/class/block/md0/md/dev-sdd/state": "spare",
		"sys/class/block/sda1/partition": "1", "sys/class/block/sda1/size": "100",
	})
	r := NewReader(root)
	devices := []StorageDevice{{ID: "disk", Name: "sda", Partitions: []string{"sda1"}}, {ID: "array", Name: "md0", Kind: "RAID"}}
	r.refreshStorageRAID(devices)
	a := devices[1].RAID
	if a == nil || a.Level != "raid6" || a.Health != "degraded" || *a.Active != 3 || *a.Spares != 1 || len(a.Members) != 5 {
		t.Fatalf("invalid array %+v", a)
	}
	assertMeasurement(t, a.ProgressPercent, 25)
	if a.Members[2].State != "missing" || *a.Members[2].Slot != 2 || a.Members[4].State != "spare" {
		t.Fatalf("slot inference inconsistent %+v", a.Members)
	}
	m := a.Members[3]
	if m.Name != "sda1" || *m.CapacityBytes != 51200 || m.DeviceID != "disk" || len(m.IOID) != 32 {
		t.Fatalf("bad partition association %+v", m)
	}
	if raidMemberState("faulty", nil, "idle") != "faulty" || raidMemberState("spare", m.Slot, "recover") != "rebuilding" {
		t.Fatal("invalid member state")
	}
	if parseRAIDProgress("1/0") != nil || parseRAIDProgress("4/2") != nil {
		t.Fatal("invalid progress accepted")
	}
	next := StorageSnapshot{TimestampMS: 100, Devices: devices}
	next.updateActivity(devices)
	if len(next.Events) != 0 {
		t.Fatal("unchanged arrays should not log events")
	}
	before := []StorageDevice{{ID: "disk"}, {ID: "array", RAID: &StorageRAID{State: "clean", Health: "healthy", SyncAction: "idle"}}}
	for range 100 {
		next.updateActivity(before)
	}
	if len(next.Events) != 64 || next.Events[0].DeviceID != "array" {
		t.Fatal("unbounded or unrelated logs")
	}
}

func TestStorageMDStatusFallback(t *testing.T) {
	var a StorageRAID
	supplementMDStatus(&a, "md9", "md0 : active raid1 sda[8]\n 123 blocks [2/1] [U_]\nmd9 : active raid5 sdb[4] sdc[5]\n 123 blocks super 1.2 [3/2] [UU_]\n")
	if a.Level != "raid5" || a.State != "active" || a.Configured == nil || *a.Configured != 3 || a.Failed == nil || *a.Failed != 1 || len(a.Members) != 0 {
		t.Fatalf("bad mdstat inference %+v", a)
	}
}
