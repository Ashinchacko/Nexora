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
	"os/user"
	"path/filepath"
	"slices"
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
	mode := flag.String("mode", "serve", "serve, check, update-checker, admin-status, provision-admin, podman-broker, podman-policy-check or podman-registry-check")
	configPath := flag.String("config", "/etc/nexora/config.json", "server configuration path")
	dbPath := flag.String("db", "/var/lib/nexora-data/nexora.db", "administrator and session database")
	tlsDir := flag.String("tls-dir", os.Getenv("CREDENTIALS_DIRECTORY"), "directory with HTTPS credentials")
	fileRootsPath := flag.String("file-roots", "", "authorized Files roots JSON (defaults to an optional files.json credential)")
	podmanPolicyCheck := flag.String("podman-config", podman.PolicyPath, "policy candidate path for podman-policy-check")
	flag.Parse()
	switch *mode {
	case "podman-policy-check":
		_, err := podman.OpenPolicy(*podmanPolicyCheck)
		return err
	case "podman-broker":
		return runPodmanBroker()
	case "podman-registry-check":
		return runPodmanRegistryCheck()
	case "podman-registry-check-local":
		return runLocalPodmanRegistryCheck()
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
		sampler := cpu.NewSampler(cpu.NewReader("/"), config.Interface)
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
		address := net.JoinHostPort(config.Address, "8443")
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		apps := nexora.NewAppsAPIWithContext(ctx, podman.SocketClient{}, filepath.Join(filepath.Dir(*dbPath), "podman-jobs.json"))
		server := nexora.HTTPServer(address, pair, nexora.HandlerWithApps(store, ca, config.Name, sampler, apps, fileService))
		listener, err := net.Listen("tcp4", address)
		if err != nil {
			return err
		}
		defer listener.Close()
		sampled := make(chan struct{})
		go func() {
			defer close(sampled)
			sampler.Run(ctx)
		}()
		defer func() {
			stop()
			<-sampled
		}()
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
	_, err = podman.OpenPolicy(podman.PolicyPath)
	if err != nil {
		return err
	}
	runtime := &podman.Runtime{
		LoadContexts: func() ([]podman.Context, error) {
			policy, err := podman.OpenPolicy(podman.PolicyPath)
			return slices.DeleteFunc(policy.Contexts, func(owner podman.Context) bool { return owner.UID == 0 }), err
		},
		Run:           podman.RunCommand,
		Installed:     podman.Installed,
		Progress:      podman.ReportProgress,
		UpdateJobs:    podman.NewUpdateJobs("/var/lib/nexora-podman-jobs"),
		RegistryCache: podman.NewRegistryCache("/var/lib/nexora-podman-jobs"),
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	return podman.ServeBroker(ctx, listener, runtime)
}

func runPodmanRegistryCheck() error {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	client := podman.SocketClient{}
	raw, err := client.Call(ctx, podman.Request{Operation: "status"}, nil)
	if err != nil {
		return errors.New("Podman registry check could not reach the local broker")
	}
	var status podman.Status
	if err := nexora.DecodeJSON(bytes.NewReader(raw), &status); err != nil {
		return errors.New("Podman registry check could not read the owner policy")
	}
	var partial bool
	for _, owner := range status.Contexts {
		if !owner.Rootless {
			continue
		}
		raw, err := client.Call(ctx, podman.Request{Operation: "registry_scan", Kind: "containers", Context: owner.ID}, nil)
		var result podman.RegistryScan
		if err != nil || nexora.DecodeJSON(bytes.NewReader(raw), &result) != nil {
			log.Printf("Podman registry scan: context=%q stage=broker_response", owner.ID)
			partial = true
			continue
		}
		if !result.Complete {
			partial = true
			for _, item := range result.Items {
				if item.State == "unknown" || item.State == "registry_unavailable" {
					log.Printf("Podman registry scan: context=%q workload=%q stage=verification state=%q reason=%q",
						owner.ID, item.Name, item.State, item.Reason)
				}
			}
		}
	}
	if partial {
		return errors.New("at least one rootless Podman registry check was incomplete")
	}
	return nil
}

func runLocalPodmanRegistryCheck() error {
	uid := os.Geteuid()
	if uid == 0 || uid != os.Getuid() {
		return errors.New("the local registry check must run directly as the rootless Podman owner")
	}
	account, err := user.Current()
	if err != nil {
		return errors.New("the local Podman account could not be identified")
	}
	owner := podman.Context{ID: "local", Owner: account.Username, UID: uid}
	runtime := &podman.Runtime{Contexts: []podman.Context{owner}, Run: podman.RunCommand, Installed: podman.Installed}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	result, err := runtime.Handle(ctx, podman.Request{Operation: "registry_scan", Context: owner.ID, Kind: "containers"})
	if err != nil {
		return err
	}
	scan := result.(podman.RegistryScan)
	if err := json.NewEncoder(os.Stdout).Encode(scan); err != nil {
		return err
	}
	if !scan.Complete {
		return errors.New("the local registry check was incomplete")
	}
	return nil
}
