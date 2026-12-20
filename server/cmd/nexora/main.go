package main

import (
	"bytes"
	"context"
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
)

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	mode := flag.String("mode", "serve", "serve, check, update-checker, admin-status or provision-admin")
	configPath := flag.String("config", "/etc/nexora/config.json", "server configuration path")
	dbPath := flag.String("db", "/var/lib/nexora-data/nexora.db", "administrator and session database")
	tlsDir := flag.String("tls-dir", os.Getenv("CREDENTIALS_DIRECTORY"), "directory with HTTPS credentials")
	fileRootsPath := flag.String("file-roots", "", "authorized Files roots JSON (defaults to an optional files.json credential)")
	flag.Parse()
	switch *mode {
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
		server := nexora.HTTPServer(address, pair, nexora.Handler(store, ca, config.Name, sampler, fileService))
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
