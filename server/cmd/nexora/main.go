package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"nexora/server/internal/cpu"
	"nexora/server/internal/files"
	"nexora/server/internal/nexora"
	"nexora/server/internal/podman"
)

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	mode := flag.String("mode", "serve", "serve, check, monitor, monitor-status, update-checker, admin-status, provision-admin, podman-broker or podman-policy-check")
	configPath := flag.String("config", "/etc/nexora/config.json", "server configuration path")
	dbPath := flag.String("db", "/var/lib/nexora-data/nexora.db", "administrator and session database")
	historyPath := flag.String("history-db", "", "local monitoring database (defaults beside the administrator database)")
	tlsDir := flag.String("tls-dir", os.Getenv("CREDENTIALS_DIRECTORY"), "directory with HTTPS credentials")
	fileRootsPath := flag.String("file-roots", "", "authorized Files roots JSON (defaults to an optional files.json credential)")
	podmanPolicyCheck := flag.String("podman-config", podman.PolicyPath, "policy candidate path for podman-policy-check")
	username := flag.String("username", "", "administrator username for an invitation")
	accountID := flag.Int64("account-id", 0, "administrator or invitation ID")
	flag.Parse()
	if *historyPath == "" {
		*historyPath = filepath.Join(filepath.Dir(*dbPath), "monitoring.sqlite")
	}
	switch *mode {
	case "podman-policy-check":
		_, err := podman.OpenPolicy(*podmanPolicyCheck)
		return err
	case "podman-broker":
		return runPodmanBroker()
	case "monitor", "monitor-status":
		if os.Geteuid() == 0 {
			return errors.New("monitoring requires an unprivileged service account")
		}
		syscall.Umask(0077)
		history, err := cpu.OpenHistoryStore(*historyPath)
		if err != nil {
			return fmt.Errorf("open monitoring history: %w", err)
		}
		defer history.Close()
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		if *mode == "monitor-status" {
			return printMonitorStatus(ctx, history)
		}
		history.Collect(ctx, cpu.NewReader("/"), "", func(err error) {
			log.Printf("Monitoring storage: %v", err)
		})
		return nil
	case "update-checker":
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		return nexora.RunUpdateChecker(ctx)
	case "check", "serve":
		config, err := nexora.ReadConfig(*configPath)
		if err != nil {
			return err
		}
		if err = config.CheckInterface(); err != nil {
			return err
		}
		var roots []files.RootConfig
		if *fileRootsPath != "" || *tlsDir != "" {
			policy := *fileRootsPath
			if policy == "" {
				policy = filepath.Join(*tlsDir, "files.json")
			}
			roots, err = nexora.ReadFileRoots(policy, *fileRootsPath == "")
			if err != nil {
				return err
			}
		}
		sampler := cpu.NewSnapshotSampler(cpu.NewReader("/"), config.Interface)
		fileService, err := files.New(roots, func() []cpu.StorageDevice {
			return sampler.CurrentStorage().Devices
		})
		if err != nil {
			return fmt.Errorf("configure file roots: %w", err)
		}
		pair, ca, err := nexora.LoadTLS(*tlsDir, config.Address)
		if err != nil || *mode == "check" {
			return err
		}
		store, err := nexora.OpenStore(*dbPath)
		if err != nil {
			return err
		}
		defer store.Close()
		if exists, err := store.HasAdmin(); err != nil || !exists {
			return errors.New("provision the initial administrator before starting the server")
		}
		history, err := cpu.OpenHistoryStore(*historyPath)
		if err != nil {
			log.Printf("Monitoring history unavailable: %v", err)
		} else {
			defer history.Close()
		}
		address := net.JoinHostPort(config.Address, "8443")
		apps := nexora.NewAppsAPI(podman.SocketClient{}, filepath.Join(filepath.Dir(*dbPath), "podman-jobs.json"))
		server := nexora.HTTPServer(address, pair, nexora.HandlerWithMonitoring(store, ca, config.Name, sampler, history, apps, fileService))
		listener, err := net.Listen("tcp4", address)
		if err != nil {
			return err
		}
		defer listener.Close()
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		sampled := make(chan struct{})
		go func() {
			defer close(sampled)
			sampler.Run(ctx)
		}()
		defer func() {
			stop()
			<-sampled
		}()
		recordConnectivity := func(online bool) {
			probe, cancel := context.WithTimeout(ctx, 2*time.Second)
			defer cancel()
			if err := store.ObserveConnectivity(probe, online); err != nil {
				log.Printf("Record NetBird connectivity: %v", err)
			}
		}
		recordConnectivity(true)
		observed := make(chan struct{})
		go func() {
			defer close(observed)
			store.ObserveNotifications(ctx, sampler, pair.Leaf.NotAfter, func(err error) {
				log.Printf("Notification observation: %v", err)
			})
		}()
		defer func() { stop(); <-observed }()
		stopped := make(chan struct{})
		go func() {
			defer close(stopped)
			ticker := time.NewTicker(2 * time.Second)
			defer ticker.Stop()
			for watching := true; watching; {
				select {
				case <-ctx.Done():
					watching = false
				case <-ticker.C:
					if config.CheckInterface() != nil {
						recordConnectivity(false)
						log.Print("NetBird interface unavailable; restarting")
						_ = server.Close()
						return
					}
				}
			}
			shutdown, cancel := context.WithTimeout(context.Background(), 4*time.Second)
			defer cancel()
			_ = server.Shutdown(shutdown)
		}()
		log.Printf("Nexora HTTPS listening at %s", address)
		err = server.ServeTLS(listener, "", "")
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
		<-stopped
		if ctx.Err() != nil {
			return nil
		}
		return errors.New("NetBird connectivity lost")
	case "invite-admin", "list-admins", "remove-admin":
		if os.Geteuid() == 0 {
			return errors.New("run administrator maintenance as the Nexora service account")
		}
		syscall.Umask(0077)
		store, err := nexora.OpenStore(*dbPath)
		if err != nil {
			return err
		}
		defer store.Close()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		switch *mode {
		case "invite-admin":
			invite, err := store.CreateInvitation(ctx, *username, time.Now())
			if err != nil {
				return err
			}
			return json.NewEncoder(os.Stdout).Encode(invite)
		case "list-admins":
			accounts, err := store.AdministratorAccounts(ctx, time.Now())
			if err != nil {
				return err
			}
			return json.NewEncoder(os.Stdout).Encode(accounts)
		default:
			return store.RemoveAdministrator(ctx, *accountID)
		}
	case "admin-status", "provision-admin":
		store, err := nexora.OpenStore(*dbPath)
		if err != nil {
			return errors.New("could not open administrator database")
		}
		defer store.Close()
		exists, err := store.HasAdmin()
		if err != nil {
			return errors.New("could not check administrator status")
		}
		if exists {
			fmt.Println("existing")
			return nil
		}
		if *mode == "admin-status" {
			fmt.Println("missing")
			return nil
		}
		input, err := io.ReadAll(io.LimitReader(os.Stdin, 4097))
		var credentials nexora.Credentials
		if err != nil || len(input) > 4096 || nexora.DecodeJSON(bytes.NewReader(input), &credentials) != nil {
			return errors.New("expected administrator credentials as JSON on stdin")
		}
		created, err := store.Provision(credentials)
		if err != nil {
			return err
		}
		if created {
			fmt.Println("created")
		} else {
			fmt.Println("existing")
		}
		return nil
	default:
		return errors.New("unknown mode")
	}
}

