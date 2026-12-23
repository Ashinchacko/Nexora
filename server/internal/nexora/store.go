package nexora

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net/url"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"golang.org/x/crypto/argon2"
	_ "modernc.org/sqlite"
)

var usernamePattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_.-]{2,31}$`)
var errInvalidCredentials = errors.New("invalid credentials")
var errDeviceRevoked = errors.New("this device was revoked")

const sessionLifetime = 24 * time.Hour

type Credentials struct {
	Username string `json:"username"`
	Password string `json:"password"`
}

type LoginRequest struct {
	Credentials
	DeviceID   string `json:"device_id,omitempty"`
	DeviceName string `json:"device_name,omitempty"`
}

type administrator struct {
	ID        int64  `json:"id"`
	Username  string `json:"username"`
	ExpiresAt int64  `json:"expires_at"`
	DeviceID  string `json:"device_id,omitempty"`
}

type Store struct {
	db *sql.DB
}

func OpenStore(path string) (*Store, error) {
	absolute, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	dsn := (&url.URL{Scheme: "file", Path: filepath.ToSlash(absolute)}).String()
	if filepath.VolumeName(absolute) != "" {
		dsn = (&url.URL{Scheme: "file", Path: "/" + filepath.ToSlash(absolute)}).String()
	}
	db, err := sql.Open("sqlite", dsn+"?_pragma=busy_timeout(3000)&_pragma=foreign_keys(1)&_txlock=immediate")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if err := initializeAdministrators(db); err != nil {
		db.Close()
		return nil, err
	}
	if err := initNotificationSchema(db); err != nil {
		db.Close()
		return nil, err
	}
	return &Store{db}, nil
}

func (s *Store) Close() error { return s.db.Close() }

func (s *Store) HasAdmin() (bool, error) {
	var exists bool
	err := s.db.QueryRow("SELECT EXISTS(SELECT 1 FROM administrators)").Scan(&exists)
	return exists, err
}

func normalizedUsername(value string) string { return strings.ToLower(strings.TrimSpace(value)) }

func validPasswordInput(value string) bool {
	return len(value) > 0 && len(value) <= 512 && utf8.ValidString(value)
}

func validNewPassword(password, username string) bool {
	return validPasswordInput(password) && utf8.RuneCountInString(password) >= 15 &&
		strings.TrimSpace(password) != "" && !strings.EqualFold(password, username) &&
		strings.IndexFunc(password, unicode.IsControl) < 0
}

func derive(password string, salt []byte) []byte {
	return argon2.IDKey([]byte(password), salt, 3, 64*1024, 1, 32)
}

func randomBytes(length int) ([]byte, error) {
	value := make([]byte, length)
	_, err := io.ReadFull(rand.Reader, value)
	return value, err
}

func (s *Store) Provision(credentials Credentials) (bool, error) {
	username := normalizedUsername(credentials.Username)
	if !usernamePattern.MatchString(username) {
		return false, errors.New("username must have 3â€“32 letters, digits, dots, dashes or underscores and begin with a letter or digit")
	}
	if !validNewPassword(credentials.Password, username) {
		return false, errors.New("use a passphrase of at least 15 characters and at most 512 bytes with no control characters")
	}
	salt, err := randomBytes(16)
	if err != nil {
		return false, err
	}
	verifier := derive(credentials.Password, salt)
	tx, err := s.db.Begin()
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	var id int64
	err = tx.QueryRow(`INSERT INTO administrators (username,salt,verifier)
		SELECT ?,?,? WHERE NOT EXISTS (SELECT 1 FROM administrators) RETURNING id`,
		username, salt, verifier).Scan(&id)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if _, err := tx.Exec("INSERT INTO administrator_profiles (administrator_id,created_at) VALUES (?,?)", id, time.Now().Unix()); err != nil {
		return false, err
	}
	if err := tx.Commit(); err != nil {
		return false, err
	}
	return true, nil
}

func (s *Store) checkPassword(ctx context.Context, username, password string) (administrator, error) {
	var account administrator
	if !usernamePattern.MatchString(username) || !validPasswordInput(password) {
		return account, errInvalidCredentials
	}
	// A nonexistent account takes the same bounded password-KDF path.
	salt, verifier := make([]byte, 16), make([]byte, 32)
	err := s.db.QueryRowContext(ctx, "SELECT id,username,salt,verifier FROM administrators WHERE username = ?", username).
		Scan(&account.ID, &account.Username, &salt, &verifier)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return account, fmt.Errorf("read administrator: %w", err)
	}
	if subtle.ConstantTimeCompare(derive(password, salt), verifier) != 1 || account.ID == 0 {
		return account, errInvalidCredentials
	}
	return account, nil
}

func (s *Store) login(ctx context.Context, credentials Credentials, now time.Time) (administrator, string, error) {
	return s.loginDevice(ctx, LoginRequest{Credentials: credentials}, now)
}

func (s *Store) loginDevice(ctx context.Context, request LoginRequest, now time.Time) (administrator, string, error) {
	if !validDevice(request.DeviceID, request.DeviceName) {
		return administrator{}, "", errInvalidCredentials
	}
	account, err := s.checkPassword(ctx, normalizedUsername(request.Username), request.Password)
	if err != nil {
		return account, "", err
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return account, "", err
	}
	defer tx.Rollback()
	var exists bool
	if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM administrators WHERE id=?)", account.ID).Scan(&exists); err != nil {
		return account, "", err
	}
	if !exists {
		return account, "", errInvalidCredentials
	}
	if request.DeviceID != "" || request.DeviceName != "" {
		if err := enrollDevice(ctx, tx, &account, request.DeviceID, request.DeviceName, now); err != nil {
			return account, "", err
		}
	}
	token, err := createSession(ctx, tx, &account, now)
	if err != nil {
		return account, "", err
	}
	return account, token, tx.Commit()
}

func createSession(ctx context.Context, tx *sql.Tx, account *administrator, now time.Time) (string, error) {
	tokenBytes, err := randomBytes(32)
	if err != nil {
		return "", err
	}
	digest := sha256.Sum256(tokenBytes)
	account.ExpiresAt = now.Add(sessionLifetime).Unix()
	if _, err := tx.ExecContext(ctx, "DELETE FROM sessions WHERE expires_at <= ?", now.Unix()); err != nil {
		return "", err
	}
	if _, err := tx.ExecContext(ctx, "INSERT INTO sessions (digest,administrator_id,expires_at) VALUES (?,?,?)",
		digest[:], account.ID, account.ExpiresAt); err != nil {
		return "", err
	}
	if account.DeviceID != "" {
		if _, err := tx.ExecContext(ctx, "INSERT INTO administrator_session_devices (digest,administrator_id,device_id) VALUES (?,?,?)",
			digest[:], account.ID, account.DeviceID); err != nil {
			return "", err
		}
	}
	return base64.RawURLEncoding.EncodeToString(tokenBytes), nil
}

func (s *Store) session(ctx context.Context, digest []byte, now time.Time) (administrator, error) {
	var account administrator
	var lastActive int64
	err := s.db.QueryRowContext(ctx, `SELECT a.id,a.username,s.expires_at,COALESCE(sd.device_id,''),COALESCE(d.last_active_at,0)
		FROM sessions s JOIN administrators a ON a.id = s.administrator_id
		LEFT JOIN administrator_session_devices sd ON sd.digest = s.digest AND sd.administrator_id = a.id
		LEFT JOIN administrator_devices d ON d.administrator_id = a.id AND d.id = sd.device_id
		WHERE s.digest = ? AND s.expires_at > ?
		AND (sd.device_id IS NULL OR (d.id IS NOT NULL AND d.revoked_at IS NULL))`, digest, now.Unix()).
		Scan(&account.ID, &account.Username, &account.ExpiresAt, &account.DeviceID, &lastActive)
	if err == nil && account.DeviceID != "" && lastActive < now.Unix()-60 {
		// A read-only polling burst should produce at most one write per minute.
		_, _ = s.db.ExecContext(ctx, `UPDATE administrator_devices SET last_active_at=? WHERE administrator_id=? AND id=?
			AND revoked_at IS NULL AND last_active_at < ?`, now.Unix(), account.ID, account.DeviceID, now.Unix()-60)
	}
	return account, err
}
