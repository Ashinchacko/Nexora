package nexora

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"nexora/server/internal/cpu"
)

func TestFileRootPolicyDistinguishesDefaultsFromDisabled(t *testing.T) {
	path := filepath.Join(t.TempDir(), "files.json")
	if roots, err := ReadFileRoots(path, true); err != nil || roots != nil {
		t.Fatalf("missing optional policy: %v, %v", roots, err)
	}
	if _, err := ReadFileRoots(path, false); err == nil {
		t.Fatal("missing explicit policy accepted")
	}
	if err := os.WriteFile(path, []byte(`[]`), 0600); err != nil {
		t.Fatal(err)
	}
	if roots, err := ReadFileRoots(path, false); err != nil || roots == nil || len(roots) != 0 {
		t.Fatalf("empty policy did not disable default roots: %v, %v", roots, err)
	}
	if err := os.WriteFile(path, []byte(`null`), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFileRoots(path, true); err == nil {
		t.Fatal("invalid policy enabled defaults")
	}
}

func TestAdministratorSessionLifecycle(t *testing.T) {
	path := filepath.Join(t.TempDir(), "nexora.db")
	store, err := OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })

	provision := Credentials{Username: "Owner", Password: "a long administrator passphrase"}
	if _, err := store.Provision(Credentials{"admin", "too short"}); err == nil {
		t.Fatal("accepted short password")
	}
	if created, err := store.Provision(provision); !created || err != nil {
		t.Fatalf("initial setup: %v, %v", created, err)
	}
	if created, err := store.Provision(Credentials{"other", "another administrator passphrase"}); created || err != nil {
		t.Fatalf("rerun: %v, %v", created, err)
	}

	now := time.Now()
	fileCalls := 0
	a := &api{cpu: cpu.NewSampler(cpu.NewReader(t.TempDir())), store: store, name: "Test Server", now: func() time.Time { return now }, hashing: make(chan struct{}, 2), files: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fileCalls++
		reply(w, http.StatusOK, map[string]string{"path": r.URL.Path})
	})}
	handler := a.routes()
	request := func(method, path, body, token string, want int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s %s returned %d, expected %d (%s)", method, path, w.Code, want, w.Body)
		}
		return w
	}
	login := func() string {
		t.Helper()
		body, _ := json.Marshal(provision)
		response := request("POST", "/api/v1/auth/login", string(body), "", 200)
		var result struct{ Token string }
		if err := json.Unmarshal(response.Body.Bytes(), &result); err != nil || len(result.Token) != 43 {
			t.Fatal("invalid login response")
		}
		return result.Token
	}

	request("GET", "/api/v1/server", "", "", 401)
	request("GET", "/api/v1/auth/login", "", "", 405)
	request("POST", "/api/v1/auth/login", `{"username":"owner","password":"wrong"}`, "", 401)
	request("POST", "/api/v1/auth/login", `{"username":"owner","password":"`+strings.Repeat("x", 4200)+`"}`, "", 413)
	request("GET", "/api/v1/metrics/cpu", "", "", 401)
	request("GET", "/api/v1/metrics/memory", "", "", 401)
	request("GET", "/api/v1/metrics/cpu/history?range=5m", "", "", 401)
	request("GET", "/api/v1/metrics/memory/history?range=5m", "", "", 401)
	const network = "/api/v1/metrics/network"
	request("GET", network, "", "", 401)
	request("GET", network+"/history?interface=2&range=1m", "", "", 401)
	const devices = "/api/v1/storage/devices"
	request("GET", devices, "", "", 401)
	request("GET", devices+"/history?range=1h&id=foo", "", "", 401)
	fileRoutes := []struct{ method, path string }{
		{"GET", "locations"}, {"GET", "list"}, {"GET", "info"}, {"POST", "mkdir"}, {"POST", "rename"},
	}
	for _, route := range fileRoutes {
		request(route.method, "/api/v1/files/"+route.path, "", "", 401)
	}
	if fileCalls != 0 {
		t.Fatalf("unauthenticated requests reached Files %d times", fileCalls)
	}
	first := login()
	for _, route := range fileRoutes {
		request(route.method, "/api/v1/files/"+route.path, "", first, 200)
	}
	request("DELETE", "/api/v1/files/info", "", first, 405)
	if fileCalls != len(fileRoutes) {
		t.Fatalf("authenticated Files requests reached service %d times, expected %d", fileCalls, len(fileRoutes))
	}
	request("GET", devices, "", first, 503)
	request("POST", devices, "", first, 405)
	for _, query := range []string{"", "?id=/dev/sda&range=1m", "?id=../&range=5m", "?id=00000000000000000000000000000000&range=1h", "?range=1m&id=x&id=y"} {
		request("GET", devices+"/history"+query, "", first, 400)
	}
	request("GET", network, "", first, 503)
	for _, query := range []string{"", "?interface=2&range=1m", "?interface=-1&range=1m", "?interface=../../etc&range=5m", "?interface=1&range=1h&interface=2", "?interface=1&range=invalid", "?interface=1&range=1m&bad=%GG"} {
		request("GET", network+"/history"+query, "", first, 400)
	}
	request("GET", "/api/v1/metrics/cpu", "", first, 503)
	request("GET", "/api/v1/metrics/memory", "", first, 503)
	for _, period := range []string{"1m", "5m", "15m", "1h", "24h"} {
		request("GET", "/api/v1/metrics/cpu/history?range="+period, "", first, 200)
		request("GET", "/api/v1/metrics/memory/history?range="+period, "", first, 200)
	}
	for _, query := range []string{"", "?range=7d", "?range=1m&range=5m"} {
		request("GET", "/api/v1/metrics/cpu/history"+query, "", first, 400)
		request("GET", "/api/v1/metrics/memory/history"+query, "", first, 400)
	}
	// Exercise the production history path with its separate durable database.
	a.durableHistory = true
	request("GET", "/api/v1/metrics/cpu/history?range=5m", "", first, 503)
	a.history, err = cpu.OpenHistoryStore(filepath.Join(t.TempDir(), "monitoring.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { a.history.Close() })
	end := time.Now().Add(-time.Hour).UnixMilli()
	start := end - (5 * time.Minute).Milliseconds()
	explicit := fmt.Sprintf("?range=5m&from=%d&to=%d", start, end)
	for _, endpoint := range []string{"/api/v1/metrics/cpu/history", "/api/v1/metrics/memory/history"} {
		request("GET", endpoint+explicit, "", "", 401)
		response := request("GET", endpoint+explicit, "", first, 200)
		var window struct {
			Start    int64             `json:"window_start_ms"`
			End      int64             `json:"window_end_ms"`
			Interval int64             `json:"interval_ms"`
			Samples  []json.RawMessage `json:"samples"`
		}
		if err := json.Unmarshal(response.Body.Bytes(), &window); err != nil ||
			window.Start != start || window.End != end || window.Interval <= 0 || len(window.Samples) != 0 {
			t.Fatalf("incorrect empty history window: %s", response.Body)
		}
		for _, query := range []string{"?range=5m&from=24", "?range=5m&to=24", explicit + "&since=123",
			explicit + "&to=42", "?range=5m&since=-42", "?range=5m&from=10&to=1000", "?range=invalid"} {
			request("GET", endpoint+query, "", first, 400)
		}
	}

	request("GET", "/api/v1/auth/me", "", first, 200)
	request("GET", "/api/v1/server", "", first, 200)
	request("POST", "/api/v1/auth/logout", "", first, 200)
	request("GET", "/api/v1/auth/me", "", first, 401)
	request("GET", "/api/v1/metrics/cpu", "", first, 401)
	request("GET", "/api/v1/metrics/memory", "", first, 401)
	request("GET", network, "", first, 401)
	request("GET", devices, "", first, 401)
	request("POST", "/api/v1/files/rename", "", first, 401)
	second := login()
	if first == second {
		t.Fatal("session tokens are repeated")
	}

	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	store, err = OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	a.store = store
	request("GET", "/api/v1/auth/me", "", second, 200)
	now = now.Add(sessionLifetime)
	request("GET", "/api/v1/auth/me", "", second, 401)
}

func TestLoginLimitUsesSocketPeer(t *testing.T) {
	now := time.Now()
	a := &api{now: func() time.Time { return now }, hashing: make(chan struct{}, 2)}
	handler := a.routes()
	for i := 0; i < 7; i++ {
		r := httptest.NewRequest("POST", "/api/v1/auth/login", strings.NewReader(`{"username":"","password":""}`))
		r.RemoteAddr = "100.64.1.5:50000"
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-Forwarded-For", "100.64.1."+string(rune('1'+i)))
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		if i < 6 && w.Code != 401 || i == 6 && w.Code != 429 {
			t.Fatalf("attempt %d returned %d", i+1, w.Code)
		}
	}
	now = now.Add(time.Minute)
	if !a.allowLogin("100.64.1.5:50001") {
		t.Fatal("rate window did not reset")
	}
}

func TestHTTPSChainAndIPValidation(t *testing.T) {
	dir := t.TempDir()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	ca := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "Nexora Test CA"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour), IsCA: true, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageCertSign}
	leaf := &x509.Certificate{SerialNumber: big.NewInt(2), NotBefore: ca.NotBefore, NotAfter: ca.NotAfter,
		IPAddresses: []net.IP{net.ParseIP("127.0.0.1")}, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	issue := func(template, parent *x509.Certificate, public any) []byte {
		t.Helper()
		der, err := x509.CreateCertificate(rand.Reader, template, parent, public, caKey)
		if err != nil {
			t.Fatal(err)
		}
		return der
	}
	writePEM := func(file, kind string, der []byte) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, file), pem.EncodeToMemory(&pem.Block{Type: kind, Bytes: der}), 0600); err != nil {
			t.Fatal(err)
		}
	}
	caDER := issue(ca, ca, &caKey.PublicKey)
	writePEM("ca.crt", "CERTIFICATE", caDER)
	writePEM("server.crt", "CERTIFICATE", issue(leaf, ca, &leafKey.PublicKey))
	keyDER, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		t.Fatal(err)
	}
	writePEM("server.key", "EC PRIVATE KEY", keyDER)

	pair, caPEM, err := LoadTLS(dir, "127.0.0.1")
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := LoadTLS(dir, "100.64.0.1"); err == nil {
		t.Fatal("accepted mismatched IP")
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := HTTPServer(listener.Addr().String(), pair, Handler(nil, caPEM, "test", cpu.NewSampler(cpu.NewReader(t.TempDir()))))
	go server.ServeTLS(listener, "", "")
	defer server.Shutdown(context.Background())

	url := "https://" + listener.Addr().String()
	roots := x509.NewCertPool()
	untrusted := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots}}}
	if response, err := untrusted.Get(url + "/api/v1/health"); err == nil {
		response.Body.Close()
		t.Fatal("accepted an untrusted server")
	}
	roots = x509.NewCertPool()
	roots.AppendCertsFromPEM(caPEM)
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots}}}
	res, err := client.Get(url + "/api/v1/tls/ca")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	body, err := io.ReadAll(res.Body)
	if err != nil || !bytes.Equal(body, caPEM) || len(res.TLS.PeerCertificates) != 2 ||
		!bytes.Equal(res.TLS.PeerCertificates[1].Raw, caDER) {
		t.Fatal("HTTPS did not return the public CA and the pairing TLS chain")
	}
}

func TestHostIdentity(t *testing.T) {
	if u := systemUptime("432100.76 9939823.54"); u == nil || *u != 432100 {
		t.Fatal(u)
	}
	for _, s := range []string{"", "NaN", "-1", "invalid", "+Inf"} {
		if systemUptime(s) != nil {
			t.Fatal(s)
		}
	}
	if platformName("NAME=linux\nPRETTY_NAME=\"Arch Linux\"") != "Arch Linux" || platformName("") != "Unavailable" {
		t.Fatal("release")
	}
}
