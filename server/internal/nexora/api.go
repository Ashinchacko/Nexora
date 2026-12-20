package nexora

import (
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"nexora/server/internal/cpu"
	"nexora/server/internal/storage"
)

const Version = "0.1.0"

type api struct {
	cpu      *cpu.Sampler
	storage  storageSampler
	store    *Store
	ca       []byte
	name     string
	now      func() time.Time
	mu       sync.Mutex
	window   time.Time
	attempts int
	peers    map[string]int
	hashing  chan struct{}
}

func Handler(store *Store, ca []byte, name string, sampler *cpu.Sampler) http.Handler {
	a := &api{cpu: sampler, store: store, ca: ca, name: name, now: time.Now, hashing: make(chan struct{}, 2)}
	if sampler != nil {
		a.storage = sampler
	}
	return a.routes()
}

func (a *api) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/v1/health", func(w http.ResponseWriter, _ *http.Request) {
		reply(w, http.StatusOK, map[string]string{"service": "nexora", "status": "online", "version": Version})
	})
	mux.HandleFunc("GET /api/v1/tls/ca", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/x-pem-file")
		w.Write(a.ca)
	})
	mux.HandleFunc("POST /api/v1/auth/login", a.login)
	mux.HandleFunc("GET /api/v1/metrics/cpu", a.authenticated(func(w http.ResponseWriter, _ *http.Request, _ administrator, _ []byte) {
		snapshot := a.cpu.Current()
		if snapshot.TimestampMS == 0 || time.Since(time.UnixMilli(snapshot.TimestampMS)) > 10*time.Second {
			apiError(w, http.StatusServiceUnavailable, "cpu_unavailable")
			return
		}
		reply(w, http.StatusOK, snapshot)
	}))
	mux.HandleFunc("GET /api/v1/metrics/memory", a.authenticated(func(w http.ResponseWriter, _ *http.Request, _ administrator, _ []byte) {
		snapshot := a.cpu.CurrentMemory()
		if snapshot.TimestampMS == 0 || time.Since(time.UnixMilli(snapshot.TimestampMS)) > 10*time.Second {
			apiError(w, http.StatusServiceUnavailable, "memory_unavailable")
			return
		}
		reply(w, http.StatusOK, snapshot)
	}))
	mux.HandleFunc("GET /api/v1/metrics/network", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		if r.URL.RawQuery != "" {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		snapshot := a.cpu.CurrentNetwork()
		if snapshot.TimestampMS == 0 || time.Since(time.UnixMilli(snapshot.TimestampMS)) > 10*time.Second {
			apiError(w, http.StatusServiceUnavailable, "network_unavailable")
			return
		}
		reply(w, http.StatusOK, snapshot)
	}))
	mux.HandleFunc("GET /api/v1/metrics/network/history", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		q, err := url.ParseQuery(r.URL.RawQuery)
		index, parseErr := strconv.Atoi(q.Get("interface"))
		if err != nil || len(q) != 2 || len(q["interface"]) != 1 || len(q["range"]) != 1 || parseErr != nil || index <= 0 || strconv.Itoa(index) != q.Get("interface") {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		history, ok := a.cpu.NetworkHistory(index, q.Get("range"))
		if !ok {
			apiError(w, http.StatusBadRequest, "invalid_interface_or_range")
			return
		}
		reply(w, http.StatusOK, history)
	}))
	mux.HandleFunc("GET /api/v1/metrics/cpu/history", historyHandler(a, a.cpu.History))
	mux.HandleFunc("GET /api/v1/metrics/memory/history", historyHandler(a, a.cpu.MemoryHistory))
	a.storageRoutes(mux)
	mux.HandleFunc("GET /api/v1/auth/me", a.authenticated(func(w http.ResponseWriter, _ *http.Request, account administrator, _ []byte) {
		reply(w, http.StatusOK, account)
	}))
	mux.HandleFunc("POST /api/v1/auth/logout", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, digest []byte) {
		if _, err := a.store.db.ExecContext(r.Context(), "DELETE FROM sessions WHERE digest = ?", digest); err != nil {
			apiError(w, http.StatusInternalServerError, "server_error")
			return
		}
		reply(w, http.StatusOK, map[string]bool{"revoked": true})
	}))
	hostname, _ := os.Hostname()
	release, err := os.ReadFile("/etc/os-release")
	if err != nil {
		release, _ = os.ReadFile("/usr/lib/os-release")
	}
	platform := platformName(string(release))
	mux.HandleFunc("GET /api/v1/server", a.authenticated(func(w http.ResponseWriter, _ *http.Request, _ administrator, _ []byte) {
		data, _ := os.ReadFile("/proc/uptime")
		reply(w, http.StatusOK, map[string]any{"name": a.name, "platform": platform, "version": Version, "hostname": hostname, "uptime_seconds": systemUptime(string(data))})
	}))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		_, pattern := mux.Handler(r)
		if pattern == "" {
			for _, method := range []string{"GET", "POST"} {
				probe := r.Clone(r.Context())
				probe.Method = method
				if _, match := mux.Handler(probe); match != "" {
					w.Header().Set("Allow", method)
					apiError(w, http.StatusMethodNotAllowed, "method_not_allowed")
					return
				}
			}
			apiError(w, http.StatusNotFound, "not_found")
			return
		}
		mux.ServeHTTP(w, r)
	})
}

