package processcontrol

import (
	"encoding/json"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func TestRequest(t *testing.T) {
	r := Request{PID: 123, Start: 456, Boot: "86ef3e3b-093f-4150-bf98-4af5fdc8a7ef", Action: "check", ID: "id-1", Administrator: "admin"}
	raw, _ := json.Marshal(r)
	if got, ok := decode(strings.NewReader(string(raw))); !ok || got != r {
		t.Fatal("valid request rejected")
	}
	for _, bad := range []string{string(raw) + "{}", strings.Replace(string(raw), "check", "kill -9", 1), strings.Replace(string(raw), "123", "-1", 1), strings.Replace(string(raw), "}", `,"signal":9}`, 1), strings.Repeat(" ", 2049) + string(raw)} {
		if _, ok := decode(strings.NewReader(bad)); ok {
			t.Fatal("accepted bad request")
		}
	}
}

func TestProtection(t *testing.T) {
	for _, status := range []string{"Uid: 0 0 0 0", "Uid: 1000 1000 0 1000", "Uid: 1000", "Uid: 1001 1001 1001 1001", ""} {
		if sameOwner(status, 1000) || sameOwner(status, 0) {
			t.Fatal(status)
		}
	}
	for _, status := range []string{"Name: systemd", "Name: netbird", "Name: sshd-session", "Name: nexora-server", "Name: pacman", "Name: mdadm", "Name: btrfs", "Name: kworker", "Name: nexora-process", "Kthread: 1", "CapPrm: 000010", "TracerPid: 600"} {
		if !critical(status) {
			t.Fatal(status)
		}
	}
	for _, pid := range []int{-1, 0, 1, os.Getpid(), 1<<22 + 1} {
		if (policy{}).act(Request{PID: pid, Action: "terminate"}) != "protected_process" {
			t.Fatal(pid)
		}
	}
	if signalFailure(unix.EPERM) != "permission_denied" || signalFailure(unix.EACCES) != "permission_denied" || signalFailure(unix.ENOSYS) != "unavailable" {
		t.Fatal("incorrect error mapping")
	}
}

// Only the child we create is targeted. The in-memory admission substitutes
// its existing cgroup and inode without changing any host policy or cgroup.
func disposable(t *testing.T) (*exec.Cmd, policy, Request) {
	t.Helper()
	if os.Getuid() == 0 {
		t.Skip("run as an unprivileged Linux user")
	}
	cmd := exec.Command("sleep", "60")
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if cmd.ProcessState == nil {
			_ = cmd.Process.Kill()
			_ = cmd.Wait()
		}
	})
	pid := cmd.Process.Pid
	base := "/proc/" + strconv.Itoa(pid)
	start, _ := identity(base)
	cg, err := os.ReadFile(base + "/cgroup")
	if err != nil {
		t.Fatal(err)
	}
	scope, ok := strings.CutPrefix(strings.TrimSpace(string(cg)), "0::")
	if !ok {
		t.Skip("requires unified cgroup v2")
	}
	exe, err := os.Stat(base + "/exe")
	if err != nil {
		t.Fatal(err)
	}
	p := policy{os.Getuid(), "test", map[string]os.FileInfo{scope: exe}}
	return cmd, p, Request{PID: pid, Start: start, Boot: p.boot, Action: "check"}
}

func TestDisposableActions(t *testing.T) {
	for _, end := range []string{"terminate", "force-terminate"} {
		t.Run(end, func(t *testing.T) {
			cmd, p, r := disposable(t)
			expect := func(action, result string) {
				t.Helper()
				r.Action = action
				if got := p.act(r); got != result {
					t.Fatalf("%s gave %s, wanted %s", action, got, result)
				}
			}
			expect("check", "allowed")
			expect("resume", "invalid_state")
			wait := func(stopped bool) {
				t.Helper()
				for until := time.Now().Add(2 * time.Second); time.Now().Before(until); {
					start, state := identity("/proc/" + strconv.Itoa(r.PID))
					if start == r.Start && (state == "T") == stopped {
						return
					}
					time.Sleep(5 * time.Millisecond)
				}
				t.Fatal("state transition timed out")
			}
			expect("suspend", "sent")
			wait(true)
			expect("suspend", "invalid_state")
			expect("resume", "sent")
			wait(false)
			expect(end, "sent")
			if err := cmd.Wait(); err == nil {
				t.Fatal("no terminating signal")
			}
			status := cmd.ProcessState.Sys().(syscall.WaitStatus)
			if !status.Signaled() || status.Signal() != signals[end] {
				t.Fatal(status)
			}
			expect(end, "process_changed")
		})
	}
}

func TestDisposableRejections(t *testing.T) {
	_, p, r := disposable(t)
	r.Action = "terminate"
	r.Start++
	if got := p.act(r); got != "process_changed" {
		t.Fatal(got)
	}
	r.Start--
	r.Boot = "different"
	if got := p.act(r); got != "process_changed" {
		t.Fatal(got)
	}
	r.Boot = p.boot
	p.uid++
	if got := p.act(r); got != "protected_process" {
		t.Fatal(got)
	}
	p.uid--
	self, err := os.Stat("/proc/self/exe")
	if err != nil {
		t.Fatal(err)
	}
	for scope := range p.scopes {
		p.scopes[scope] = self
	}
	if got := p.act(r); got != "protected_process" {
		t.Fatal(got)
	}
	p.scopes = nil
	if got := p.act(r); got != "protected_process" {
		t.Fatal(got)
	}
}
