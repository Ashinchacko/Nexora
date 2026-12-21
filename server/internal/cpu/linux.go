package cpu

import (
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

// Reading contains one observation of the Linux CPU counters and optional attributes.
// Counters are ordered user, nice, system, idle, iowait, irq, softirq, and steal.
type Reading struct {
	Total         [8]uint64
	CPUs          map[int][8]uint64
	Model         string
	PhysicalCores *int
	BaseMHz       *float64
	CurrentMHz    *float64
	Load          [3]*float64
	Temperatures  map[string]float64
}

// Reader reads procfs and sysfs directly, without elevated permissions.
type Reader struct {
	root string
}

// NewReader takes the filesystem root containing proc and sys.
func NewReader(root string) *Reader {
	return &Reader{root: root}
}

func (r *Reader) Read() (Reading, error) {
	data, err := os.ReadFile(filepath.Join(r.root, "proc/stat"))
	if err != nil {
		return Reading{}, fmt.Errorf("read CPU counters: %w", err)
	}
	reading, err := parseCPUStat(string(data))
	if err != nil {
		return Reading{}, err
	}
	reading.Model = cpuModel(readText(filepath.Join(r.root, "proc/cpuinfo")))
	reading.Load = cpuLoad(readText(filepath.Join(r.root, "proc/loadavg")))
	reading.PhysicalCores, reading.BaseMHz, reading.CurrentMHz = r.readCPUAttributes(reading.CPUs)
	reading.Temperatures = r.readCPUTemperatures()
	return reading, nil
}

func parseCPUStat(data string) (Reading, error) {
	reading := Reading{CPUs: make(map[int][8]uint64)}
	foundTotal := false
	for line := range strings.Lines(data) {
		if !strings.HasPrefix(strings.TrimSpace(line), "cpu") {
			continue
		}
		fields := strings.Fields(line)
		var counters [8]uint64
		if len(fields) < 1+len(counters) {
			continue
		}
		valid := true
		// The trailing guest counters are also included in user and nice.
		for i := range counters {
			value, err := strconv.ParseUint(fields[i+1], 10, 64)
			if err != nil {
				valid = false
				break
			}
			counters[i] = value
		}
		if !valid {
			continue
		}
		if fields[0] == "cpu" {
			reading.Total = counters
			foundTotal = true
		} else if id, ok := numberedCPUName(fields[0], "cpu"); ok {
			reading.CPUs[id] = counters
		}
	}
	if !foundTotal {
		return Reading{}, errors.New("aggregate CPU counters are unavailable")
	}
	return reading, nil
}

func (r *Reader) readCPUAttributes(cpus map[int][8]uint64) (*int, *float64, *float64) {
	type core struct{ pkg, id int }
	physical := make(map[core]struct{})
	completeTopology := len(cpus) != 0
	var base, currentSum float64
	var baseConflict bool
	var currentCount int
	dir := filepath.Join(r.root, "sys/devices/system/cpu")
	for id := range cpus {
		cpuDir := filepath.Join(dir, "cpu"+strconv.Itoa(id))
		pkg, pkgOK := numberedCPUName(readText(filepath.Join(cpuDir, "topology/physical_package_id")), "")
		coreID, coreOK := numberedCPUName(readText(filepath.Join(cpuDir, "topology/core_id")), "")
		if pkgOK && coreOK {
			physical[core{pkg, coreID}] = struct{}{}
		} else {
			completeTopology = false
		}

		freqDir := filepath.Join(cpuDir, "cpufreq")
		if mhz := readMHz(filepath.Join(freqDir, "base_frequency")); mhz > 0 {
			baseConflict = baseConflict || (base > 0 && mhz != base)
			base = mhz
		}
		mhz := readMHz(filepath.Join(freqDir, "cpuinfo_cur_freq"))
		if mhz == 0 {
			mhz = readMHz(filepath.Join(freqDir, "scaling_cur_freq"))
		}
		if mhz > 0 {
			currentSum += mhz
			currentCount++
		}
	}
	var physicalCores *int
	var baseMHz, currentMHz *float64
	if completeTopology {
		count := len(physical)
		physicalCores = &count
	}
	if base > 0 && !baseConflict {
		baseMHz = &base
	}
	if currentCount > 0 {
		mean := currentSum / float64(currentCount)
		currentMHz = &mean
	}
	return physicalCores, baseMHz, currentMHz
}

func cpuModel(data string) string {
	fields := make(map[string]string)
	for line := range strings.Lines(data) {
		key, value, ok := strings.Cut(line, ":")
		if !ok {
			continue
		}
		key, value = strings.ToLower(strings.TrimSpace(key)), strings.TrimSpace(value)
		switch key {
		case "model name", "cpu", "processor", "hardware", "cpu implementer", "cpu part":
			// A processor index (used by x86 and ARM64) is not a model name.
			if _, err := strconv.Atoi(value); err == nil && key == "processor" {
				continue
			}
			if fields[key] == "" {
				fields[key] = value
			}
		}
	}
	for _, key := range []string{"model name", "cpu", "processor"} {
		if model := fields[key]; model != "" {
			return strings.Join(strings.Fields(model), " ")
		}
	}
	implementer, implementerErr := strconv.ParseUint(fields["cpu implementer"], 0, 16)
	part, partErr := strconv.ParseUint(fields["cpu part"], 0, 16)
	if implementerErr == nil && partErr == nil {
		return fmt.Sprintf("ARM CPU (implementer %#x, part %#x)", implementer, part)
	}
	return fields["hardware"]
}

func cpuLoad(data string) [3]*float64 {
	var load [3]*float64
	for i, token := range strings.Fields(data) {
		if i == len(load) {
			break
		}
		value, err := strconv.ParseFloat(token, 64)
		if err == nil && value >= 0 && !math.IsInf(value, 0) {
			load[i] = &value
		}
	}
	return load
}

type cpuTemperature struct {
	label  string
	source string
	value  float64
}

var cpuThermalType = regexp.MustCompile(`^cpu([0-9]+|-(big|little|mid)[0-9]*)?(-(therm|thermal|temp|temperature)[0-9]*)?$`)

func (r *Reader) readCPUTemperatures() map[string]float64 {
	var sensors []cpuTemperature
	hwmon := filepath.Join(r.root, "sys/class/hwmon")
	entries, _ := os.ReadDir(hwmon)
	for _, entry := range entries {
		if _, ok := numberedCPUName(entry.Name(), "hwmon"); !ok {
			continue
		}
		dir := filepath.Join(hwmon, entry.Name())
		switch readText(filepath.Join(dir, "name")) {
		case "coretemp":
			sensors = append(sensors, intelTemperatures(dir)...)
		case "k10temp":
			// The k10temp ABI assigns Tdie to temp2 and Tctl to temp1.
			// Tctl may include a fan-control offset.
			if value, ok := readCelsius(filepath.Join(dir, "temp2_input")); ok {
				sensors = append(sensors, cpuTemperature{"Tdie", entry.Name(), value})
			} else if value, ok := readCelsius(filepath.Join(dir, "temp1_input")); ok {
				sensors = append(sensors, cpuTemperature{"Tctl", entry.Name(), value})
			}
		}
	}
	hasPackage := false
	for _, sensor := range sensors {
		if cpuTemperatureSource(sensor.label) == "package" {
			hasPackage = true
			break
		}
	}
	if !hasPackage {
		thermal := filepath.Join(r.root, "sys/class/thermal")
		entries, _ := os.ReadDir(thermal)
		for _, entry := range entries {
			if _, ok := numberedCPUName(entry.Name(), "thermal_zone"); !ok {
				continue
			}
			dir := filepath.Join(thermal, entry.Name())
			label := readText(filepath.Join(dir, "type"))
			kind := strings.ReplaceAll(strings.ToLower(label), "_", "-")
			if kind != "x86-pkg-temp" && !cpuThermalType.MatchString(kind) {
				continue
			}
			if value, ok := readCelsius(filepath.Join(dir, "temp")); ok {
				sensors = append(sensors, cpuTemperature{label, entry.Name(), value})
			}
		}
	}

	counts := make(map[string]int)
	for _, sensor := range sensors {
		counts[sensor.label]++
	}
	temperatures := make(map[string]float64, len(sensors))
	for _, sensor := range sensors {
		label := sensor.label
		if counts[label] > 1 {
			label += " (" + sensor.source + ")"
		}
		temperatures[label] = sensor.value
	}
	return temperatures
}

func intelTemperatures(dir string) []cpuTemperature {
	var sensors []cpuTemperature
	entries, _ := os.ReadDir(dir)
	for _, entry := range entries {
		base, hasSuffix := strings.CutSuffix(entry.Name(), "_label")
		if _, ok := numberedCPUName(base, "temp"); !hasSuffix || !ok {
			continue
		}
		label := readText(filepath.Join(dir, entry.Name()))
		_, packageLabel := numberedCPUName(label, "Package id ")
		_, coreLabel := numberedCPUName(label, "Core ")
		if !packageLabel && !coreLabel {
			continue
		}
		if value, ok := readCelsius(filepath.Join(dir, base+"_input")); ok {
			sensors = append(sensors, cpuTemperature{label, filepath.Base(dir), value})
		}
	}
	return sensors
}

func numberedCPUName(name, prefix string) (int, bool) {
	value, ok := strings.CutPrefix(name, prefix)
	if !ok {
		return 0, false
	}
	id, err := strconv.ParseUint(value, 10, strconv.IntSize-1)
	return int(id), err == nil
}

func readText(path string) string {
	data, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(data))
}

func readMHz(path string) float64 {
	khz, err := strconv.ParseUint(readText(path), 10, 64)
	if err != nil {
		return 0
	}
	return float64(khz) / 1000
}

func readCelsius(path string) (float64, bool) {
	millidegrees, err := strconv.ParseInt(readText(path), 10, 64)
	if err != nil || millidegrees == 0 || millidegrees < -100_000 || millidegrees > 200_000 {
		return 0, false
	}
	return float64(millidegrees) / 1000, true
}
