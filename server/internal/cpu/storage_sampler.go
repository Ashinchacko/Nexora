package cpu

import (
	"cmp"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type StorageSnapshot struct {
	TimestampMS int64           `json:"timestamp_ms"`
	Devices     []StorageDevice `json:"devices"`
	Events      []StorageEvent  `json:"events"`
}

type StorageEvent struct {
	TimestampMS int64  `json:"timestamp_ms"`
	DeviceID    string `json:"device_id"`
	Message     string `json:"message"`
}

type StorageHistory struct {
	HistoryWindow
	ID          string          `json:"id"`
	TimestampMS int64           `json:"timestamp_ms"`
	Samples     []StorageSample `json:"samples"`
}

type StorageSample struct {
	SampleAggregation
	TimestampMS        int64    `json:"timestamp_ms"`
	Read               *float64 `json:"read_bytes_per_second"`
	Write              *float64 `json:"write_bytes_per_second"`
	UtilizationPercent *float64 `json:"utilization_percent"`
	TemperatureCelsius *float64 `json:"temperature_celsius"`
}

type diskIdentity struct {
	dev   string
	inode uint64
	seq   string
}
type diskCounters struct {
	identity    diskIdentity
	read, write uint64
	valid       bool
}
type diskLife struct {
	since    int64
	counters diskCounters
}
type diskPoint struct {
	id          string
	read, write *float64
}
type storageRead struct {
	devices  []StorageDevice
	counters map[string]diskCounters
}
type storageCollector struct {
	reader              *Reader
	inventoryAt, raidAt time.Time
	identities          map[string]diskIdentity
	devices             []StorageDevice
}

// All sysfs, filesystem and counter reads run outside the sampler lock.
// One goroutine owns this metadata cache. Published values stay immutable.
func (c *storageCollector) read(now time.Time) storageRead {
	counters := c.reader.diskStats()
	changed := false
	if counters != nil {
		identities := make(map[string]diskIdentity, len(counters))
		for name, counter := range counters {
			identities[name] = counter.identity
		}
		changed = !maps.Equal(identities, c.identities)
		c.identities = identities
	}
	if changed || c.devices == nil || now.Before(c.inventoryAt) || now.Sub(c.inventoryAt) >= 15*time.Second {
		devices, err := c.reader.ReadStorage()
		if err != nil {
			c.devices = nil
			return storageRead{}
		}
		if devices == nil {
			devices = []StorageDevice{}
		}
		for i, d := range devices {
			if d.Kind != "RAID" && d.Kind != "Logical" {
				devices[i].Health = c.reader.StorageHealthFor(d)
			}
		}
		c.devices = devices
		c.inventoryAt = now
		c.raidAt = time.Time{}
	}
	if now.Before(c.raidAt) || now.Sub(c.raidAt) >= 6*time.Second {
		c.reader.refreshStorageRAID(c.devices)
		c.raidAt = now
	}
	return storageRead{devices: slices.Clone(c.devices), counters: counters}
}

func (r *Reader) diskStats() map[string]diskCounters {
	data, err := os.ReadFile(filepath.Join(r.root, "proc/diskstats"))
	if err != nil {
		return nil
	}
	counters := make(map[string]diskCounters)
	for line := range strings.Lines(string(data)) {
		f := strings.Fields(line)
		if len(f) < 10 || !validStorageComponent(f[2]) {
			continue
		}
		name := f[2]
		if strings.HasPrefix(name, "loop") || strings.HasPrefix(name, "ram") || strings.HasPrefix(name, "zram") {
			continue
		}
		dir := filepath.Join(r.root, "sys/class/block", name)
		info, err := os.Stat(dir)
		if err != nil {
			continue
		}
		dev := f[0] + ":" + f[1]
		if reported := readText(filepath.Join(dir, "dev")); reported != "" && dev != reported {
			continue
		}
		id := diskIdentity{dev: dev, seq: readText(filepath.Join(dir, "diskseq"))}
		if st, ok := info.Sys().(*syscall.Stat_t); ok {
			id.inode = uint64(st.Ino)
		}
		read, e1 := strconv.ParseUint(f[5], 10, 64)
		write, e2 := strconv.ParseUint(f[9], 10, 64)
		counters[name] = diskCounters{id, read, write, e1 == nil && e2 == nil}
	}
	return counters
}

func diskRate(old, current uint64, elapsed time.Duration) *float64 {
	if elapsed <= 0 || current < old {
		return nil
	}
	// The diskstats ABI always counts 512-byte sectors, including 4Kn media.
	value := float64(current-old) * 512 / elapsed.Seconds()
	return &value
}

const maxDiskSeries = 128

func (s *Sampler) sampleDisks(input storageRead, nowMS, elapsedMS int64, elapsed time.Duration) []diskPoint {
	previous := s.currentStorage
	if input.devices == nil {
		s.currentStorage = StorageSnapshot{Events: previous.Events}
		s.diskLifetimes = nil
		return nil
	}
	next := StorageSnapshot{TimestampMS: nowMS, Devices: input.devices, Events: slices.Clone(previous.Events)}
	if next.Events == nil {
		next.Events = []StorageEvent{}
	}
	if previous.TimestampMS > 0 {
		next.updateActivity(previous.Devices)
	}
	live := map[string]diskLife{}
	points := make([]diskPoint, 0, len(input.devices))
	contiguous := elapsed > 0 && elapsed <= s.gapLimit() && elapsedMS > 0 && elapsedMS <= s.gapLimit().Milliseconds() && previous.TimestampMS == nowMS-elapsedMS
	add := func(id, name string) diskPoint {
		p := diskPoint{id: id}
		if _, exists := live[id]; id == "" || exists || len(live) >= maxDiskSeries {
			return p
		}
		counter := input.counters[name]
		life := diskLife{nowMS, counter}
		if old, ok := s.diskLifetimes[id]; ok {
			if input.counters == nil {
				life.counters.identity = old.counters.identity
			}
			if old.counters.identity == life.counters.identity {
				life.since = old.since
				if contiguous && old.counters.valid && counter.valid {
					p.read = diskRate(old.counters.read, counter.read, elapsed)
					p.write = diskRate(old.counters.write, counter.write, elapsed)
				}
			}
		}
		live[id] = life
		points = append(points, p)
		return p
	}
	for i, d := range next.Devices {
		p := add(d.ID, d.Name)
		next.Devices[i].Read, next.Devices[i].Write = p.read, p.write
	}
	for _, d := range next.Devices {
		if d.RAID != nil {
			for _, m := range d.RAID.Members {
				if m.IOID != m.DeviceID {
					add(m.IOID, m.Name)
				}
			}
		}
	}
	slices.SortFunc(points, func(a, b diskPoint) int { return cmp.Compare(a.id, b.id) })
	s.diskLifetimes = live
	s.currentStorage = next
	return points
}

func (n *StorageSnapshot) updateActivity(previous []StorageDevice) {
	old := map[string]StorageDevice{}
	for _, d := range previous {
		old[d.ID] = d
	}
	record := func(id, message string) {
		if len(n.Events) >= 64 {
			n.Events = n.Events[1:]
		}
		n.Events = append(n.Events, StorageEvent{n.TimestampMS, id, message})
	}
	for _, d := range n.Devices {
		prev, known := old[d.ID]
		delete(old, d.ID)
		if !known {
			if d.RAID != nil {
				record(d.ID, "Array detected")
			} else {
				record(d.ID, "Device detected")
			}
			continue
		}
		a, b := prev.RAID, d.RAID
		if a == nil || b == nil || a.State == "" || b.State == "" {
			continue
		}
		if a.Health != b.Health {
			record(d.ID, "Array health changed to "+b.Health)
		}
		if a.State != b.State {
			record(d.ID, "Array state changed to "+b.State)
		}
		if a.SyncAction != b.SyncAction && b.SyncAction != "" {
			record(d.ID, "Sync action changed to "+b.SyncAction)
		} else if raidSyncActive(b.SyncAction) && a.ProgressPercent != nil && b.ProgressPercent != nil && int(*a.ProgressPercent/10) != int(*b.ProgressPercent/10) {
			record(d.ID, fmt.Sprintf("%s %.1f%%", b.SyncAction, *b.ProgressPercent))
		}
		states := map[string]string{}
		for _, m := range a.Members {
			if m.Name != "" {
				states[m.Name] = m.State
			}
		}
		for _, m := range b.Members {
			if m.Name != "" {
				if states[m.Name] != m.State {
					record(d.ID, m.Name+" · "+m.State)
				}
				delete(states, m.Name)
			}
		}
		for name := range states {
			record(d.ID, name+" no longer listed")
		}
	}
	for id, d := range old {
		record(id, d.Name+" no longer detected")
	}
}

func (s *Sampler) CurrentStorage() StorageSnapshot {
	s.mu.RLock()
	current := s.currentStorage
	s.mu.RUnlock()
	current.Events = slices.Clone(current.Events)
	current.Devices = slices.Clone(current.Devices)
	for i := range current.Devices {
		d := &current.Devices[i]
		d.Partitions = slices.Clone(d.Partitions)
		d.ChildIDs = slices.Clone(d.ChildIDs)
		d.Read = copyValue(d.Read)
		d.Write = copyValue(d.Write)
		d.CapacityBytes = copyValue(d.CapacityBytes)
		d.UnallocatedBytes = copyValue(d.UnallocatedBytes)
		d.Filesystems = slices.Clone(d.Filesystems)
		for j := range d.Filesystems {
			f := &d.Filesystems[j]
			f.Mounts = slices.Clone(f.Mounts)
			f.TotalBytes = copyValue(f.TotalBytes)
			f.UsedBytes = copyValue(f.UsedBytes)
			f.AvailableBytes = copyValue(f.AvailableBytes)
		}
		if h := copyValue(d.Health); h != nil {
			h.TemperatureC = copyValue(h.TemperatureC)
			h.PowerOnHours = copyValue(h.PowerOnHours)
			h.WearPercent = copyValue(h.WearPercent)
			d.Health = h
		}
		if a := copyValue(d.RAID); a != nil {
			a.Configured = copyValue(a.Configured)
			a.Active = copyValue(a.Active)
			a.Failed = copyValue(a.Failed)
			a.Spares = copyValue(a.Spares)
			a.ProgressPercent = copyValue(a.ProgressPercent)
			a.Members = slices.Clone(a.Members)
			for j := range a.Members {
				m := &a.Members[j]
				m.Slot = copyValue(m.Slot)
				m.CapacityBytes = copyValue(m.CapacityBytes)
			}
			d.RAID = a
		}
	}
	return current
}

func (s *Sampler) StorageHistory(id, rangeName string) (StorageHistory, bool) {
	window := rangeDuration(rangeName)
	if window == 0 {
		return StorageHistory{}, false
	}
	s.mu.RLock()
	life, ok := s.diskLifetimes[id]
	if !ok {
		s.mu.RUnlock()
		return StorageHistory{}, false
	}
	end, points := historyWindow(s, window, life.since, func(o observation) (*float64, *float64) {
		i, ok := slices.BinarySearchFunc(o.disks, id, func(p diskPoint, id string) int { return cmp.Compare(p.id, id) })
		if !ok {
			return nil, nil
		}
		return o.disks[i].read, o.disks[i].write
	})
	s.mu.RUnlock()
	points = downsample(points)
	result := StorageHistory{ID: id, TimestampMS: end, Samples: make([]StorageSample, len(points))}
	for i, p := range points {
		result.Samples[i] = StorageSample{TimestampMS: p.timestampMS, Read: copyValue(p.first), Write: copyValue(p.second)}
	}
	return result, true
}
