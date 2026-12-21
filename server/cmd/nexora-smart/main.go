// Optional local one-shot SMART collector. It accepts no paths, commands or
// network requests. The HTTPS process never opens block devices.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"nexora/server/internal/cpu"
	"os"
	"os/exec"
	"os/user"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const outputDir = "/run/nexora-smart"
const collectionInterval = 8 * time.Minute

var disk = regexp.MustCompile(`^(sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+)$`)

func summary(data []byte) *cpu.StorageHealth {
	var raw struct {
		Smart *struct {
			Passed *bool `json:"passed"`
		} `json:"smart_status"`
		Support struct {
			Available *bool `json:"available"`
		} `json:"smart_support"`
		Temperature struct{ Current *float64 } `json:"temperature"`
		Hours       struct{ Hours *int64 }     `json:"power_on_time"`
		NVMe        struct {
			Critical    *int     `json:"critical_warning"`
			Wear        *float64 `json:"percentage_used"`
			Temperature *float64 `json:"temperature"`
		} `json:"nvme_smart_health_information_log"`
	}
	if json.Unmarshal(data, &raw) != nil {
		return nil
	}
	h := &cpu.StorageHealth{Status: "Unavailable", TemperatureC: raw.Temperature.Current, PowerOnHours: raw.Hours.Hours, WearPercent: raw.NVMe.Wear}
	if h.TemperatureC == nil {
		h.TemperatureC = raw.NVMe.Temperature
	}
	if h.TemperatureC != nil && (*h.TemperatureC == 0 || *h.TemperatureC <= -50 || *h.TemperatureC >= 150) {
		h.TemperatureC = nil
	}
	if h.PowerOnHours != nil && *h.PowerOnHours < 0 {
		h.PowerOnHours = nil
	}
	if h.WearPercent != nil && (*h.WearPercent < 0 || *h.WearPercent > 255) {
		h.WearPercent = nil
	}
	if raw.Smart != nil && raw.Smart.Passed != nil {
		if *raw.Smart.Passed {
			h.Status = "Healthy"
		} else {
			h.Status = "Failing"
		}
	} else if raw.Support.Available != nil && !*raw.Support.Available {
		h.Reason = "unsupported"
	}
	if h.WearPercent != nil && *h.WearPercent >= 100 {
		h.Warning = "Rated endurance reached"
	}
	if bits := raw.NVMe.Critical; bits != nil && *bits != 0 {
		h.Warning = fmt.Sprintf("NVMe critical warning 0x%x", *bits)
	}
	if h.Warning != "" && h.Status != "Failing" {
		h.Status = "Warning"
	}
	if h.Status == "Unavailable" && h.Reason == "" && h.TemperatureC == nil && h.PowerOnHours == nil && h.WearPercent == nil {
		return nil
	}
	return h
}

const standbyExitCode = 98
const unsupportedPowerCheckExitCode = 99

func classifyHealth(data []byte, exitCode int, err error) *cpu.StorageHealth {
	reason := "collection_failed"
	switch {
	case exitCode == standbyExitCode:
		reason = "sleeping"
	case exitCode == unsupportedPowerCheckExitCode:
		reason = "unsupported"
	case errors.Is(err, os.ErrPermission):
		reason = "permission_denied"
	case err == nil || (exitCode >= 0 && exitCode&3 == 0):
		// Exit bits 3 through 7 describe device health. Keep the reported failure.
		if health := summary(data); health != nil {
			return health
		}
	case exitCode < 0:
		return &cpu.StorageHealth{Status: "Unavailable", Reason: reason}
	}
	if reason == "collection_failed" {
		if health := summary(data); health != nil && health.Reason == "unsupported" {
			return health
		}
	}
	var report struct {
		Smartctl struct {
			Messages []struct{ String string }
		}
	}
	if reason == "collection_failed" && json.Unmarshal(data, &report) == nil {
		for _, message := range report.Smartctl.Messages {
			value := strings.ToLower(message.String)
			switch {
			case strings.Contains(value, "permission denied"), strings.Contains(value, "operation not permitted"):
				return &cpu.StorageHealth{Status: "Unavailable", Reason: "permission_denied"}
			case strings.Contains(value, "not supported"), strings.Contains(value, "unavailable - device lacks smart"):
				reason = "unsupported"
			}
		}
	}
	return &cpu.StorageHealth{Status: "Unavailable", Reason: reason}
}

