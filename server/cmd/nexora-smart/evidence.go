package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unicode"

	"nexora/server/internal/cpu"
)

const evidenceDir = outputDir + "/evidence"

var deviceNumber = regexp.MustCompile(`^[0-9]+:[0-9]+$`)

// driveEvidence is consumed locally by Drive Protection. The inventory API keeps
// reading the existing StorageHealth report independently.
type driveEvidence struct {
	Name            string            `json:"name"`
	DiskSeq         string            `json:"diskseq"`
	Identity        string            `json:"identity,omitempty"`
	InventorySerial string            `json:"inventory_serial,omitempty"`
	Model           string            `json:"model,omitempty"`
	Status          string            `json:"status"`
	Reason          string            `json:"reason,omitempty"`
	Temperature     *float64          `json:"temperature_celsius,omitempty"`
	SampledAt       int64             `json:"sampled_at"`
	Counters        map[string]uint64 `json:"counters,omitempty"`
	FailingSelfTest *bool             `json:"failing_self_test,omitempty"`
	NVMeCritical    *uint8            `json:"nvme_critical,omitempty"`
	Spare           *uint8            `json:"spare,omitempty"`
	SpareThreshold  *uint8            `json:"spare_threshold,omitempty"`
	Wear            *float64          `json:"wear,omitempty"`
}

func stableIdentity(model, wwn, serial string) string {
	clean := func(value string) string {
		value = strings.TrimSpace(strings.ToLower(value))
		nonzero := strings.TrimPrefix(strings.TrimPrefix(value, "naa."), "0x")
		if value == "" || len(value) > 256 || strings.Trim(nonzero, "0- ") == "" ||
			value == "unknown" || value == "none" || value == "n/a" || value == "default string" ||
			strings.ContainsFunc(value, unicode.IsControl) {
			return ""
		}
		return value
	}
	model = clean(model)
	if model == "" {
		return ""
	}
	kind, key := "wwn", clean(wwn)
	if key == "" {
		kind, key = "serial", clean(serial)
	}
	if key == "" {
		return ""
	}
	sum := sha256.Sum256([]byte(kind + "\x00" + key + "\x00" + model))
	return hex.EncodeToString(sum[:])
}

func udevProperties(name string) map[string]string {
	props := make(map[string]string)
	dev, err := os.ReadFile(filepath.Join("/sys/class/block", name, "dev"))
	number := strings.TrimSpace(string(dev))
	if err != nil || !deviceNumber.MatchString(number) {
		return props
	}
	body, err := os.ReadFile("/run/udev/data/b" + number)
	if err != nil || len(body) > 64*1024 {
		return props
	}
	for _, line := range strings.Split(string(body), "\n") {
		field, value, ok := strings.Cut(strings.TrimPrefix(line, "E:"), "=")
		if ok && (field == "ID_WWN" || field == "ID_SERIAL_SHORT" || field == "ID_MODEL") {
			props[field] = strings.TrimSpace(value)
		}
	}
	return props
}

