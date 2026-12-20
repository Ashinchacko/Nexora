package cpu

import (
	"errors"
	"testing"
	"time"

	"nexora/server/internal/storage"
)

func TestStorageSharedSamplesAndRestartGaps(t *testing.T) {
	s := NewSampler(samplerReader(func() (Reading, error) { return Reading{}, errors.New("CPU unavailable") }))
	now := time.Unix(1_800_000_000, 0)
	s.now = func() time.Time { return now }
	disk := storage.Device{ID: "disk-stable", Device: "sda", DiskSequence: 41}
	array := storage.Device{ID: "md-uuid", Device: "md0", DiskSequence: 89}
	input := storageInput{
		inventory: storageCollection{at: now, inventory: storage.Inventory{Devices: []storage.Device{disk}, Arrays: []storage.Device{array}}},
		counters: map[string]storage.Counters{
			"sda": {Major: 8, DiskSequence: 41, ReadSectors: 100, WrittenSectors: 200},
			"md0": {Major: 9, DiskSequence: 89, ReadSectors: 200, WrittenSectors: 400},
		},
		counterAt: now,
	}
	s.sampleWithStorage(&input)
	if s.CurrentStorage().Devices[0].ReadBytesPerSecond != nil {
		t.Fatal("first sample invented a rate")
	}
	now = now.Add(3 * time.Second)
	input.counterAt = input.counterAt.Add(3200 * time.Millisecond)
	input.counters["sda"] = storage.Counters{Major: 8, DiskSequence: 41, ReadSectors: 108, WrittenSectors: 216}
	input.counters["md0"] = storage.Counters{Major: 9, DiskSequence: 89, ReadSectors: 216, WrittenSectors: 400}
	s.sampleWithStorage(&input)
	drive := s.CurrentStorage().Devices[0]
	md := s.CurrentStorage().Arrays[0]
	if drive.ReadBytesPerSecond == nil || *drive.ReadBytesPerSecond != 1280 || *drive.WriteBytesPerSecond != 2560 ||
		md.ReadBytesPerSecond == nil || *md.ReadBytesPerSecond != 2560 || *md.WriteBytesPerSecond != 0 {
		t.Fatalf("expected independent rates using actual counter timing: %#v %#v", drive, md)
	}
	now = now.Add(3 * time.Second)
	input.counterAt = now
	input.counters["sda"] = storage.Counters{Major: 8, DiskSequence: 99, ReadSectors: 9000, WrittenSectors: 16000}
	s.sampleWithStorage(&input)
	history, ok := s.StorageHistory(disk.ID, "1m")
	if !ok || len(history.Samples) != 3 || history.Samples[2].ReadBytesPerSecond != nil {
		t.Fatalf("replacement should produce a gap: %+v", history)
	}
	now = now.Add(3 * time.Second)
	input.counterAt = now
	input.inventory = storageCollection{at: now, inventory: storage.Inventory{Arrays: []storage.Device{array}}}
	s.sampleWithStorage(&input)
	if _, valid := s.StorageHistory(disk.ID, "1m"); valid {
		t.Fatal("removed disk still resolved in current inventory")
	}
	now = now.Add(40 * time.Second)
	input.counterAt = now
	s.sampleWithStorage(&input)
	if s.CurrentStorage().TimestampMS != 0 {
		t.Fatal("stale inventory still reported as current")
	}
}

func TestStorageActivityTracksTransitionsWithoutInventingCompletion(t *testing.T) {
	state := storageState{}
	slot := 0
	array := storage.Device{ID: "array", State: "clean", SyncAction: "idle", Health: "healthy",
		Members: []storage.Member{{Slot: &slot, DeviceID: "drive", State: "active"}}}
	state.observeArrays([]storage.Device{array}, 1)
	state.observeArrays([]storage.Device{array}, 2)
	array.Members = []storage.Member{{Slot: &slot, DeviceID: "drive", State: "faulty"}}
	array.Health, array.SyncAction = "warning", "recover"
	state.observeArrays([]storage.Device{array}, 3)
	array.SyncAction = "idle"
	state.observeArrays([]storage.Device{array}, 4)
	events := state.activities["array"].Events
	want := []string{"Array detected", "Array degraded", "Array recover started", "Member slot 0 reported faulty", "Array recover is no longer active"}
	if len(events) != len(want) {
		t.Fatalf("activity: %+v", events)
	}
	for i, event := range events {
		if event.Message != want[i] || event.TimestampMS == 2 {
			t.Fatalf("activity row %d = %+v, want %s", i, event, want[i])
		}
	}
}

func TestStorageKeepsNewerHelperHealthAndPublishesDiskActivity(t *testing.T) {
	st := storageState{}
	now := time.Unix(1_800_000_000, 0)
	device := storage.Device{ID: "disk", Device: "sda", DiskSequence: 9, Health: "warning", SMARTObservedAtMS: now.UnixMilli()}
	direct := device
	direct.Health, direct.SMARTObservedAtMS = "healthy", now.Add(-time.Minute).UnixMilli()
	input := storageInput{
		inventory: storageCollection{at: now, inventory: storage.Inventory{Devices: []storage.Device{device}}},
		health:    storageCollection{at: now.Add(-time.Minute), inventory: storage.Inventory{Devices: []storage.Device{direct}}},
		counterAt: now,
	}
	st.sample(&input, now, false)
	if health := st.current.Devices[0].Health; health != "warning" {
		t.Fatalf("older direct SMART replaced the helper reading: %s", health)
	}
	now = now.Add(storageInventoryInterval)
	input.inventory.at, input.counterAt = now, now
	input.inventory.inventory.Devices = nil
	st.sample(&input, now, false)
	events := st.activities[device.ID].Events
	if len(events) != 2 || events[1].Message != "Device no longer detected" {
		t.Fatalf("expected an observed removal: %+v", events)
	}
}