func sequence(name string) string {
	b, _ := os.ReadFile("/sys/class/block/" + name + "/diskseq")
	n, err := strconv.ParseUint(strings.TrimSpace(string(b)), 10, 64)
	if err != nil || n == 0 {
		return ""
	}
	return strconv.FormatUint(n, 10)
}

func collect(name string, gid int) error {
	seq := sequence(name)
	if seq == "" {
		return nil
	}
	path := outputDir + "/" + seq + ".json"
	if st, err := os.Stat(path); err == nil && time.Since(st.ModTime()) < collectionInterval {
		if p, err := os.Stat(evidenceDir + "/" + seq + ".json"); err == nil && time.Since(p.ModTime()) < collectionInterval {
			return nil
		}
	}
	args := []string{"-j", "-H", "-A", "-l", "selftest"}
	var evidenceData []byte
	var h *cpu.StorageHealth
	if strings.HasPrefix(name, "nvme") {
		controller, _, _ := strings.Cut(strings.TrimPrefix(name, "nvme"), "n")
		status, _ := os.ReadFile("/sys/class/nvme/nvme" + controller + "/device/power/runtime_status")
		switch strings.TrimSpace(string(status)) {
		case "active":
		case "suspended", "suspending":
			h = &cpu.StorageHealth{Status: "Unavailable", Reason: "sleeping"}
		default:
			h = &cpu.StorageHealth{Status: "Unavailable", Reason: "collection_failed"}
		}
	} else {
		// Stop if standby or if the bridge cannot safely check power mode.
		args = append(args, "-n", fmt.Sprintf("standby,%d,%d", standbyExitCode, unsupportedPowerCheckExitCode))
	}
	if h == nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, "/usr/bin/smartctl", append(args, "/dev/"+name)...)
		cmd.Env = []string{"LC_ALL=C", "PATH=/usr/bin"}
		data, err := cmd.Output()
		exitCode := -1
		if cmd.ProcessState != nil {
			exitCode = cmd.ProcessState.ExitCode()
		}
		h = classifyHealth(data, exitCode, err)
		// Failed commands and unavailable reads are not authoritative for risk.
		if err == nil || (exitCode >= 0 && exitCode&3 == 0 && exitCode != unsupportedPowerCheckExitCode) {
			evidenceData = data
		}
	}
	if seq != sequence(name) {
		return nil
	}
	evidence := makeEvidence(name, seq, h, evidenceData, udevProperties(name), time.Now())
	if seq != sequence(name) {
		return nil
	}
	if err := writeReport(outputDir, seq, h, gid, 0640); err != nil {
		return err
	}
	return writeReport(evidenceDir, seq, evidence, 0, 0600)
}

func run() error {
	if len(os.Args) != 1 || os.Geteuid() != 0 {
		return fmt.Errorf("local administrator required, no arguments accepted")
	}
	group, err := user.LookupGroup("nexora")
	if err != nil {
		return err
	}
	gid, err := strconv.Atoi(group.Gid)
	if err != nil {
		return err
	}
	if _, err = os.Stat("/usr/bin/smartctl"); err != nil {
		return err
	}
	if err = os.Mkdir(outputDir, 0700); err != nil && !os.IsExist(err) {
		return err
	}
	st, err := os.Lstat(outputDir)
	if err != nil || !st.IsDir() || st.Sys().(*syscall.Stat_t).Uid != 0 || st.Mode().Perm()&0022 != 0 {
		return fmt.Errorf("unsafe cache directory")
	}
	if err = os.Chown(outputDir, 0, gid); err != nil {
		return err
	}
	if err = os.Chmod(outputDir, 0750); err != nil {
		return err
	}
	if err := verifyEvidenceDirectory(); err != nil {
		return err
	}
	entries, err := os.ReadDir("/sys/class/block")
	if err != nil {
		return err
	}
	for _, e := range entries {
		if disk.MatchString(e.Name()) {
			if err := collect(e.Name(), gid); err != nil {
				return err
			}
		}
	}
	for _, dir := range []string{outputDir, evidenceDir} {
		files, _ := os.ReadDir(dir)
		for _, entry := range files {
			if !strings.HasSuffix(entry.Name(), ".json") {
				continue
			}
			if info, err := entry.Info(); err == nil && time.Since(info.ModTime()) > 15*time.Minute {
				os.Remove(dir + "/" + entry.Name())
			}
		}
	}
	return nil
}
func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
