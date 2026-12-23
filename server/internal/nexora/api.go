package nexora

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"nexora/server/internal/cpu"
)

const Version = "0.1.0"

type api struct {
	cpu            *cpu.Sampler
	history        *cpu.HistoryStore
	durableHistory bool
	files          http.Handler
	apps           http.Handler
	store          *Store
	ca             []byte
	name           string
	now            func() time.Time
	mu             sync.Mutex
	window         time.Time
	attempts       int
	peers          map[string]int
	hashing        chan struct{}
}

func Handler(store *Store, ca []byte, name string, sampler *cpu.Sampler, fileService ...http.Handler) http.Handler {
	return HandlerWithApps(store, ca, name, sampler, nil, fileService...)
}

func HandlerWithApps(store *Store, ca []byte, name string, sampler *cpu.Sampler, apps http.Handler, fileService ...http.Handler) http.Handler {
	return newHandler(store, ca, name, sampler, nil, false, apps, fileService...)
}

func HandlerWithMonitoring(store *Store, ca []byte, name string, sampler *cpu.Sampler, history *cpu.HistoryStore, apps http.Handler, fileService ...http.Handler) http.Handler {
	return newHandler(store, ca, name, sampler, history, true, apps, fileService...)
}

func newHandler(store *Store, ca []byte, name string, sampler *cpu.Sampler, history *cpu.HistoryStore, durable bool, apps http.Handler, fileService ...http.Handler) http.Handler {
	a := &api{cpu: sampler, history: history, durableHistory: durable, apps: apps, store: store, ca: ca, name: name, now: time.Now, hashing: make(chan struct{}, 2)}
	if len(fileService) != 0 {
		a.files = fileService[0]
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
	a.administratorRoutes(mux)
	a.notificationRoutes(mux)
	a.powerRoutes(mux)
	a.driveProtectionRoutes(mux)
	a.serviceRoutes(mux)
	a.updateRoutes(mux)
	a.backupRoutes(mux)
	if a.apps != nil {
		mux.Handle("/api/v1/podman/", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
			a.apps.ServeHTTP(w, r)
		}))
	}
	serveFiles := a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		if a.files == nil {
			apiError(w, http.StatusServiceUnavailable, "location_unavailable")
			return
		}
		a.files.ServeHTTP(w, r)
	})
	for _, route := range []string{"GET /api/v1/files/locations", "GET /api/v1/files/list", "GET /api/v1/files/info", "POST /api/v1/files/mkdir", "POST /api/v1/files/rename"} {
		mux.HandleFunc(route, serveFiles)
	}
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
		q, window, err := parseHistoryQuery(r, "interface")
		index, parseErr := strconv.Atoi(q.Get("interface"))
		if err != nil || parseErr != nil || index <= 0 || strconv.Itoa(index) != q.Get("interface") {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		if a.durableHistory {
			serveRecordedHistory(w, a, func() (cpu.NetworkHistory, error) {
				return a.history.NetworkHistory(r.Context(), index, window.period, window.from, window.to)
			})
			return
		}
		history, ok := a.cpu.NetworkHistory(index, window.period)
		if !ok {
			apiError(w, http.StatusBadRequest, "invalid_interface_or_range")
			return
		}
		reply(w, http.StatusOK, history)
	}))
	mux.HandleFunc("GET /api/v1/storage/devices", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		if r.URL.RawQuery != "" {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		snapshot := a.cpu.CurrentStorage()
		if snapshot.TimestampMS == 0 || time.Since(time.UnixMilli(snapshot.TimestampMS)) > 10*time.Second {
			apiError(w, http.StatusServiceUnavailable, "storage_unavailable")
			return
		}
		reply(w, http.StatusOK, snapshot)
	}))
	mux.HandleFunc("GET /api/v1/storage/devices/history", a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		q, window, err := parseHistoryQuery(r, "id")
		id := q.Get("id")
		if err != nil || len(id) != 32 || id != strings.ToLower(id) {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		if _, err := hex.DecodeString(id); err != nil {
			apiError(w, http.StatusBadRequest, "invalid_query")
			return
		}
		if a.durableHistory {
			serveRecordedHistory(w, a, func() (cpu.StorageHistory, error) {
				return a.history.StorageHistory(r.Context(), id, window.period, window.from, window.to)
			})
			return
		}
		history, ok := a.cpu.StorageHistory(id, window.period)
		if !ok {
			apiError(w, http.StatusBadRequest, "invalid_device_or_range")
			return
		}
		reply(w, http.StatusOK, history)
	}))
	mux.HandleFunc("GET /api/v1/metrics/cpu/history", historyHandler(a, a.cpu.History, (*cpu.HistoryStore).CPUHistory))
	mux.HandleFunc("GET /api/v1/metrics/memory/history", historyHandler(a, a.cpu.MemoryHistory, (*cpu.HistoryStore).MemoryHistory))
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
		// Serve through the mux so parameterized routes receive their PathValues.
		mux.ServeHTTP(w, r)
	})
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
	var credentials LoginRequest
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
		a.adminLoginLimited(r.Context())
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
	account, token, err := a.store.loginDevice(r.Context(), credentials, a.now())
	switch {
	case errors.Is(err, errDeviceRevoked):
		apiError(w, http.StatusForbidden, "device_revoked")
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

type historyWindow struct {
	period string
	from   int64
	to     int64
}

func parseHistoryQuery(r *http.Request, resourceKey string) (url.Values, historyWindow, error) {
	q, err := url.ParseQuery(r.URL.RawQuery)
	invalid := errors.New("invalid monitoring window")
	if err != nil || len(q["range"]) != 1 || (resourceKey != "" && len(q[resourceKey]) != 1) {
		return q, historyWindow{}, invalid
	}
	window := historyWindow{period: q.Get("range")}
	for name, values := range q {
		if name == "" || len(values) != 1 {
			return q, historyWindow{}, invalid
		}
		switch name {
		case "range", resourceKey:
		case "from", "to", "since":
			ms, err := strconv.ParseInt(values[0], 10, 64)
			if err != nil || ms <= 0 || strconv.FormatInt(ms, 10) != values[0] {
				return q, historyWindow{}, invalid
			}
			if name == "to" {
				window.to = ms
			} else {
				window.from = ms
			}
		default:
			return q, historyWindow{}, invalid
		}
	}
	if (q.Has("from") != q.Has("to")) || (q.Has("since") && q.Has("from")) {
		return q, historyWindow{}, invalid
	}
	return q, window, nil
}

func historyHandler[T any](a *api, legacy func(string) (T, bool), read func(*cpu.HistoryStore, context.Context, string, int64, int64) (T, error)) http.HandlerFunc {
	return a.authenticated(func(w http.ResponseWriter, r *http.Request, _ administrator, _ []byte) {
		_, window, err := parseHistoryQuery(r, "")
		if err != nil {
			apiError(w, http.StatusBadRequest, "invalid_range")
			return
		}
		if a.durableHistory {
			serveRecordedHistory(w, a, func() (T, error) {
				return read(a.history, r.Context(), window.period, window.from, window.to)
			})
			return
		}
		history, ok := legacy(window.period)
		if !ok {
			apiError(w, http.StatusBadRequest, "invalid_range")
			return
		}
		reply(w, http.StatusOK, history)
	})
}

func serveRecordedHistory[T any](w http.ResponseWriter, a *api, read func() (T, error)) {
	if a.history == nil {
		apiError(w, http.StatusServiceUnavailable, "history_unavailable")
		return
	}
	history, err := read()
	switch {
	case errors.Is(err, cpu.ErrInvalidHistoryWindow):
		apiError(w, http.StatusBadRequest, "invalid_range")
	case err != nil:
		apiError(w, http.StatusServiceUnavailable, "history_unavailable")
	default:
		reply(w, http.StatusOK, history)
	}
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
