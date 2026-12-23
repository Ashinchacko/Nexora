package nexora

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"nexora/server/internal/cpu"
)

const adminFixturePassword = "a private fixture passphrase"

func administratorFixture(t *testing.T) *Store {
	t.Helper()
	store, err := OpenStore(filepath.Join(t.TempDir(), "nexora.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })
	if created, err := store.Provision(Credentials{"owner", adminFixturePassword}); !created || err != nil {
		t.Fatalf("owner provisioning: %v, %v", created, err)
	}
	return store
}

func TestAdministratorMigrationPreservesV1CredentialsAndSession(t *testing.T) {
	path := filepath.Join(t.TempDir(), "legacy.db")
	old, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := old.Exec(`CREATE TABLE administrators (id INTEGER PRIMARY KEY CHECK(id=1),
		username TEXT NOT NULL,salt BLOB NOT NULL,verifier BLOB NOT NULL);
		CREATE TABLE sessions (digest BLOB PRIMARY KEY, administrator_id INTEGER NOT NULL REFERENCES administrators(id),
		expires_at INTEGER NOT NULL);
		CREATE INDEX sessions_expiry ON sessions(expires_at);`); err != nil {
		t.Fatal(err)
	}
	salt := []byte("legacy-test-salt")
	if _, err := old.Exec("INSERT INTO administrators VALUES (1,'owner',?,?)", salt, derive(adminFixturePassword, salt)); err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256([]byte("fixture session"))
	now := time.Now()
	if _, err := old.Exec("INSERT INTO sessions VALUES (?,1,?)", digest[:], now.Add(time.Hour).Unix()); err != nil {
		t.Fatal(err)
	}
	old.Close()
	store, err := OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	account, err := store.session(t.Context(), digest[:], now)
	if err != nil || account.ID != 1 || account.Username != "owner" || account.DeviceID != "" {
		t.Fatalf("legacy session changed: %v %v", account, err)
	}
	if _, _, err := store.login(t.Context(), Credentials{"owner", adminFixturePassword}, now); err != nil {
		t.Fatal(err)
	}
	accounts, err := store.AdministratorAccounts(t.Context(), now)
	if err != nil || len(accounts) != 1 || accounts[0].CreatedAt != nil {
		t.Fatalf("legacy date should remain unknown: %#v %v", accounts, err)
	}
	reopened, err := OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	legacyDigest := sha256.Sum256([]byte("second legacy session"))
	if _, err := reopened.db.Exec("INSERT INTO sessions VALUES (?,1,?)", legacyDigest[:], now.Add(time.Hour).Unix()); err != nil {
		t.Fatal("v1 rollback login can no longer insert a session", err)
	}
	if _, err := reopened.session(t.Context(), digest[:], now); err != nil {
		t.Fatal("legacy session no longer valid after restart", err)
	}
}

func TestInvitationExpiresRevokesAndRedeemsOnlyOnce(t *testing.T) {
	store := administratorFixture(t)
	ctx, now := t.Context(), time.Now()
	create := func(username string) Invitation {
		t.Helper()
		invite, err := store.CreateInvitation(ctx, username, now)
		if err != nil {
			t.Fatal(err)
		}
		return invite
	}
	invite := create("Second.Admin")
	if _, err := store.CreateInvitation(ctx, "second.admin", now); !errors.Is(err, ErrUsernameUnavailable) {
		t.Fatal("duplicate username", err)
	}
	input := enrollmentRequest{Token: invite.Token, Password: adminFixturePassword}
	var wg sync.WaitGroup
	attempts := make(chan error, 2)
	for range 2 {
		wg.Go(func() {
			_, _, err := store.redeemInvitation(ctx, input, now)
			attempts <- err
		})
	}
	wg.Wait()
	close(attempts)
	successes, rejected := 0, 0
	for err := range attempts {
		switch {
		case err == nil:
			successes++
		case errors.Is(err, errInvitationInvalid):
			rejected++
		default:
			t.Fatal(err)
		}
	}
	if successes != 1 || rejected != 1 {
		t.Fatalf("single redemption failed: %d %d", successes, rejected)
	}
	expired := create("expires")
	if _, _, err := store.redeemInvitation(ctx, enrollmentRequest{Token: expired.Token, Password: adminFixturePassword},
		now.Add(invitationLifetime+time.Second)); !errors.Is(err, errInvitationInvalid) {
		t.Fatal("expired invitation", err)
	}
	revoked := create("revoked")
	accounts, err := store.AdministratorAccounts(ctx, now)
	if err != nil {
		t.Fatal(err)
	}
	for _, account := range accounts {
		if account.Username == revoked.Username {
			if account.ID >= 0 || account.Status != "pending" {
				t.Fatal("invitation is not pending")
			}
			if err := store.RemoveAdministrator(ctx, account.ID); err != nil {
				t.Fatal(err)
			}
		}
	}
	if _, _, err := store.redeemInvitation(ctx, enrollmentRequest{Token: revoked.Token, Password: adminFixturePassword}, now); !errors.Is(err, errInvitationInvalid) {
		t.Fatal("revoked invitation", err)
	}
}

func TestAdministratorAPIRevokesDevicesAndRetainsLastAdministrator(t *testing.T) {
	ctx, now := context.Background(), time.Now()
	store := administratorFixture(t)
	owner, ownerToken, err := store.login(ctx, Credentials{"owner", adminFixturePassword}, now)
	if err != nil {
		t.Fatal(err)
	}
	invitation, err := store.CreateInvitation(ctx, "other", now)
	if err != nil {
		t.Fatal(err)
	}
	peer := 10
	h := (&api{store: store, cpu: cpu.NewSampler(cpu.NewReader(t.TempDir())), now: func() time.Time { return now },
		hashing: make(chan struct{}, 2)}).routes()
	call := func(method, path, token string, input any, status int) []byte {
		t.Helper()
		body, _ := json.Marshal(input)
		r := httptest.NewRequest(method, path, strings.NewReader(string(body)))
		r.Header.Set("Content-Type", "application/json")
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		// Use a distinct peer per request to stay below the production rate cap.
		r.RemoteAddr = fmt.Sprintf("100.64.0.%d:20484", peer)
		peer++
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != status {
			t.Fatalf("%s %s: got %d want %d (%s)", method, path, w.Code, status, w.Body)
		}
		return w.Body.Bytes()
	}
	const accountsPath = "/api/v1/admin/accounts"
	call(http.MethodGet, accountsPath, "", nil, http.StatusUnauthorized)
	call(http.MethodGet, accountsPath, ownerToken, nil, http.StatusOK)
	device := base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	response := call(http.MethodPost, "/api/v1/auth/enroll", "",
		enrollmentRequest{Token: invitation.Token, Password: adminFixturePassword, DeviceName: "Fixture phone", DeviceID: device}, http.StatusOK)
	var enrolled struct {
		administrator
		Token string `json:"token"`
	}
	if err := json.Unmarshal(response, &enrolled); err != nil || enrolled.Token == "" || enrolled.ID == owner.ID {
		t.Fatalf("bad enrollment response: %v %v", enrolled.administrator, err)
	}
	call(http.MethodPost, "/api/v1/admin/revoke-device", ownerToken, administratorAction{enrolled.ID, device, "incorrect"}, http.StatusForbidden)
	call(http.MethodPost, "/api/v1/admin/revoke-device", ownerToken, administratorAction{enrolled.ID, device, adminFixturePassword}, http.StatusOK)
	call(http.MethodGet, accountsPath, enrolled.Token, nil, http.StatusUnauthorized)
	if _, _, err := store.loginDevice(ctx, LoginRequest{Credentials{"other", adminFixturePassword}, device, "Fixture phone"}, now); !errors.Is(err, errDeviceRevoked) {
		t.Fatal("revoked device signed in again", err)
	}
	call(http.MethodPost, "/api/v1/admin/remove", ownerToken, administratorAction{AccountID: enrolled.ID, Password: adminFixturePassword}, http.StatusOK)
	call(http.MethodPost, "/api/v1/admin/remove", ownerToken, administratorAction{AccountID: owner.ID, Password: adminFixturePassword}, http.StatusConflict)
	call(http.MethodGet, accountsPath, ownerToken, nil, http.StatusOK)
}
