// Optional local one-shot SMART collector. It accepts no paths, commands or
// network requests. The HTTPS process never opens block devices.
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"nexora/server/internal/cpu"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const outputDir = "/run/nexora-smart"

var disk = regexp.MustCompile(`^(sd[a-z]+|hd[a-z]+|nvme[0-9]+n[0-9]+)$`)

func summary(data []byte) *cpu.StorageHealth {
	var raw struct {
		Smart *struct {
			Passed *bool `json:"passed"`
		} `json:"smart_status"`
		Temperature struct{ Current *float64 } `json:"temperature"`
		Hours       struct{ Hours *int64 }     `json:"power_on_time"`
		NVMe        struct {
			Critical *int     `json:"critical_warning"`
			Wear     *float64 `json:"percentage_used"`
		} `json:"nvme_smart_health_information_log"`
	}
	if json.Unmarshal(data, &raw) != nil {
		return nil
	}
	h := &cpu.StorageHealth{Status: "Unavailable", TemperatureC: raw.Temperature.Current, PowerOnHours: raw.Hours.Hours, WearPercent: raw.NVMe.Wear}
	if h.TemperatureC != nil && (*h.TemperatureC < -50 || *h.TemperatureC > 150) {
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
	if h.Status == "Unavailable" && h.TemperatureC == nil && h.PowerOnHours == nil && h.WearPercent == nil {
		return nil
	}
	return h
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
	if st, err := os.Stat(path); err == nil && time.Since(st.ModTime()) < 10*time.Minute {
		return nil
	}
	args := []string{"-j", "-H", "-A"}
	if strings.HasPrefix(name, "nvme") {
		controller, _, _ := strings.Cut(strings.TrimPrefix(name, "nvme"), "n")
		status, _ := os.ReadFile("/sys/class/nvme/nvme" + controller + "/device/power/runtime_status")
		if strings.TrimSpace(string(status)) != "active" {
			return nil
		}
	} else {
		// Stop if standby or if the bridge cannot safely check power mode.
		args = append(args, "-n", "standby,2,2")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "/usr/bin/smartctl", append(args, "/dev/"+name)...)
	cmd.Env = []string{"LC_ALL=C", "PATH=/usr/bin"}
	data, err := cmd.Output()
	// smartctl uses exit bits 3..7 for health issues. Preserve reported failures.
	if err != nil && (cmd.ProcessState == nil || cmd.ProcessState.ExitCode()&3 != 0) {
		return nil
	}
	h := summary(data)
	if h == nil || seq != sequence(name) {
		return nil
	}
	f, err := os.CreateTemp(outputDir, ".health-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if err = json.NewEncoder(f).Encode(h); err != nil {
		return err
	}
	if err = f.Chown(0, gid); err != nil {
		return err
	}
	if err = f.Chmod(0640); err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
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
	files, _ := filepath.Glob(outputDir + "/*.json")
	for _, path := range files {
		if st, err := os.Lstat(path); err == nil && time.Since(st.ModTime()) > 15*time.Minute {
			os.Remove(path)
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
