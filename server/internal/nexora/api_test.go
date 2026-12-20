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
	"nexora/server/internal/storage"
)

type storageFixture struct {
	inventory storage.Inventory
}

func (f storageFixture) CurrentStorage() storage.Inventory { return f.inventory }
func (f storageFixture) StorageHistory(id, period string) (cpu.StorageHistory, bool) {
	return cpu.StorageHistory{ID: id, TimestampMS: f.inventory.TimestampMS,
		Samples: []cpu.StorageSample{{TimestampMS: f.inventory.TimestampMS}}}, period == "1m"
}
func (f storageFixture) StorageActivity(id string) cpu.StorageActivity {
	return cpu.StorageActivity{MonitoringSinceMS: f.inventory.TimestampMS,
		Events: []cpu.StorageEvent{{TimestampMS: f.inventory.TimestampMS, Message: "Array detected"}}}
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
	a := &api{cpu: cpu.NewSampler(cpu.NewReader(t.TempDir())), store: store, name: "Test Server", now: func() time.Time { return now }, hashing: make(chan struct{}, 2)}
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
	const storageRoot = "/api/v1/storage"
	for _, endpoint := range []string{"", "/devices", "/devices/disk", "/devices/disk/performance",
		"/devices/disk/history?range=1m", "/devices/disk/activity", "/raid", "/raid/array", "/raid/array/members", "/raid/array/activity"} {
		request("GET", storageRoot+endpoint, "", "", 401)
	}
	first := login()
	request("GET", storageRoot, "", first, 503)
	arrays := []storage.Device{}
	inventory := storage.Inventory{TimestampMS: time.Now().UnixMilli(), Devices: []storage.Device{{ID: "disk", Name: "System SSD"}}, Arrays: arrays}
	a.storage = storageFixture{inventory}
	empty := request("GET", storageRoot+"/raid", "", first, 200)
	if !strings.Contains(empty.Body.String(), `"arrays":[]`) {
		t.Fatalf("empty RAID list: %s", empty.Body)
	}
	inventory.Arrays = []storage.Device{{ID: "array", Members: []storage.Member{{DeviceID: "disk", State: "active"}}}}
	a.storage = storageFixture{inventory}
	for _, endpoint := range []string{"", "/devices", "/devices/disk", "/devices/disk/performance",
		"/devices/disk/history?range=1m", "/devices/disk/activity", "/raid", "/raid/array", "/raid/array/performance",
		"/raid/array/history?range=1m", "/raid/array/members", "/raid/array/activity"} {
		request("GET", storageRoot+endpoint, "", first, 200)
	}
	request("GET", storageRoot+"/devices/missing", "", first, 404)
	request("GET", storageRoot+"/devices/array", "", first, 404)
	request("GET", storageRoot+"/devices/%2Fetc%2Fpasswd", "", first, 404)
	request("GET", storageRoot+"/raid/array/history?range=1m&range=5m", "", first, 400)
	request("GET", storageRoot+"/raid/array/activity?extra=ignored", "", first, 400)
	request("POST", storageRoot+"/raid/array", "", first, 405)
	stale := inventory
	stale.TimestampMS = now.Add(-11 * time.Second).UnixMilli()
	a.storage = storageFixture{stale}
	request("GET", storageRoot, "", first, 503)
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
	request("GET", "/api/v1/auth/me", "", first, 200)
	request("GET", "/api/v1/server", "", first, 200)
	request("POST", "/api/v1/auth/logout", "", first, 200)
	request("GET", "/api/v1/auth/me", "", first, 401)
	request("GET", "/api/v1/metrics/cpu", "", first, 401)
	request("GET", "/api/v1/metrics/memory", "", first, 401)
	request("GET", network, "", first, 401)
	request("GET", storageRoot, "", first, 401)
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
