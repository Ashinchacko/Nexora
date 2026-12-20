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
	"syscall"
	"time"

	"nexora/server/internal/cpu"
	"nexora/server/internal/nexora"
	"nexora/server/internal/storage"
)

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	mode := flag.String("mode", "serve", "serve, check, admin-status, provision-admin or storage-health")
	configPath := flag.String("config", "/etc/nexora/config.json", "server configuration path")
	dbPath := flag.String("db", "/var/lib/nexora-data/nexora.db", "administrator and session database")
	tlsDir := flag.String("tls-dir", os.Getenv("CREDENTIALS_DIRECTORY"), "directory with HTTPS credentials")
	flag.Parse()
	switch *mode {
	case "storage-health":
		ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer cancel()
		return storage.WriteHealthCache(ctx, "/run/nexora-storage-health/snapshot.json")
	case "check", "serve":
		config, err := nexora.ReadConfig(*configPath)
		if err != nil {
			return err
		}
		if err = config.CheckInterface(); err != nil {
			return err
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
		sampler := cpu.NewSampler(cpu.NewReader("/"), config.Interface)
		server := nexora.HTTPServer(address, pair, nexora.Handler(store, ca, config.Name, sampler))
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
