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

const sessionLifetime = 24 * time.Hour

type Credentials struct {
	Username string `json:"username"`
	Password string `json:"password"`
}

type administrator struct {
	Username  string `json:"username"`
	ExpiresAt int64  `json:"expires_at"`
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
	// SQLite's Windows URI form requires a slash before the volume.
	if filepath.VolumeName(absolute) != "" {
		dsn = (&url.URL{Scheme: "file", Path: "/" + filepath.ToSlash(absolute)}).String()
	}
	db, err := sql.Open("sqlite", dsn+"?_pragma=busy_timeout(3000)&_pragma=foreign_keys(1)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`
		CREATE TABLE IF NOT EXISTS administrators (
			id INTEGER PRIMARY KEY CHECK (id = 1),
			username TEXT NOT NULL,
			salt BLOB NOT NULL,
			verifier BLOB NOT NULL
		);
		CREATE TABLE IF NOT EXISTS sessions (
			digest BLOB PRIMARY KEY,
			administrator_id INTEGER NOT NULL REFERENCES administrators(id),
			expires_at INTEGER NOT NULL
		);
		CREATE INDEX IF NOT EXISTS sessions_expiry ON sessions(expires_at);
	`)
	if err != nil {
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
		return false, errors.New("username must have 3–32 letters, digits, dots, dashes or underscores and begin with a letter or digit")
	}
	password := credentials.Password
	if !validPasswordInput(password) || utf8.RuneCountInString(password) < 15 ||
		strings.TrimSpace(password) == "" || strings.EqualFold(password, username) ||
		strings.IndexFunc(password, unicode.IsControl) >= 0 {
		return false, errors.New("use a passphrase of at least 15 characters and at most 512 bytes with no control characters")
	}
	salt, err := randomBytes(16)
	if err != nil {
		return false, err
	}
	result, err := s.db.Exec("INSERT INTO administrators VALUES (1, ?, ?, ?) ON CONFLICT(id) DO NOTHING",
		username, salt, derive(password, salt))
	if err != nil {
		return false, err
	}
	count, err := result.RowsAffected()
	return count == 1, err
}

func (s *Store) login(ctx context.Context, credentials Credentials, now time.Time) (administrator, string, error) {
	var account administrator
	username := normalizedUsername(credentials.Username)
	if !usernamePattern.MatchString(username) || !validPasswordInput(credentials.Password) {
		return account, "", errInvalidCredentials
	}
	var salt, verifier []byte
	if err := s.db.QueryRowContext(ctx, "SELECT username, salt, verifier FROM administrators WHERE id = 1").
		Scan(&account.Username, &salt, &verifier); err != nil {
		return account, "", fmt.Errorf("read administrator: %w", err)
	}
	match := subtle.ConstantTimeCompare(derive(credentials.Password, salt), verifier)
	if match != 1 || username != account.Username {
		return account, "", errInvalidCredentials
	}

	tokenBytes, err := randomBytes(32)
	if err != nil {
		return account, "", err
	}
	digest := sha256.Sum256(tokenBytes)
	account.ExpiresAt = now.Add(sessionLifetime).Unix()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return account, "", err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, "DELETE FROM sessions WHERE expires_at <= ?", now.Unix()); err != nil {
		return account, "", err
	}
	if _, err = tx.ExecContext(ctx, "INSERT INTO sessions VALUES (?, 1, ?)", digest[:], account.ExpiresAt); err != nil {
		return account, "", err
	}
	if err = tx.Commit(); err != nil {
		return account, "", err
	}
	return account, base64.RawURLEncoding.EncodeToString(tokenBytes), nil
}

func (s *Store) session(ctx context.Context, digest []byte, now time.Time) (administrator, error) {
	var account administrator
	err := s.db.QueryRowContext(ctx, `SELECT a.username, s.expires_at
		FROM sessions s JOIN administrators a ON a.id = s.administrator_id
		WHERE s.digest = ? AND s.expires_at > ?`, digest, now.Unix()).Scan(&account.Username, &account.ExpiresAt)
	return account, err
}
