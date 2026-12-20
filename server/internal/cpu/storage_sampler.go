package cpu

import (
	"cmp"
	"context"
	"fmt"
	"slices"
	"time"

	"nexora/server/internal/storage"
)

const (
	storageInventoryInterval = 15 * time.Second
	storageInventoryExpiry   = 35 * time.Second
	storageHealthInterval    = 10 * time.Minute
	storageHealthExpiry      = 15 * time.Minute
	maxStorageDevices        = 96
	maxStorageActivities     = 2 * maxStorageDevices
	maxStorageEvents         = 100
)

type storageCollection struct {
	inventory storage.Inventory
	at        time.Time
	err       error
}

type storageCollectors struct {
	inventory <-chan storageCollection
	health    <-chan storageCollection
	current   storageCollection
	smart     storageCollection
}

func startStorageCollection(ctx context.Context, interval time.Duration, sensors bool) <-chan storageCollection {
	results := make(chan storageCollection, 1)
	go func() {
		for ctx.Err() == nil {
			started := time.Now()
			inventory, err := storage.ReadLinux(ctx, sensors)
			result := storageCollection{inventory, started, err}
			select {
			case <-ctx.Done():
				return
			case results <- result:
			}
			timer := time.NewTimer(interval)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
		}
	}()
	return results
}

type storageInput struct {
	inventory storageCollection
	health    storageCollection
	counters  map[string]storage.Counters
	counterAt time.Time
}

func (c *storageCollectors) read(root string) *storageInput {
	if c == nil {
		return nil
	}
	select {
	case c.current = <-c.inventory:
	default:
	}
	select {
	case c.smart = <-c.health:
	default:
	}
	devices := append(slices.Clone(c.current.inventory.Devices), c.current.inventory.Arrays...)
	counters, _ := storage.ReadDiskstats(root, devices)
	return &storageInput{c.current, c.smart, counters, time.Now()}
}

type StorageSample struct {
	TimestampMS         int64    `json:"timestamp_ms"`
	ReadBytesPerSecond  *float64 `json:"read_bytes_per_second"`
	WriteBytesPerSecond *float64 `json:"write_bytes_per_second"`
}

type StorageHistory struct {
	ID          string          `json:"id"`
	TimestampMS int64           `json:"timestamp_ms"`
	Samples     []StorageSample `json:"samples"`
}

type StorageEvent struct {
	TimestampMS int64  `json:"timestamp_ms"`
	Message     string `json:"message"`
}

type StorageActivity struct {
	MonitoringSinceMS int64          `json:"monitoring_since_ms"`
	Events            []StorageEvent `json:"events"`
}

type storageObservation struct {
	id            string
	read, written *float64
}

type storageDeviceState struct {
	device  storage.Device
	sinceMS int64
	counter storage.Counters
	started bool
}

type storageState struct {
	current       storage.Inventory
	active        map[string]storageDeviceState
	lastArrays    []storage.Device
	lastDevices   map[string]string
	lastInventory time.Time
	lastCounterAt time.Time
	activities    map[string]StorageActivity
}

func together(previous, current storage.Device) bool {
	return previous.ID == current.ID && previous.Device == current.Device &&
		previous.Generation == current.Generation && previous.DiskSequence == current.DiskSequence
}

