package nexora

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"nexora/server/internal/files"
)

var netbirdRange = netip.MustParsePrefix("100.64.0.0/10")
var interfacePattern = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,15}$`)

type Config struct {
	Address   string `json:"address"`
	Interface string `json:"interface"`
	Name      string `json:"name"`
}

func ReadConfig(path string) (Config, error) {
	var config Config
	data, err := os.ReadFile(path)
	if err != nil {
		return config, err
	}
	if err := DecodeJSON(strings.NewReader(string(data)), &config); err != nil {
		return config, errors.New("invalid server configuration JSON")
	}
	ip, err := netip.ParseAddr(config.Address)
	if err != nil || !netbirdRange.Contains(ip) || !interfacePattern.MatchString(config.Interface) ||
		config.Interface == "lo" || len(config.Name) == 0 || len(config.Name) > 253 {
		return config, errors.New("configuration requires a NetBird IPv4 address, interface and server name")
	}
	return config, nil
}

// ReadFileRoots loads the separate administrator policy. A missing optional
// systemd credential uses the installer's mounted data locations in read-only mode.
func ReadFileRoots(path string, optional bool) ([]files.RootConfig, error) {
	f, err := os.Open(path)
	if optional && errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("open Files policy: %w", err)
	}
	defer f.Close()
	const maxPolicy = 64 * 1024
	data, err := io.ReadAll(io.LimitReader(f, maxPolicy+1))
	var roots []files.RootConfig
	if err != nil || len(data) > maxPolicy || DecodeJSON(strings.NewReader(string(data)), &roots) != nil || roots == nil {
		return nil, errors.New("Files policy requires a JSON array of authorized roots")
	}
	return roots, nil
}

func (c Config) CheckInterface() error {
	iface, err := net.InterfaceByName(c.Interface)
	if err != nil || iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
		return errors.New("configured NetBird interface is unavailable")
	}
	addresses, err := iface.Addrs()
	if err != nil {
		return err
	}
	for _, address := range addresses {
		if prefix, err := netip.ParsePrefix(address.String()); err == nil && prefix.Addr().String() == c.Address {
			return nil
		}
	}
	return errors.New("configured NetBird address is not assigned to the interface")
}

func LoadTLS(dir, address string) (tls.Certificate, []byte, error) {
	pair, err := tls.LoadX509KeyPair(filepath.Join(dir, "server.crt"), filepath.Join(dir, "server.key"))
	if err != nil {
		return pair, nil, fmt.Errorf("load HTTPS certificate: %w", err)
	}
	caPEM, err := os.ReadFile(filepath.Join(dir, "ca.crt"))
	if err != nil {
		return pair, nil, err
	}
	block, remaining := pem.Decode(caPEM)
	if block == nil || block.Type != "CERTIFICATE" || strings.TrimSpace(string(remaining)) != "" {
		return pair, nil, errors.New("expected one PEM CA certificate")
	}
	ca, err := x509.ParseCertificate(block.Bytes)
	if err != nil || !ca.IsCA || ca.CheckSignatureFrom(ca) != nil || len(pair.Certificate) != 1 {
		return pair, nil, errors.New("invalid CA or server certificate file")
	}
	roots := x509.NewCertPool()
	roots.AddCert(ca)
	if _, err = pair.Leaf.Verify(x509.VerifyOptions{Roots: roots, DNSName: address}); err != nil {
		return pair, nil, fmt.Errorf("verify HTTPS certificate: %w", err)
	}
	pair.Certificate = append(pair.Certificate, ca.Raw)
	return pair, caPEM, nil
}

func HTTPServer(address string, pair tls.Certificate, handler http.Handler) *http.Server {
	return &http.Server{
		Addr: address, Handler: handler,
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second,
		WriteTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 8192,
		TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{pair}},
	}
}
