package cpu

import (
	"cmp"
	"math"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
)

type StorageRAID struct {
	UUID            string          `json:"uuid"`
	Level           string          `json:"level"`
	State           string          `json:"state"`
	Health          string          `json:"health"`
	SyncAction      string          `json:"sync_action"`
	Configured      *int            `json:"configured"`
	Active          *int            `json:"active"`
	Failed          *int            `json:"failed"`
	Spares          *int            `json:"spares"`
	ProgressPercent *float64        `json:"progress_percent"`
	Members         []StorageMember `json:"members"`
}

type StorageMember struct {
	IOID          string `json:"io_id"`
	Slot          *int   `json:"slot"`
	DeviceID      string `json:"device_id"`
	Name          string `json:"name"`
	State         string `json:"state"`
	CapacityBytes *int64 `json:"capacity_bytes"`
}

func (r *Reader) readStorageRAID(name string, deviceIDs map[string]string) *StorageRAID {
	dir := filepath.Join(r.root, "sys/class/block", name, "md")
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil
	}
	array := &StorageRAID{
		UUID:       readText(filepath.Join(dir, "uuid")),
		Level:      readText(filepath.Join(dir, "level")),
		State:      readText(filepath.Join(dir, "array_state")),
		SyncAction: readText(filepath.Join(dir, "sync_action")),
		Configured: readRAIDCount(filepath.Join(dir, "raid_disks")),
		Failed:     readRAIDCount(filepath.Join(dir, "degraded")),
		Members:    []StorageMember{},
	}
	if array.Configured == nil || array.Failed == nil || array.Level == "" || array.State == "" {
		supplementMDStatus(array, name, readText(filepath.Join(r.root, "proc/mdstat")))
	}
	if array.Configured != nil && array.Failed != nil && array.State != "inactive" && array.State != "clear" {
		if *array.Failed <= *array.Configured {
			active := *array.Configured - *array.Failed
			array.Active = &active
		} else {
			array.Failed = nil
		}
	}
	if raidSyncActive(array.SyncAction) {
		array.ProgressPercent = parseRAIDProgress(readText(filepath.Join(dir, "sync_completed")))
	}

	spares, knownMemberStates := 0, true
	for _, entry := range entries {
		memberName, ok := strings.CutPrefix(entry.Name(), "dev-")
		if !ok || !validStorageComponent(memberName) {
			continue
		}
		memberDir := filepath.Join(dir, entry.Name())
		state := readText(filepath.Join(memberDir, "state"))
		slot := readRAIDCount(filepath.Join(memberDir, "slot"))
		if state == "" {
			knownMemberStates = false
		} else if slot == nil && slices.Contains(strings.Split(state, ","), "spare") {
			spares++
		}
		memberState := raidMemberState(state, slot, array.SyncAction)
		array.Members = append(array.Members, StorageMember{
			Slot:          slot,
			DeviceID:      deviceIDs[memberName],
			Name:          memberName,
			State:         memberState,
			CapacityBytes: storageMemberSize(filepath.Join(r.root, "sys/class/block", memberName, "size")),
		})
	}
	if knownMemberStates && (len(array.Members) > 0 || array.State == "inactive" || array.State == "clear") {
		array.Spares = &spares
	}
	// Infer absent slots only when the kernel confirms both the configured
	// count and the exact number of missing slots. Never infer ordering by name.
	if knownMemberStates && len(array.Members) > 0 && array.Configured != nil && *array.Configured <= 4096 && array.Failed != nil && *array.Failed > 0 {
		slots := make(map[int]bool)
		for _, m := range array.Members {
			if m.Slot != nil && *m.Slot < *array.Configured {
				slots[*m.Slot] = true
			}
		}
		if *array.Configured-len(slots) == *array.Failed {
			for slot := 0; slot < *array.Configured; slot++ {
				if !slots[slot] {
					array.Members = append(array.Members, StorageMember{Slot: &slot, State: "missing"})
				}
			}
		}
	}
	slices.SortFunc(array.Members, func(a, b StorageMember) int {
		if a.Slot != nil && b.Slot != nil && *a.Slot != *b.Slot {
			return cmp.Compare(*a.Slot, *b.Slot)
		}
		if (a.Slot != nil) != (b.Slot != nil) {
			if a.Slot != nil {
				return -1
			}
			return 1
		}
		return strings.Compare(a.Name, b.Name)
	})
	array.Health = raidHealth(array)
	return array
}

func validStorageComponent(name string) bool {
	return name != "" && name != "." && name != ".." && filepath.Base(name) == name
}