func printMonitorStatus(ctx context.Context, history *cpu.HistoryStore) error {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	window, err := history.CPUHistory(ctx, "1m", 0, 0)
	if err != nil {
		return err
	}
	for i := len(window.Samples) - 1; i >= 0; i-- {
		sample := window.Samples[i]
		if sample.UtilizationPercent != nil {
			fmt.Println(sample.TimestampMS)
			return nil
		}
	}
	return errors.New("no recent CPU sample has been recorded")
}

func runPodmanBroker() error {
	if os.Geteuid() != 0 || os.Getenv("LISTEN_PID") != fmt.Sprint(os.Getpid()) || os.Getenv("LISTEN_FDS") != "1" {
		return errors.New("Podman broker must be started by its local systemd socket")
	}
	socket := os.NewFile(3, podman.SocketPath)
	listener, err := net.FileListener(socket)
	_ = socket.Close()
	if err != nil {
		return errors.New("could not open Podman broker socket")
	}
	defer listener.Close()
	if listener.Addr().Network() != "unix" || listener.Addr().String() != podman.SocketPath {
		return errors.New("invalid Podman broker socket")
	}
	policy, err := podman.OpenPolicy(podman.PolicyPath)
	if err != nil {
		return err
	}
	runtime := &podman.Runtime{
		Contexts:  policy.Contexts,
		Run:       podman.RunCommand,
		Installed: podman.Installed,
		Progress:  podman.ReportProgress,
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	return podman.ServeBroker(ctx, listener, runtime)
}
