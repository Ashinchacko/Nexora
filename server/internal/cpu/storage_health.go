package cpu

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type StorageHealth struct {
	Status       string   `json:"status"`
	TemperatureC *float64 `json:"temperature_c"`
	PowerOnHours *int64   `json:"power_on_hours"`
	WearPercent  *float64 `json:"wear_percent"`
	Warning      string   `json:"warning"`
}

// The optional local collector publishes only the summary, keyed by kernel
// disk sequence. Never reuse a health result for a replacement at the same path.
func (r *Reader) StorageHealthFor(d StorageDevice) *StorageHealth {
	if d.Name == "" || filepath.Base(d.Name) != d.Name || d.Name == ".." || d.Name == "." {
		return nil
	}
	dir := filepath.Join(r.root, "sys/class/block", d.Name)
	seq, err := strconv.ParseUint(readText(filepath.Join(dir, "diskseq")), 10, 64)
	var health *StorageHealth
	if err == nil && seq > 0 {
		path := filepath.Join(r.root, "run/nexora-smart", strconv.FormatUint(seq, 10)+".json")
		if st, err := os.Stat(path); err == nil && st.Mode().IsRegular() && st.Size() < 4096 {
			if age := time.Since(st.ModTime()); age >= 0 && age < 15*time.Minute {
				var summary StorageHealth
				if data, err := os.ReadFile(path); err == nil && json.Unmarshal(data, &summary) == nil {
					if summary.TemperatureC != nil {
						return &summary
					}
					health = &summary
				}
			}
		}
	}
	// Use only hwmon nodes belonging to this device or its NVMe controller.
	patterns := []string{filepath.Join(dir, "device/hwmon/hwmon*")}
	if strings.HasPrefix(d.Name, "nvme") {
		if controller, _, ok := strings.Cut(strings.TrimPrefix(d.Name, "nvme"), "n"); ok {
			if _, err := strconv.ParseUint(controller, 10, 32); err == nil {
				patterns = append(patterns, filepath.Join(r.root, "sys/class/nvme/nvme"+controller, "hwmon/hwmon*"))
			}
		}
	}
	for _, pattern := range patterns {
		nodes, _ := filepath.Glob(pattern)
		for _, node := range nodes {
			name := readText(filepath.Join(node, "name"))
			if name != "nvme" && name != "drivetemp" {
				continue
			}
			temp, err := strconv.ParseInt(readText(filepath.Join(node, "temp1_input")), 10, 64)
			if err == nil && temp > -50000 && temp < 150000 {
				c := float64(temp) / 1000
				if health == nil {
					health = &StorageHealth{Status: "Unavailable"}
				}
				health.TemperatureC = &c
				return health
			}
		}
	}
	return health
}