// The sampler lock owns this projection and the shared history ring. The collectors
// publish immutable discovery snapshots without holding the sampler lock.
func (st *storageState) sample(input *storageInput, now time.Time, contiguous bool) []storageObservation {
	if input == nil {
		return nil
	}
	collection := input.inventory
	if collection.err != nil || collection.at.IsZero() || now.Sub(collection.at) > storageInventoryExpiry {
		st.current, st.active = storage.Inventory{}, nil
		st.lastCounterAt = time.Time{}
		return nil
	}
	elapsed := input.counterAt.Sub(st.lastCounterAt)
	contiguous = contiguous && elapsed > 0 && elapsed <= maxSampleDelay
	st.lastCounterAt = input.counterAt
	nowMS := now.UnixMilli()
	view := storage.Inventory{TimestampMS: nowMS, Arrays: []storage.Device{}, Devices: []storage.Device{}}
	active := make(map[string]storageDeviceState)
	points := make([]storageObservation, 0, maxStorageDevices)
	smart := make(map[string]storage.Device)
	if result := input.health; !result.at.IsZero() && result.err == nil && now.Sub(result.at) <= storageHealthExpiry {
		for _, value := range result.inventory.Devices {
			smart[value.ID] = value
		}
	}
	appendDevices := func(dst *[]storage.Device, discovered []storage.Device) {
		for _, device := range discovered {
			if len(active) == maxStorageDevices {
				break
			}
			if _, seen := active[device.ID]; device.ID == "" || seen {
				continue
			}
			if measured, ok := smart[device.ID]; ok && together(measured, device) &&
				measured.SMARTObservedAtMS > device.SMARTObservedAtMS {
				device.Health = measured.Health
				if device.TemperatureC == nil {
					device.TemperatureC = measured.TemperatureC
				}
				device.PowerOnHours = measured.PowerOnHours
				device.WearPercent = measured.WearPercent
				device.CriticalWarning = measured.CriticalWarning
				device.SMARTObservedAtMS = measured.SMARTObservedAtMS
			}
			state := storageDeviceState{device: device, sinceMS: nowMS}
			counter, hasCounters := input.counters[device.Device]
			sequenceMatches := device.DiskSequence == 0 || counter.DiskSequence == 0 || device.DiskSequence == counter.DiskSequence
			if hasCounters && sequenceMatches {
				state.counter, state.started = counter, true
			}
			if previous, known := st.active[device.ID]; known && together(previous.device, device) {
				// A sequence change under an otherwise indistinguishable discovery ID
				// starts a new history series. A missing reading merely adds a gap.
				recreated := previous.started && state.started &&
					(previous.counter.DiskSequence != counter.DiskSequence ||
						previous.counter.Major != counter.Major || previous.counter.Minor != counter.Minor)
				if !recreated {
					state.sinceMS = previous.sinceMS
					if contiguous && previous.started && state.started {
						device.ReadBytesPerSecond, device.WriteBytesPerSecond = storage.Rates(previous.counter, counter, elapsed)
					}
				}
			}
			state.device = device
			active[device.ID] = state
			*dst = append(*dst, device)
			points = append(points, storageObservation{device.ID, device.ReadBytesPerSecond, device.WriteBytesPerSecond})
		}
	}
	appendDevices(&view.Arrays, collection.inventory.Arrays)
	appendDevices(&view.Devices, collection.inventory.Devices)
	if !collection.at.Equal(st.lastInventory) {
		st.observeArrays(view.Arrays, nowMS)
		st.observeDevices(view.Devices, nowMS)
		st.pruneActivity(active, nowMS)
		st.lastInventory = collection.at
	}
	st.current, st.active = view, active
	slices.SortFunc(points, func(a, b storageObservation) int { return cmp.Compare(a.id, b.id) })
	return points
}

func (st *storageState) observeArrays(arrays []storage.Device, nowMS int64) {
	if st.activities == nil {
		st.activities = make(map[string]StorageActivity)
	}
	previous := make(map[string]storage.Device, len(st.lastArrays))
	for _, array := range st.lastArrays {
		previous[array.ID] = array
	}
	for _, array := range arrays {
		old, known := previous[array.ID]
		delete(previous, array.ID)
		if !known {
			st.addEvent(array.ID, nowMS, "Array detected")
			continue
		}
		if old.Health != array.Health && array.Health == "warning" {
			st.addEvent(array.ID, nowMS, "Array degraded")
		}
		if old.State != array.State && array.State != "" {
			st.addEvent(array.ID, nowMS, fmt.Sprintf("Array state changed to %s", array.State))
		}
		if old.SyncAction != array.SyncAction {
			if runningSync(array.SyncAction) {
				st.addEvent(array.ID, nowMS, fmt.Sprintf("Array %s started", array.SyncAction))
			} else if array.SyncAction == "idle" && runningSync(old.SyncAction) {
				if old.SyncAction == "recover" && array.Health == "healthy" && array.ActiveMembers != nil &&
					array.ConfiguredMembers != nil && *array.ActiveMembers == *array.ConfiguredMembers {
					st.addEvent(array.ID, nowMS, "Rebuild ended with all configured members active")
				} else {
					// Seeing idle alone does not prove an operation succeeded.
					st.addEvent(array.ID, nowMS, fmt.Sprintf("Array %s is no longer active", old.SyncAction))
				}
			}
		}
		if runningSync(array.SyncAction) && old.SyncProgressPercent != nil && array.SyncProgressPercent != nil &&
			int(*old.SyncProgressPercent)/10 < int(*array.SyncProgressPercent)/10 {
			st.addEvent(array.ID, nowMS, fmt.Sprintf("Array synchronization reached %.1f%%", *array.SyncProgressPercent))
		}
		st.observeMembers(old, array, nowMS)
	}
	for id := range previous {
		st.addEvent(id, nowMS, "Array no longer detected")
	}
	st.lastArrays = arrays
}

func (st *storageState) observeDevices(devices []storage.Device, nowMS int64) {
	current := make(map[string]string, len(devices))
	for _, device := range devices {
		current[device.ID] = device.Health
		before, known := st.lastDevices[device.ID]
		if !known {
			st.addEvent(device.ID, nowMS, "Device detected")
		} else if before != device.Health {
			st.addEvent(device.ID, nowMS, fmt.Sprintf("Device health reported %s", device.Health))
		}
		delete(st.lastDevices, device.ID)
	}
	for id := range st.lastDevices {
		st.addEvent(id, nowMS, "Device no longer detected")
	}
	st.lastDevices = current
}