func readRAIDCount(path string) *int {
	value, err := strconv.Atoi(readText(path))
	if err != nil || value < 0 {
		return nil
	}
	return &value
}

func storageMemberSize(path string) *int64 {
	sectors, err := strconv.ParseUint(readText(path), 10, 64)
	if err != nil || sectors > math.MaxInt64/512 {
		return nil
	}
	size := int64(sectors) * 512
	return &size
}

func raidSyncActive(action string) bool {
	switch action {
	case "check", "recover", "repair", "reshape", "resync":
		return true
	default:
		return false
	}
}

func parseRAIDProgress(raw string) *float64 {
	completedText, totalText, ok := strings.Cut(raw, "/")
	if !ok {
		return nil
	}
	completed, completedErr := strconv.ParseUint(strings.TrimSpace(completedText), 10, 64)
	total, totalErr := strconv.ParseUint(strings.TrimSpace(totalText), 10, 64)
	if completedErr != nil || totalErr != nil || total == 0 || completed > total {
		return nil
	}
	percent := 100 * (float64(completed) / float64(total))
	return &percent
}

func raidHealth(array *StorageRAID) string {
	switch array.State {
	case "clear", "inactive", "suspended":
		return "inactive"
	case "broken":
		return "failed"
	}
	for _, m := range array.Members {
		if m.State == "faulty" || m.State == "missing" {
			return "degraded"
		}
	}
	if array.Failed == nil || array.State == "" {
		return "unknown"
	}
	if *array.Failed > 0 {
		return "degraded"
	}
	switch array.State {
	case "active", "clean", "readonly", "read-auto", "active-idle", "write-pending":
		return "healthy"
	}
	return "unknown"
}

func raidMemberState(raw string, slot *int, action string) string {
	flags := strings.Split(raw, ",")
	switch {
	case slices.Contains(flags, "faulty"):
		return "faulty"
	case slices.Contains(flags, "in_sync"):
		return "active"
	case slot != nil && action == "recover" && raw != "":
		return "rebuilding"
	case slices.Contains(flags, "spare") && slot == nil:
		return "spare"
	default:
		return "unknown"
	}
}

// Partition reads are tracked independently from parent drive I/O.
func (r *Reader) refreshStorageRAID(devices []StorageDevice) {
	ids := map[string]string{}
	for _, d := range devices {
		ids[d.Name] = d.ID
		for _, p := range d.Partitions {
			ids[p] = d.ID
		}
	}
	for i, d := range devices {
		if d.Kind != "RAID" {
			continue
		}
		a := r.readStorageRAID(d.Name, ids)
		if a == nil {
			a = &StorageRAID{Health: "unknown", Members: []StorageMember{}}
		}
		for j, m := range a.Members {
			if m.DeviceID == "" {
				continue
			}
			a.Members[j].IOID = m.DeviceID
			if number := readText(filepath.Join(r.root, "sys/class/block", m.Name, "partition")); number != "" {
				a.Members[j].IOID = storageID("md-member:" + d.ID + ":" + m.DeviceID + ":" + number)
			}
		}
		devices[i].RAID = a
	}
}

// mdstat's bracketed component numbers are descriptor numbers, not reliable
// RAID slots. Use only the array-level [configured/active] counts here.
func supplementMDStatus(array *StorageRAID, name, text string) {
	inArray := false
	for line := range strings.Lines(text) {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		if fields[1] == ":" {
			if inArray {
				return
			}
			inArray = fields[0] == name
			if !inArray || len(fields) < 3 {
				continue
			}
			if array.State == "" && (fields[2] == "active" || fields[2] == "inactive") {
				array.State = fields[2]
			}
			if array.Level == "" {
				for _, field := range fields[3:] {
					switch field {
					case "linear", "multipath", "faulty", "raid0", "raid1", "raid4", "raid5", "raid6", "raid10":
						array.Level = field
					}
				}
			}
			continue
		}
		if !inArray || !slices.Contains(fields, "blocks") {
			continue
		}
		for _, field := range fields {
			if !strings.HasPrefix(field, "[") || !strings.HasSuffix(field, "]") {
				continue
			}
			left, right, ok := strings.Cut(field[1:len(field)-1], "/")
			if !ok {
				continue
			}
			configured, e1 := strconv.Atoi(left)
			active, e2 := strconv.Atoi(right)
			if e1 != nil || e2 != nil || configured <= 0 || active < 0 || active > configured {
				continue
			}
			if array.Configured != nil && *array.Configured != configured {
				return
			}
			if array.Configured == nil {
				array.Configured = &configured
			}
			failed := configured - active
			if array.Failed == nil {
				array.Failed = &failed
			}
			return
		}
	}
}