func makeEvidence(name, seq string, h *cpu.StorageHealth, data []byte, props map[string]string, now time.Time) driveEvidence {
	e := driveEvidence{Name: name, DiskSeq: seq, Status: h.Status, Reason: h.Reason,
		Temperature: h.TemperatureC, SampledAt: now.Unix(), Wear: h.WearPercent}
	var raw struct {
		Model  string `json:"model_name"`
		Serial string `json:"serial_number"`
		ATA    struct {
			Table []struct {
				ID   int                     `json:"id"`
				Name string                  `json:"name"`
				Raw  struct{ Value *uint64 } `json:"raw"`
			}
		} `json:"ata_smart_attributes"`
		SelfTest struct {
			Standard struct {
				Table []struct {
					Status struct{ Value *uint8 } `json:"status"`
				}
			}
		} `json:"ata_smart_self_test_log"`
		NVMe struct {
			Critical  *uint8  `json:"critical_warning"`
			Spare     *uint8  `json:"available_spare"`
			Threshold *uint8  `json:"available_spare_threshold"`
			Media     *uint64 `json:"media_errors"`
		} `json:"nvme_smart_health_information_log"`
	}
	// Keep identity consistent when SMART is unavailable or a drive is in standby.
	e.Model = strings.ReplaceAll(props["ID_MODEL"], "_", " ")
	e.Identity = stableIdentity(props["ID_MODEL"], props["ID_WWN"], props["ID_SERIAL_SHORT"])
	if serial := strings.ToLower(strings.TrimSpace(props["ID_SERIAL_SHORT"])); serial != "" && e.Identity != "" {
		sum := sha256.Sum256([]byte(serial))
		e.InventorySerial = hex.EncodeToString(sum[:])
	}
	if json.Unmarshal(data, &raw) != nil || h.Reason != "" {
		return e
	}
	if e.Model == "" {
		e.Model = strings.TrimSpace(strings.Map(func(r rune) rune {
			if unicode.IsControl(r) {
				return -1
			}
			return r
		}, raw.Model))
	}
	if e.Identity == "" {
		e.Identity = stableIdentity(raw.Model, "", raw.Serial)
	}
	if len(e.Model) > 128 {
		e.Model = ""
	}
	e.Counters = make(map[string]uint64)
	for _, row := range raw.ATA.Table {
		if row.Raw.Value == nil {
			continue
		}
		var metric string
		switch {
		case row.ID == 5 && row.Name == "Reallocated_Sector_Ct":
			metric = "reallocated"
		case row.ID == 197 && row.Name == "Current_Pending_Sector":
			metric = "pending"
		case row.ID == 198 && row.Name == "Offline_Uncorrectable":
			metric = "uncorrectable"
		case row.ID == 199 && row.Name == "UDMA_CRC_Error_Count":
			metric = "crc"
		}
		// Some ATA vendors pack additional counters into the raw value.
		if metric != "" && *row.Raw.Value <= 0xffffffff {
			e.Counters[metric] = *row.Raw.Value
		}
	}
	if entries := raw.SelfTest.Standard.Table; len(entries) > 0 && entries[0].Status.Value != nil {
		// The high nibble is the ATA test result. Only a completed result or
		// explicit test failure is usable; interrupted tests are inconclusive.
		switch *entries[0].Status.Value >> 4 {
		case 0:
			passed := false
			e.FailingSelfTest = &passed
		case 5, 6, 7, 8:
			failed := true
			e.FailingSelfTest = &failed
		}
	}
	e.NVMeCritical = raw.NVMe.Critical
	if raw.NVMe.Spare != nil && *raw.NVMe.Spare <= 100 {
		e.Spare = raw.NVMe.Spare
	}
	if raw.NVMe.Threshold != nil && *raw.NVMe.Threshold <= 100 {
		e.SpareThreshold = raw.NVMe.Threshold
	}
	if raw.NVMe.Media != nil {
		e.Counters["media_errors"] = *raw.NVMe.Media
	}
	return e
}

func writeReport(dir, seq string, value any, gid int, mode os.FileMode) error {
	f, err := os.CreateTemp(dir, ".health-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if err = json.NewEncoder(f).Encode(value); err != nil {
		return err
	}
	if err = f.Chown(0, gid); err != nil {
		return err
	}
	if err = f.Chmod(mode); err != nil {
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	return os.Rename(f.Name(), filepath.Join(dir, seq+".json"))
}

func verifyEvidenceDirectory() error {
	if err := os.Mkdir(evidenceDir, 0700); err != nil && !os.IsExist(err) {
		return err
	}
	info, err := os.Lstat(evidenceDir)
	if err != nil {
		return err
	}
	if !info.IsDir() || info.Mode().Perm() != 0700 || info.Sys().(*syscall.Stat_t).Uid != 0 {
		return fmt.Errorf("unsafe SMART evidence directory")
	}
	return nil
}
