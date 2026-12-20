//go:build linux

package storage

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"syscall"
	"time"
)

const healthCacheLimit = 128 * 1024
const healthCacheMaxAge = 20 * time.Minute

type healthReading struct {
	Device          string   `json:"device"`
	Sequence        uint64   `json:"disk_sequence"`
	Health          string   `json:"health"`
	TemperatureC    *float64 `json:"temperature_c"`
	PowerOnHours    *uint64  `json:"power_on_hours"`
	WearPercent     *uint64  `json:"wear_percent"`
	CriticalWarning *uint64  `json:"critical_warning"`
}

type healthCache struct {
	Version     int             `json:"version"`
	TimestampMS int64           `json:"timestamp_ms"`
	Disks       []healthReading `json:"disks"`
}

// WriteHealthCache is used by the separate local health service. It has no
// request input or mount checks. The unit supplies the service's reading group.
func WriteHealthCache(ctx context.Context, path string) error {
	if os.Geteuid() != 0 {
		return errors.New("the health cache helper must run as root")
	}
	nodes, _, err := readNodes("/")
	if err != nil {
		return err
	}
	names := make([]string, 0, len(nodes))
	for name := range nodes {
		names = append(names, name)
	}
	sort.Strings(names)
	snapshot := healthCache{Version: 1, TimestampMS: time.Now().UnixMilli(), Disks: []healthReading{}}
	probeContext, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	for _, name := range names {
		if probeContext.Err() != nil || len(snapshot.Disks) >= 256 {
			break
		}
		d := nodes[name].result
		if d == nil || d.Kind == "volume" || d.Kind == "md" || d.DiskSequence == 0 {
			continue
		}
		readSMART(probeContext, d)
		snapshot.Disks = append(snapshot.Disks, healthReading{
			d.Device, d.DiskSequence, d.Health, d.TemperatureC, d.PowerOnHours, d.WearPercent, d.CriticalWarning,
		})
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	temporary, err := os.CreateTemp(filepath.Dir(path), ".health-*.json")
	if err != nil {
		return err
	}
	defer os.Remove(temporary.Name())
	defer temporary.Close()
	if err := json.NewEncoder(temporary).Encode(snapshot); err != nil {
		return err
	}
	if err := temporary.Chmod(0640); err != nil {
		return err
	}
	if err := temporary.Sync(); err != nil {
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	return os.Rename(temporary.Name(), path)
}

func overlayHealth(devices []Device, path string, now time.Time) map[string]bool {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm() != 0640 || info.Size() > healthCacheLimit {
		return nil
	}
	stat, ok := info.Sys().(*syscall.Stat_t)
	if !ok || stat.Uid != 0 {
		return nil
	}
	file, err := os.Open(path)
	if err != nil {
		return nil
	}
	defer file.Close()
	raw, err := io.ReadAll(io.LimitReader(file, healthCacheLimit+1))
	if err != nil || len(raw) > healthCacheLimit {
		return nil
	}
	var snapshot healthCache
	if json.Unmarshal(raw, &snapshot) != nil {
		return nil
	}
	return mergeHealth(devices, snapshot, now)
}

func mergeHealth(devices []Device, snapshot healthCache, now time.Time) map[string]bool {
	if snapshot.Version != 1 || snapshot.TimestampMS <= 0 || len(snapshot.Disks) > 256 {
		return nil
	}
	if age := now.Sub(time.UnixMilli(snapshot.TimestampMS)); age < 0 || age > healthCacheMaxAge {
		return nil
	}
	disks := make(map[string]healthReading, len(snapshot.Disks))
	for _, entry := range snapshot.Disks {
		disks[entry.Device] = entry
	}
	matched := make(map[string]bool)
	for i := range devices {
		d := &devices[i]
		entry, ok := disks[d.Device]
		if !ok || d.DiskSequence == 0 || entry.Sequence != d.DiskSequence {
			continue
		}
		switch entry.Health {
		case "healthy", "warning", "failing", "unavailable", "unknown":
		default:
			continue
		}
		d.Health, d.TemperatureC, d.PowerOnHours = entry.Health, entry.TemperatureC, entry.PowerOnHours
		d.WearPercent, d.CriticalWarning = entry.WearPercent, entry.CriticalWarning
		d.SMARTObservedAtMS = snapshot.TimestampMS
		matched[d.ID] = true
	}
	return matched
}
