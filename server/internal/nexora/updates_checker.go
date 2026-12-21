package nexora

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"time"
)

const checkerSocket = "/run/nexora-update-checker.sock"

// Only the checker gets the private cache and an outbound network path.
// systemd owns the local listener and limits connections to the API user.
func RunUpdateChecker(ctx context.Context) error {
	if os.Geteuid() == 0 || !filepath.IsAbs(os.Getenv("STATE_DIRECTORY")) ||
		os.Getenv("LISTEN_PID") != strconv.Itoa(os.Getpid()) || os.Getenv("LISTEN_FDS") != "1" {
		return errors.New("update checker requires a non-root systemd socket and state directory")
	}
	file := os.NewFile(3, "update-checker")
	listener, err := net.FileListener(file)
	file.Close()
	if err != nil {
		return err
	}
	defer listener.Close()
	if _, ok := listener.(*net.UnixListener); !ok {
		return errors.New("expected a Unix socket")
	}
	startUpdateChecks(ctx)
	return serveUpdateCache(ctx, listener, &systemUpdateMonitor)
}

func serveUpdateCache(ctx context.Context, listener net.Listener, monitor *archUpdateMonitor) error {
	stop := context.AfterFunc(ctx, func() { listener.Close() })
	defer stop()
	for {
		conn, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		// Local requests only return a snapshot. Collection runs independently.
		_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
		var op [1]byte
		if _, err := io.ReadFull(conn, op[:]); err == nil && (op[0] == 'R' || op[0] == 'C') {
			_ = json.NewEncoder(conn).Encode(monitor.read(ctx, op[0] == 'C'))
		}
		conn.Close()
	}
}

func checkerSnapshot(ctx context.Context, socket string, refresh bool) (archUpdateSnapshot, error) {
	var result archUpdateSnapshot
	dialer := net.Dialer{Timeout: time.Second}
	conn, err := dialer.DialContext(ctx, "unix", socket)
	if err != nil {
		return result, err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
	op := byte('R')
	if refresh {
		op = 'C'
	}
	if _, err := conn.Write([]byte{op}); err != nil {
		return result, err
	}
	data, err := io.ReadAll(io.LimitReader(conn, updateResultLimit+1))
	if err != nil || len(data) > updateResultLimit || json.Unmarshal(data, &result) != nil {
		return archUpdateSnapshot{}, errors.New("invalid update checker reply")
	}
	switch result.Status {
	case "available", "current", "checking", "failed", "repository_unavailable":
	default:
		return archUpdateSnapshot{}, errors.New("invalid update checker status")
	}
	if result.CheckedAt != nil && (result.Available == nil || *result.Available != len(result.Packages)) {
		return archUpdateSnapshot{}, errors.New("invalid package count")
	}
	return result, nil
}