func (st *storageState) pruneActivity(active map[string]storageDeviceState, nowMS int64) {
	cutoff := nowMS - historyRetention.Milliseconds()
	for id, activity := range st.activities {
		events := activity.Events
		start := 0
		for start < len(events) && events[start].TimestampMS < cutoff {
			start++
		}
		if start > 0 {
			activity.Events = slices.Clone(events[start:])
			st.activities[id] = activity
		}
	}
	for len(st.activities) > maxStorageActivities {
		var oldest string
		for id, activity := range st.activities {
			if _, visible := active[id]; visible {
				continue
			}
			if oldest == "" || activityTime(activity) < activityTime(st.activities[oldest]) {
				oldest = id
			}
		}
		if oldest == "" {
			break
		}
		delete(st.activities, oldest)
	}
}

func runningSync(action string) bool {
	switch action {
	case "recover", "resync", "reshape", "repair", "check":
		return true
	default:
		return false
	}
}

func activityTime(activity StorageActivity) int64 {
	if len(activity.Events) > 0 {
		return activity.Events[len(activity.Events)-1].TimestampMS
	}
	return activity.MonitoringSinceMS
}

func (st *storageState) addEvent(id string, timestamp int64, message string) {
	activity := st.activities[id]
	if activity.MonitoringSinceMS == 0 {
		activity.MonitoringSinceMS = timestamp
	}
	if len(activity.Events) == maxStorageEvents {
		copy(activity.Events, activity.Events[1:])
		activity.Events = activity.Events[:maxStorageEvents-1]
	}
	activity.Events = append(activity.Events, StorageEvent{timestamp, message})
	st.activities[id] = activity
}

func memberKey(member storage.Member) string {
	if member.Slot != nil && *member.Slot >= 0 {
		return fmt.Sprintf("slot %d", *member.Slot)
	}
	if member.DeviceID != "" {
		return member.DeviceID
	}
	return member.Device
}

func (st *storageState) observeMembers(old, current storage.Device, timestamp int64) {
	previous := make(map[string]storage.Member, len(old.Members))
	for _, member := range old.Members {
		if key := memberKey(member); key != "" {
			previous[key] = member
		}
	}
	for _, member := range current.Members {
		key := memberKey(member)
		if key == "" {
			continue
		}
		before, known := previous[key]
		delete(previous, key)
		switch {
		case member.State == "faulty" && (!known || before.State != member.State):
			st.addEvent(current.ID, timestamp, fmt.Sprintf("Member %s reported faulty", key))
		case known && member.State == "missing" && before.State != member.State:
			st.addEvent(current.ID, timestamp, fmt.Sprintf("Member %s is missing", key))
		case known && member.State == "rebuilding" && before.State != member.State:
			st.addEvent(current.ID, timestamp, fmt.Sprintf("Member %s is rebuilding", key))
		case known && member.DeviceID != "" && before.DeviceID != "" && member.DeviceID != before.DeviceID:
			st.addEvent(current.ID, timestamp, fmt.Sprintf("Member at %s changed", key))
		}
	}
	for key, member := range previous {
		if member.State != "missing" {
			st.addEvent(current.ID, timestamp, fmt.Sprintf("Member %s disconnected", key))
		}
	}
}

func (s *Sampler) CurrentStorage() storage.Inventory {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.storage.current
}

func (s *Sampler) StorageHistory(id string, rangeName string) (StorageHistory, bool) {
	window := rangeDuration(rangeName)
	if window == 0 {
		return StorageHistory{}, false
	}
	s.mu.RLock()
	known, ok := s.storage.active[id]
	if !ok {
		s.mu.RUnlock()
		return StorageHistory{}, false
	}
	end, points := historyWindow(s, window, known.sinceMS, func(point observation) (*float64, *float64) {
		i, ok := slices.BinarySearchFunc(point.storage, id, func(value storageObservation, search string) int {
			return cmp.Compare(value.id, search)
		})
		if !ok {
			return nil, nil
		}
		return point.storage[i].read, point.storage[i].written
	})
	s.mu.RUnlock()
	points = downsample(points)
	samples := make([]StorageSample, len(points))
	for i, point := range points {
		samples[i] = StorageSample{point.timestampMS, copyValue(point.first), copyValue(point.second)}
	}
	return StorageHistory{ID: id, TimestampMS: end, Samples: samples}, true
}

func (s *Sampler) StorageActivity(id string) StorageActivity {
	s.mu.RLock()
	defer s.mu.RUnlock()
	activity := s.storage.activities[id]
	activity.Events = append([]StorageEvent{}, activity.Events...)
	return activity
}