var storageID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,96}$`)

type storageSampler interface {
	CurrentStorage() storage.Inventory
	StorageHistory(id, rangeName string) (cpu.StorageHistory, bool)
	StorageActivity(id string) cpu.StorageActivity
}

func (a *api) storageRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/storage", a.storageEndpoint("", ""))
	for _, resource := range []string{"devices", "raid"} {
		path := "/api/v1/storage/" + resource
		mux.HandleFunc("GET "+path, a.storageEndpoint(resource, ""))
		path += "/{id}"
		mux.HandleFunc("GET "+path, a.storageEndpoint(resource, "detail"))
		mux.HandleFunc("GET "+path+"/performance", a.storageEndpoint(resource, "performance"))
		mux.HandleFunc("GET "+path+"/history", a.storageEndpoint(resource, "history"))
		mux.HandleFunc("GET "+path+"/activity", a.storageEndpoint(resource, "activity"))
		if resource == "raid" {
			mux.HandleFunc("GET "+path+"/members", a.storageEndpoint(resource, "members"))
		}
	}
}

func (a *api) storageEndpoint(resource, operation string) http.HandlerFunc {
	return a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		var rangeName string
		if operation == "history" {
			query, err := url.ParseQuery(r.URL.RawQuery)
			rangeName = query.Get("range")
			if err != nil || len(query) != 1 || len(query["range"]) != 1 ||
				(rangeName != "1m" && rangeName != "5m" && rangeName != "15m" && rangeName != "1h" && rangeName != "24h") {
				apiError(w, http.StatusBadRequest, "invalid_query")
				return
			}
		} else if r.URL.RawQuery != "" {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		if a.storage == nil {
			apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
			return
		}
		current := a.storage.CurrentStorage()
		if current.TimestampMS == 0 || time.Since(time.UnixMilli(current.TimestampMS)) > 10*time.Second {
			apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
			return
		}
		if resource == "" {
			reply(w, http.StatusOK, current)
			return
		}
		key, devices := "devices", current.Devices
		if resource == "raid" {
			key, devices = "arrays", current.Arrays
		}
		if operation == "" {
			reply(w, http.StatusOK, map[string]any{"timestamp_ms": current.TimestampMS, key: devices})
			return
		}
		id := r.PathValue("id")
		if !storageID.MatchString(id) {
			apiError(w, http.StatusNotFound, "unknown_storage_device")
			return
		}
		device, found := findStorageDevice(devices, id)
		if !found {
			apiError(w, http.StatusNotFound, "unknown_storage_device")
			return
		}
		switch operation {
		case "detail":
			reply(w, http.StatusOK, device)
		case "performance":
			reply(w, http.StatusOK, map[string]any{
				"id": id, "timestamp_ms": current.TimestampMS,
				"read_bytes_per_second": device.ReadBytesPerSecond, "write_bytes_per_second": device.WriteBytesPerSecond,
			})
		case "history":
			history, ok := a.storage.StorageHistory(id, rangeName)
			if !ok {
				apiError(w, http.StatusNotFound, "unknown_storage_device")
				return
			}
			reply(w, http.StatusOK, history)
		case "members":
			reply(w, http.StatusOK, map[string]any{"timestamp_ms": current.TimestampMS, "members": append([]storage.Member{}, device.Members...)})
		case "activity":
			reply(w, http.StatusOK, a.storage.StorageActivity(id))
		}
	})
}

func findStorageDevice(devices []storage.Device, id string) (storage.Device, bool) {
	for _, device := range devices {
		if device.ID == id {
			return device, true
		}
	}
	return storage.Device{}, false
}

func reply(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(value)
}

func apiError(w http.ResponseWriter, status int, code string) {
	reply(w, status, map[string]string{"error": code})
}

func DecodeJSON(reader io.Reader, value any) error {
	decoder := json.NewDecoder(reader)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(value); err != nil {
		return err
	}
	switch err := decoder.Decode(new(any)); err {
	case io.EOF:
		return nil
	case nil:
		return errors.New("expected a single JSON value")
	default:
		return err
	}
}

func (a *api) allowLogin(remote string) bool {
	ip, _, err := net.SplitHostPort(remote)
	if err != nil {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.now()
	if a.window.IsZero() || now.Sub(a.window) >= time.Minute {
		a.window, a.attempts, a.peers = now, 0, make(map[string]int)
	}
	if a.attempts >= 40 || a.peers[ip] >= 6 {
		return false
	}
	a.attempts++
	a.peers[ip]++
	return true
}

func (a *api) login(w http.ResponseWriter, r *http.Request) {
	mediaType, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if mediaType != "application/json" {
		apiError(w, http.StatusUnsupportedMediaType, "expected_json")
		return
	}
	var credentials Credentials
	if err := DecodeJSON(http.MaxBytesReader(w, r.Body, 4096), &credentials); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			apiError(w, http.StatusRequestEntityTooLarge, "request_too_large")
		} else {
			apiError(w, http.StatusBadRequest, "invalid_request")
		}
		return
	}
	if !a.allowLogin(r.RemoteAddr) {
		w.Header().Set("Retry-After", "60")
		apiError(w, http.StatusTooManyRequests, "login_rate_limited")
		return
	}
	select {
	case a.hashing <- struct{}{}:
		defer func() { <-a.hashing }()
	default:
		w.Header().Set("Retry-After", "2")
		apiError(w, http.StatusTooManyRequests, "login_rate_limited")
		return
	}
	account, token, err := a.store.login(r.Context(), credentials, a.now())
	switch {
	case errors.Is(err, errInvalidCredentials):
		apiError(w, http.StatusUnauthorized, "invalid_credentials")
	case err != nil:
		apiError(w, http.StatusInternalServerError, "server_error")
	default:
		reply(w, http.StatusOK, struct {
			administrator
			Token string `json:"token"`
		}{account, token})
	}
}

func (a *api) authenticated(next func(http.ResponseWriter, *http.Request, administrator, []byte)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		header := r.Header.Get("Authorization")
		encoded, found := strings.CutPrefix(header, "Bearer ")
		if !found || len(encoded) != 43 {
			apiError(w, http.StatusUnauthorized, "invalid_session")
			return
		}
		token, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
		if err != nil || len(token) != 32 {
			apiError(w, http.StatusUnauthorized, "invalid_session")
			return
		}
		digest := sha256.Sum256(token)
		account, err := a.store.session(r.Context(), digest[:], a.now())
		switch {
		case errors.Is(err, sql.ErrNoRows):
			apiError(w, http.StatusUnauthorized, "invalid_session")
		case err != nil:
			apiError(w, http.StatusInternalServerError, "server_error")
		default:
			next(w, r, account, digest[:])
		}
	}
}

func historyHandler[T any](a *api, read func(string) (T, bool)) http.HandlerFunc {
	return a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		query := r.URL.Query()
		if len(query) != 1 || len(query["range"]) != 1 {
			apiError(w, http.StatusBadRequest, "invalid_range")
			return
		}
		history, ok := read(query.Get("range"))
		if !ok {
			apiError(w, http.StatusBadRequest, "invalid_range")
			return
		}
		reply(w, http.StatusOK, history)
	})
}

func systemUptime(data string) *int64 {
	fields := strings.Fields(data)
	if len(fields) == 0 {
		return nil
	}
	seconds, err := strconv.ParseFloat(fields[0], 64)
	if err != nil || !(seconds >= 0 && seconds < 1<<63) {
		return nil
	}
	whole := int64(seconds)
	return &whole
}

func platformName(data string) string {
	name := "Unavailable"
	for line := range strings.Lines(data) {
		key, value, ok := strings.Cut(strings.TrimSpace(line), "=")
		if !ok || (key != "PRETTY_NAME" && key != "NAME") {
			continue
		}
		if strings.HasPrefix(value, "\"") {
			decoded, err := strconv.Unquote(value)
			if err != nil {
				continue
			}
			value = decoded
		} else {
			value = strings.Trim(value, "'")
		}
		if strings.TrimSpace(value) == "" || len(value) > 80 || strings.ContainsAny(value, "\n\r\t") {
			continue
		}
		name = value
		if key == "PRETTY_NAME" {
			break
		}
	}
	return name
}
