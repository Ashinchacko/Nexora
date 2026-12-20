//go:build linux

package storage

import (
	"context"
	"encoding/json"
	"io"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type smartJSON struct {
	SmartStatus struct {
		Passed *bool `json:"passed"`
	} `json:"smart_status"`
	Temperature struct {
		Current *float64 `json:"current"`
	} `json:"temperature"`
	PowerOnTime struct {
		Hours *uint64 `json:"hours"`
	} `json:"power_on_time"`
	NVMe struct {
		Warning     *uint64  `json:"critical_warning"`
		Temperature *float64 `json:"temperature"`
		Hours       *uint64  `json:"power_on_hours"`
		Wear        *uint64  `json:"percentage_used"`
	} `json:"nvme_smart_health_information_log"`
}

func readSMART(ctx context.Context, d *Device) {
	if !strings.HasPrefix(d.Path, "/dev/") || filepath.Base(d.Path) != d.Device {
		return
	}
	path := filepath.Join("/sys/class/block", d.Device)
	if power := readTrimmed(path, "device/power/runtime_status"); power == "suspended" || power == "suspending" {
		return
	}
	var args []string
	switch d.Transport {
	case "nvme":
		d.TemperatureC = hwmonTemperature(path)
		args = []string{"-d", "nvme"}
	case "sata", "usb":
		// An explicit SAT transport avoids the autodetection path before the
		// low-power check. Unsupported checks request an early exit too.
		args = []string{"-d", "sat", "-n", "standby,3,5"}
	default:
		// SMART passthrough and standby semantics are not known for this transport.
		return
	}
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "/usr/bin/smartctl", append(args, "-j", "-a", d.Path)...)
	out, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		return
	}
	raw, readErr := io.ReadAll(io.LimitReader(out, 256*1024+1))
	_ = out.Close()
	_ = cmd.Wait() // smartctl uses nonzero status for some valid health observations.
	if readErr != nil || len(raw) > 256*1024 || ctx.Err() != nil {
		return
	}
	applySMART(d, raw)
}

func applySMART(d *Device, raw []byte) {
	var result smartJSON
	if err := json.Unmarshal(raw, &result); err != nil {
		return
	}
	if result.Temperature.Current != nil {
		d.TemperatureC = result.Temperature.Current
	}
	if result.NVMe.Temperature != nil {
		d.TemperatureC = result.NVMe.Temperature
	}
	d.PowerOnHours = result.PowerOnTime.Hours
	if result.NVMe.Hours != nil {
		d.PowerOnHours = result.NVMe.Hours
	}
	d.WearPercent, d.CriticalWarning = result.NVMe.Wear, result.NVMe.Warning
	switch {
	case d.CriticalWarning != nil && *d.CriticalWarning&0x0c != 0:
		d.Health = "failing"
	case d.CriticalWarning != nil && *d.CriticalWarning != 0:
		d.Health = "warning"
	case result.SmartStatus.Passed != nil && !*result.SmartStatus.Passed:
		d.Health = "failing"
	case d.WearPercent != nil && *d.WearPercent >= 100:
		d.Health = "warning"
	case result.SmartStatus.Passed != nil || d.CriticalWarning != nil:
		d.Health = "healthy"
	}
}

func nvmeTemperature(device string) *float64 {
	path := filepath.Join("/sys/class/block", device)
	if power := readTrimmed(path, "device/power/runtime_status"); power == "suspended" || power == "suspending" {
		return nil
	}
	return hwmonTemperature(path)
}

func hwmonTemperature(dir string) *float64 {
	for _, base := range []string{"device/hwmon", "hwmon"} {
		for _, sensor := range childNames(dir, base) {
			value, err := strconv.ParseInt(readTrimmed(dir, filepath.Join(base, sensor, "temp1_input")), 10, 64)
			if err == nil && value >= -273150 && value <= 250000 {
				temp := float64(value) / 1000
				return &temp
			}
		}
	}
	return nil
}
