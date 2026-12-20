//go:build linux

package storage

import (
	"path/filepath"
	"sort"
	"strconv"
	"strings"
)

func readMD(node *blockNode, nodes map[string]*blockNode) {
	d := node.result
	dir := filepath.Join(node.dir, "md")
	d.Level = readTrimmed(dir, "level")
	d.State = first(readTrimmed(dir, "array_state"), "unknown")
	d.ConfiguredMembers = parseInt(readTrimmed(dir, "raid_disks"))
	degraded := parseInt(readTrimmed(dir, "degraded"))
	d.SyncAction = readTrimmed(dir, "sync_action")
	parts := strings.Fields(readTrimmed(dir, "sync_completed"))
	if len(parts) == 3 && parts[1] == "/" {
		current, total := parseUint(parts[0]), parseUint(parts[2])
		if current != nil && total != nil && *total > 0 && *current <= *total {
			progress := float64(*current) / float64(*total) * 100
			d.SyncProgressPercent = &progress
		}
	}
	if d.ConfiguredMembers != nil && degraded != nil && *degraded <= *d.ConfiguredMembers {
		active := *d.ConfiguredMembers - *degraded
		d.ActiveMembers = &active
		d.Health = "healthy"
		if *degraded > 0 {
			d.Health = "warning"
		}
		if active == 0 {
			d.Health = "failing"
		}
	}
	switch d.State {
	case "clear", "inactive", "suspended", "unknown":
		d.Health = "unknown"
	case "broken":
		d.Health = "failing"
	}
	seenSlots := make(map[int]bool)
	spares, failed := 0, 0
	for _, component := range childNames(dir, ".") {
		if !strings.HasPrefix(component, "dev-") {
			continue
		}
		path := filepath.Join(dir, component)
		name := strings.TrimPrefix(component, "dev-")
		if dest, err := filepath.EvalSymlinks(filepath.Join(path, "block")); err == nil {
			name = filepath.Base(dest)
		}
		member := Member{Device: name, Path: "/dev/" + name, Slot: parseInt(readTrimmed(path, "slot")), State: "unknown"}
		if block := nodes[name]; block != nil {
			member.CapacityBytes = block.size
		}
		flags := "," + strings.ReplaceAll(readTrimmed(path, "state"), " ", "") + ","
		switch {
		case strings.Contains(flags, ",faulty,"):
			member.State = "faulty"
			failed++
		case strings.Contains(flags, ",replacement,") ||
			(strings.Contains(flags, ",spare,") && member.Slot != nil && d.SyncAction == "recover"):
			member.State = "rebuilding"
		case strings.Contains(flags, ",in_sync,"):
			member.State = "active"
		case strings.Contains(flags, ",spare,"):
			member.State = "spare"
			spares++
		}
		for _, parent := range []string{name, directParent(nodes[name])} {
			if block := nodes[parent]; block != nil && block.result != nil {
				disk := block.result
				member.DeviceID, member.Model = disk.ID, disk.Model
				disk.RAIDIDs = appendUnique(disk.RAIDIDs, d.ID)
				break
			}
		}
		if member.Slot != nil {
			seenSlots[*member.Slot] = true
		}
		d.Members = append(d.Members, member)
	}
	if d.ConfiguredMembers != nil && degraded != nil && *degraded > 0 && *d.ConfiguredMembers <= 256 {
		for i := 0; i < *d.ConfiguredMembers; i++ {
			if !seenSlots[i] {
				d.Members = append(d.Members, Member{Slot: &i, State: "missing", Device: "slot " + strconv.Itoa(i)})
			}
		}
	}
	if d.ConfiguredMembers != nil || len(d.Members) > 0 {
		d.SpareMembers, d.FailedMembers = &spares, &failed
	}
	sort.SliceStable(d.Members, func(i, j int) bool {
		a, b := d.Members[i].Slot, d.Members[j].Slot
		if a == nil {
			return false
		}
		if b == nil {
			return true
		}
		return *a < *b
	})
}

func directParent(node *blockNode) string {
	if node != nil {
		return node.parent
	}
	return ""
}

func appendUnique(list []string, value string) []string {
	for _, entry := range list {
		if entry == value {
			return list
		}
	}
	return append(list, value)
}
