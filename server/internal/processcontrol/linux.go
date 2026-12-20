package processcontrol

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"

	"golang.org/x/sys/unix"
)

var signals = map[string]unix.Signal{
	"suspend": unix.SIGSTOP, "resume": unix.SIGCONT, "terminate": unix.SIGTERM, "force-terminate": unix.SIGKILL,
}

const workloadDir = "/opt/nexora-workloads"

var workloadName = regexp.MustCompile(`^[a-z][a-z0-9_]{0,39}$`)

type policy struct {
	uid  int
	boot string
	// Canonical cgroup v2 path to reviewed executable inode.
	scopes map[string]os.FileInfo
}

func loadPolicy() (policy, error) {
	uid := os.Getuid()
	boot, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil || len(strings.TrimSpace(string(boot))) != 36 || uid < 1000 || uid == 65534 || uid != os.Geteuid() {
		return policy{}, errors.New("invalid workload account or boot identity")
	}
	p := policy{uid, strings.TrimSpace(string(boot)), make(map[string]os.FileInfo)}
	admissions := filepath.Join(workloadDir, strconv.Itoa(uid))
	for _, path := range []string{"/opt", workloadDir, admissions} {
		if !trusted(path, true) {
			return policy{}, errors.New("untrusted workload directory")
		}
	}
	entries, err := os.ReadDir(admissions)
	if err != nil || len(entries) > 64 {
		return policy{}, errors.New("invalid workload directory")
	}
	for _, entry := range entries {
		name := entry.Name()
		path := filepath.Join(admissions, name)
		if !workloadName.MatchString(name) || !trusted(path, false) {
			return policy{}, errors.New("invalid workload admission")
		}
		info, err := os.Lstat(path)
		if err != nil {
			return policy{}, err
		}
		scope := fmt.Sprintf("/user.slice/user-%d.slice/user@%d.service/app.slice/nexora-workload-%s.scope", uid, uid, name)
		p.scopes[scope] = info
	}
	return p, nil
}

func trusted(path string, dir bool) bool {
	var stat unix.Stat_t
	if unix.Lstat(path, &stat) != nil || stat.Uid != 0 || stat.Mode&0022 != 0 {
		return false
	}
	if dir {
		return stat.Mode&unix.S_IFMT == unix.S_IFDIR
	}
	return stat.Mode&unix.S_IFMT == unix.S_IFREG && stat.Mode&06111 == 0111 && stat.Nlink == 1
}

func sameOwner(status string, uid int) bool {
	if uid == 0 {
		return false
	}
	for _, line := range strings.Split(status, "\n") {
		if !strings.HasPrefix(line, "Uid:") {
			continue
		}
		ids := strings.Fields(line)[1:]
		if len(ids) != 4 {
			return false
		}
		for _, id := range ids {
			if id != strconv.Itoa(uid) {
				return false
			}
		}
		return true
	}
	return false
}

func identity(base string) (uint64, string) {
	data, err := os.ReadFile(base + "/stat")
	if err != nil {
		return 0, ""
	}
	end := strings.LastIndex(string(data), ") ")
	if end < 0 {
		return 0, ""
	}
	// comm may itself contain ')' or newlines.
	rest := string(data[end+2:])
	fields := strings.Fields(rest)
	if len(fields) < 20 {
		return 0, ""
	}
	start, _ := strconv.ParseUint(fields[19], 10, 64)
	return start, fields[0]
}

func (p policy) inspect(pid int) (uint64, string, string) {
	base := "/proc/" + strconv.Itoa(pid)
	start, state := identity(base)
	if start == 0 || state == "Z" || state == "X" || state == "x" {
		return 0, "", "process_changed"
	}
	cg, err := os.ReadFile(base + "/cgroup")
	scope, ok := strings.CutPrefix(strings.TrimSuffix(string(cg), "\n"), "0::")
	allowed := p.scopes[scope]
	if err != nil || !ok || allowed == nil {
		return 0, "", "protected_process"
	}
	status, err := os.ReadFile(base + "/status")
	if err != nil || !sameOwner(string(status), p.uid) || critical(string(status)) {
		return 0, "", "protected_process"
	}
	exe, err := os.Stat(base + "/exe")
	if err != nil || !os.SameFile(allowed, exe) {
		return 0, "", "protected_process"
	}
	switch state {
	case "R", "S", "D", "I", "T":
		return start, state, ""
	default:
		return 0, "", "invalid_state"
	}
}

func signalFailure(err error) string {
	switch {
	case errors.Is(err, unix.ESRCH):
		return "process_changed"
	case errors.Is(err, unix.EPERM), errors.Is(err, unix.EACCES):
		return "permission_denied"
	default:
		return "unavailable"
	}
}

func (p policy) act(req Request) string {
	sig, ok := signals[req.Action]
	if (!ok && req.Action != "check") || req.PID <= 1 || req.PID > 1<<22 || req.PID == os.Getpid() {
		return "protected_process"
	}
	if req.Boot == "" || req.Boot != p.boot || req.Start == 0 {
		return "process_changed"
	}
	fd, err := unix.PidfdOpen(req.PID, 0)
	if err != nil {
		return signalFailure(err)
	}
	defer unix.Close(fd)
	// Open the handle first. A PID reused during procfs inspection leaves the
	// original handle dead, so the final send cannot hit the replacement.
	start, state, why := p.inspect(req.PID)
	if why != "" {
		return why
	}
	if start != req.Start {
		return "process_changed"
	}
	if (req.Action == "resume" && state != "T") || (req.Action == "suspend" && state == "T") {
		return "invalid_state"
	}
	if req.Action == "check" {
		// Polling a pidfd is read-only, including when the target just exited.
		n, err := unix.Poll([]unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN}}, 0)
		if err != nil {
			return "unavailable"
		}
		if n != 0 {
			return "process_changed"
		}
		return "allowed"
	}
	if err := unix.PidfdSendSignal(fd, sig, nil, 0); err != nil {
		return signalFailure(err)
	}
	return "sent"
}

// Defense in depth for a misconfigured admission. User-controlled comm is
// only a reason to refuse. It is never used to grant permission.
func critical(status string) bool {
	for _, line := range strings.Split(status, "\n") {
		key, value, ok := strings.Cut(line, ":")
		if !ok {
			continue
		}
		v := strings.TrimSpace(value)
		switch key {
		case "Name":
			for _, prefix := range []string{"systemd", "kworker", "ksoftirqd", "nexora", "netbird", "ssh", "pacman", "makepkg", "pamac", "yay", "paru", "packagekit", "btrfs", "mkfs", "wipefs", "parted", "fdisk", "sfdisk", "mdadm", "mdmon", "lvm", "pvmove", "cryptsetup", "fsck", "mount", "umount", "zpool", "zfs", "raid", "podman", "conmon"} {
				if strings.HasPrefix(strings.ToLower(v), prefix) {
					return true
				}
			}
		case "CapEff", "CapPrm", "CapAmb", "TracerPid", "Kthread":
			if strings.Trim(v, "0") != "" {
				return true
			}
		}
	}
	return false
}
