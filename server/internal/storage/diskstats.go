package storage

import (
	"bufio"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// Diskstats sectors are always 512 bytes, independent of a device's block size.
const diskstatsSectorBytes = 512

type Counters struct {
	Major, Minor                uint64
	DiskSequence                uint64
	ReadSectors, WrittenSectors uint64
}

func ReadDiskstats(root string, devices []Device) (map[string]Counters, error) {
	file, err := os.Open(filepath.Join(root, "proc", "diskstats"))
	if err != nil {
		return nil, err
	}
	defer file.Close()
	counters, err := parseDiskstats(file)
	if err != nil {
		return nil, err
	}
	known := make(map[string]Counters, len(devices))
	for _, device := range devices {
		name := device.Device
		if name == "" || name == "." || name == ".." || filepath.Base(name) != name || strings.ContainsAny(name, "/\\") {
			continue
		}
		if counter, ok := counters[name]; ok {
			if data, err := os.ReadFile(filepath.Join(root, "sys", "class", "block", name, "diskseq")); err == nil {
				counter.DiskSequence, _ = strconv.ParseUint(strings.TrimSpace(string(data)), 10, 64)
			}
			known[name] = counter
		}
	}
	return known, nil
}

func parseDiskstats(input io.Reader) (map[string]Counters, error) {
	scanner := bufio.NewScanner(input)
	out := make(map[string]Counters)
	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		// Only full Linux diskstats rows (including partition rows on modern kernels)
		// have both sector counters. Short legacy rows must not supply rates.
		if len(fields) < 14 {
			continue
		}
		major, majorErr := strconv.ParseUint(fields[0], 10, 64)
		minor, minorErr := strconv.ParseUint(fields[1], 10, 64)
		read, readErr := strconv.ParseUint(fields[5], 10, 64)
		written, writtenErr := strconv.ParseUint(fields[9], 10, 64)
		if majorErr == nil && minorErr == nil && readErr == nil && writtenErr == nil {
			out[fields[2]] = Counters{Major: major, Minor: minor, ReadSectors: read, WrittenSectors: written}
		}
	}
	return out, scanner.Err()
}

// Rates returns missing values when a device or either of its counters resets.
func Rates(previous, current Counters, elapsed time.Duration) (read, written *float64) {
	if elapsed <= 0 || previous.Major != current.Major || previous.Minor != current.Minor ||
		previous.DiskSequence != current.DiskSequence ||
		previous.ReadSectors > current.ReadSectors || previous.WrittenSectors > current.WrittenSectors {
		return nil, nil
	}
	readRate := float64(current.ReadSectors-previous.ReadSectors) * diskstatsSectorBytes / elapsed.Seconds()
	writeRate := float64(current.WrittenSectors-previous.WrittenSectors) * diskstatsSectorBytes / elapsed.Seconds()
	return &readRate, &writeRate
}
