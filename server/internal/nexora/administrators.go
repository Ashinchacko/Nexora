package nexora

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const invitationLifetime = 20 * time.Minute

var (
	ErrUsernameUnavailable   = errors.New("administrator username is unavailable")
	ErrLastAdministrator     = errors.New("the last active administrator cannot be removed")
	ErrAdministratorNotFound = errors.New("administrator does not exist")
	errInvitationInvalid     = errors.New("invitation is invalid, expired or already used")
	errDeviceNotFound        = errors.New("device does not exist")
	errEnrollmentInput       = errors.New("invalid enrollment input")
)

const administratorSchema = `
	CREATE TABLE IF NOT EXISTS administrators (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		username TEXT NOT NULL UNIQUE,
		salt BLOB NOT NULL,
		verifier BLOB NOT NULL
	);
	CREATE TABLE IF NOT EXISTS administrator_profiles (
		administrator_id INTEGER PRIMARY KEY REFERENCES administrators(id) ON DELETE CASCADE,
		created_at INTEGER NOT NULL
	);
	CREATE TABLE IF NOT EXISTS administrator_devices (
		administrator_id INTEGER NOT NULL REFERENCES administrators(id) ON DELETE CASCADE,
		id TEXT NOT NULL,
		name TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		last_active_at INTEGER NOT NULL,
		revoked_at INTEGER,
		PRIMARY KEY (administrator_id,id)
	);
	CREATE TABLE IF NOT EXISTS sessions (
		digest BLOB PRIMARY KEY,
		administrator_id INTEGER NOT NULL REFERENCES administrators(id) ON DELETE CASCADE,
		expires_at INTEGER NOT NULL
	);
	CREATE TABLE IF NOT EXISTS administrator_session_devices (
		digest BLOB PRIMARY KEY REFERENCES sessions(digest) ON DELETE CASCADE,
		administrator_id INTEGER NOT NULL,
		device_id TEXT NOT NULL,
		FOREIGN KEY (administrator_id,device_id) REFERENCES administrator_devices(administrator_id,id) ON DELETE CASCADE
	);
	CREATE TABLE IF NOT EXISTS administrator_invitations (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		username TEXT NOT NULL UNIQUE,
		digest BLOB NOT NULL UNIQUE,
		created_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL
	);
`

func initializeAdministrators(db *sql.DB) error {
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var legacy, migrated bool
	if err := tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='administrators'),
		EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='administrator_profiles')`).Scan(&legacy, &migrated); err != nil {
		return err
	}
	if legacy && !migrated {
		if _, err := tx.Exec(`ALTER TABLE sessions RENAME TO legacy_admin_sessions;
			ALTER TABLE administrators RENAME TO legacy_administrators;`); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(administratorSchema); err != nil {
		return err
	}
	if legacy && !migrated {
		// V1 has no creation/device timestamps. Leave that metadata unknown.
		if _, err := tx.Exec(`INSERT INTO administrators (id,username,salt,verifier)
			SELECT id,username,salt,verifier FROM legacy_administrators;
			INSERT INTO sessions (digest,administrator_id,expires_at)
			SELECT digest,administrator_id,expires_at FROM legacy_admin_sessions;
			DROP TABLE legacy_admin_sessions;
			DROP TABLE legacy_administrators;`); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(`CREATE INDEX IF NOT EXISTS sessions_expiry ON sessions(expires_at);
		CREATE INDEX IF NOT EXISTS sessions_device ON administrator_session_devices(administrator_id,device_id);`); err != nil {
		return err
	}
	return tx.Commit()
}

type Invitation struct {
	Username  string `json:"username"`
	Token     string `json:"token"`
	CreatedAt int64  `json:"created_at"`
	ExpiresAt int64  `json:"expires_at"`
}

type AdminDevice struct {
	ID           string `json:"id"`
	Name         string `json:"name"`
	CreatedAt    int64  `json:"created_at"`
	LastActiveAt int64  `json:"last_active_at"`
	SessionCount int    `json:"session_count"`
	Current      bool   `json:"current"`
	Revoked      bool   `json:"revoked"`
}

type AdminAccount struct {
	ID           int64         `json:"id"`
	Username     string        `json:"username"`
	Status       string        `json:"status"`
	CreatedAt    *int64        `json:"created_at"`
	LastActiveAt *int64        `json:"last_active_at"`
	ExpiresAt    *int64        `json:"expires_at,omitempty"`
	Devices      []AdminDevice `json:"devices"`
}

type enrollmentRequest struct {
	Token      string `json:"token"`
	Password   string `json:"password"`
	DeviceID   string `json:"device_id,omitempty"`
	DeviceName string `json:"device_name,omitempty"`
}

func tokenBytes(encoded string) ([]byte, bool) {
	if len(encoded) != 43 {
		return nil, false
	}
	token, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
	return token, err == nil && len(token) == 32
}

func validDevice(id, name string) bool {
	if id != "" {
		if _, valid := tokenBytes(id); !valid {
			return false
		}
	}
	return len(name) <= 120 && utf8.ValidString(name) && strings.IndexFunc(name, unicode.IsControl) < 0
}

func adminEvent(ctx context.Context, tx *sql.Tx, title, detail, resource, actor string, now time.Time) error {
	return insertNotification(ctx, tx, NotificationInput{Category: "security", Severity: "info",
		Title: title, Description: detail, Resource: resource, Actor: actor, Route: "Administration"}, now)
}

func (s *Store) CreateInvitation(ctx context.Context, requestedUsername string, now time.Time) (Invitation, error) {
	var invite Invitation
	username := normalizedUsername(requestedUsername)
	if !usernamePattern.MatchString(username) {
		return invite, errEnrollmentInput
	}
	raw, err := randomBytes(32)
	if err != nil {
		return invite, err
	}
	digest := sha256.Sum256(raw)
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return invite, err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "DELETE FROM administrator_invitations WHERE expires_at<=?", now.Unix()); err != nil {
		return invite, err
	}
	var exists bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM administrators WHERE username=? UNION ALL
		SELECT 1 FROM administrator_invitations WHERE username=?)`, username, username).Scan(&exists); err != nil {
		return invite, err
	}
	if exists {
		return invite, ErrUsernameUnavailable
	}
	var total int
	if err := tx.QueryRowContext(ctx, `SELECT (SELECT COUNT(*) FROM administrators) +
		(SELECT COUNT(*) FROM administrator_invitations)`).Scan(&total); err != nil {
		return invite, err
	}
	if total >= 64 {
		return invite, errors.New("administrator and invitation limit reached")
	}
	invite = Invitation{username, base64.RawURLEncoding.EncodeToString(raw), now.Unix(), now.Add(invitationLifetime).Unix()}
	if _, err := tx.ExecContext(ctx, "INSERT INTO administrator_invitations (username,digest,created_at,expires_at) VALUES (?,?,?,?)",
		username, digest[:], invite.CreatedAt, invite.ExpiresAt); err != nil {
		return Invitation{}, err
	}
	if err := adminEvent(ctx, tx, "Administrator invited", username+" was invited from the server console.", username, "Local console", now); err != nil {
		return Invitation{}, err
	}
	if err := tx.Commit(); err != nil {
		return Invitation{}, err
	}
	return invite, nil
}

func (s *Store) redeemInvitation(ctx context.Context, req enrollmentRequest, now time.Time) (administrator, string, error) {
	var account administrator
	raw, valid := tokenBytes(req.Token)
	if !valid || !validDevice(req.DeviceID, req.DeviceName) {
		return account, "", errEnrollmentInput
	}
	digest := sha256.Sum256(raw)
	var expected string
	if err := s.db.QueryRowContext(ctx, "SELECT username FROM administrator_invitations WHERE digest=? AND expires_at>?",
		digest[:], now.Unix()).Scan(&expected); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return account, "", errInvitationInvalid
		}
		return account, "", err
	}
	if !validNewPassword(req.Password, expected) {
		return account, "", errEnrollmentInput
	}
	salt, err := randomBytes(16)
	if err != nil {
		return account, "", err
	}
	verifier := derive(req.Password, salt)
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return account, "", err
	}
	defer tx.Rollback()
	err = tx.QueryRowContext(ctx, `DELETE FROM administrator_invitations WHERE digest=? AND expires_at>?
		RETURNING username`, digest[:], now.Unix()).Scan(&account.Username)
	if errors.Is(err, sql.ErrNoRows) {
		return account, "", errInvitationInvalid
	}
	if err != nil {
		return account, "", err
	}
	err = tx.QueryRowContext(ctx, `INSERT INTO administrators (username,salt,verifier)
		VALUES (?,?,?) RETURNING id`, account.Username, salt, verifier).Scan(&account.ID)
	if err != nil {
		return account, "", err
	}
	if _, err := tx.ExecContext(ctx, "INSERT INTO administrator_profiles (administrator_id,created_at) VALUES (?,?)",
		account.ID, now.Unix()); err != nil {
		return account, "", err
	}
	if err := enrollDevice(ctx, tx, &account, req.DeviceID, req.DeviceName, now); err != nil {
		return account, "", err
	}
	if err := adminEvent(ctx, tx, "Administrator enrolled", account.Username+" completed administrator setup.",
		account.Username, account.Username, now); err != nil {
		return account, "", err
	}
	token, err := createSession(ctx, tx, &account, now)
	if err != nil {
		return account, "", err
	}
	return account, token, tx.Commit()
}

func enrollDevice(ctx context.Context, tx *sql.Tx, account *administrator, id, name string, now time.Time) error {
	if id == "" {
		raw, err := randomBytes(32)
		if err != nil {
			return err
		}
		id = base64.RawURLEncoding.EncodeToString(raw)
	}
	if name = strings.TrimSpace(name); name == "" {
		name = "Android device"
	}
	var revoked bool
	err := tx.QueryRowContext(ctx, "SELECT revoked_at IS NOT NULL FROM administrator_devices WHERE administrator_id=? AND id=?",
		account.ID, id).Scan(&revoked)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	if revoked {
		return errDeviceRevoked
	}
	if errors.Is(err, sql.ErrNoRows) {
		var count int
		if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM administrator_devices WHERE administrator_id=?",
			account.ID).Scan(&count); err != nil {
			return err
		}
		if count >= 64 {
			return errors.New("administrator device limit reached")
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO administrator_devices (administrator_id,id,name,created_at,last_active_at)
			VALUES (?,?,?,?,?)`, account.ID, id, name, now.Unix(), now.Unix()); err != nil {
			return err
		}
		if err := adminEvent(ctx, tx, "New device sign-in", account.Username+" signed in on a new device.",
			account.Username, account.Username, now); err != nil {
			return err
		}
	} else if _, err := tx.ExecContext(ctx, "UPDATE administrator_devices SET last_active_at=? WHERE administrator_id=? AND id=?",
		now.Unix(), account.ID, id); err != nil {
		return err
	}
	account.DeviceID = id
	return nil
}

func (s *Store) AdministratorAccounts(ctx context.Context, now time.Time) ([]AdminAccount, error) {
	return s.administratorAccounts(ctx, now, administrator{})
}

func (s *Store) administratorAccounts(ctx context.Context, now time.Time, viewer administrator) ([]AdminAccount, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT a.id,a.username,'active',p.created_at,NULL,
		d.id,d.name,d.created_at,d.last_active_at,d.revoked_at,
		(SELECT COUNT(*) FROM administrator_session_devices sd JOIN sessions s ON s.digest=sd.digest
		 WHERE sd.administrator_id=a.id AND sd.device_id=d.id AND s.expires_at>?)
		FROM administrators a LEFT JOIN administrator_profiles p ON p.administrator_id=a.id
		LEFT JOIN administrator_devices d ON d.administrator_id=a.id
		UNION ALL
		SELECT -id, username,'pending',created_at,expires_at,NULL,NULL,NULL,NULL,NULL,0
		FROM administrator_invitations WHERE expires_at>?
		ORDER BY 2,8 DESC`, now.Unix(), now.Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make([]AdminAccount, 0)
	for rows.Next() {
		var account AdminAccount
		var deviceID, deviceName sql.NullString
		var created, active, revoked sql.NullInt64
		var sessions int
		if err := rows.Scan(&account.ID, &account.Username, &account.Status, &account.CreatedAt, &account.ExpiresAt,
			&deviceID, &deviceName, &created, &active, &revoked, &sessions); err != nil {
			return nil, err
		}
		if len(result) == 0 || result[len(result)-1].ID != account.ID {
			account.Devices = []AdminDevice{}
			result = append(result, account)
		}
		if deviceID.Valid {
			entry := &result[len(result)-1]
			entry.Devices = append(entry.Devices, AdminDevice{ID: deviceID.String, Name: deviceName.String,
				CreatedAt: created.Int64, LastActiveAt: active.Int64, SessionCount: sessions,
				Current: account.ID == viewer.ID && deviceID.String == viewer.DeviceID, Revoked: revoked.Valid})
			if entry.LastActiveAt == nil {
				entry.LastActiveAt = &active.Int64
			}
		}
	}
	return result, rows.Err()
}

func (s *Store) RemoveAdministrator(ctx context.Context, id int64) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := removeAdministrator(ctx, tx, id, "Local console", time.Now()); err != nil {
		return err
	}
	return tx.Commit()
}

func removeAdministrator(ctx context.Context, tx *sql.Tx, id int64, actor string, now time.Time) error {
	var username string
	if id < 0 {
		err := tx.QueryRowContext(ctx, `DELETE FROM administrator_invitations WHERE -id=? AND expires_at>?
			RETURNING username`, id, now.Unix()).Scan(&username)
		if errors.Is(err, sql.ErrNoRows) {
			return ErrAdministratorNotFound
		}
		if err != nil {
			return err
		}
		return adminEvent(ctx, tx, "Administrator invitation revoked", "The pending invitation for "+username+" was revoked.",
			username, actor, now)
	}
	err := tx.QueryRowContext(ctx, "SELECT username FROM administrators WHERE id=?", id).Scan(&username)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrAdministratorNotFound
	}
	if err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, "DELETE FROM administrators WHERE id=? AND (SELECT COUNT(*) FROM administrators)>1", id)
	if err != nil {
		return err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if count != 1 {
		return ErrLastAdministrator
	}
	return adminEvent(ctx, tx, "Administrator removed", username+" and their Nexora sessions were removed.",
		username, actor, now)
}

func revokeAdminDevice(ctx context.Context, tx *sql.Tx, accountID int64, deviceID, actor string, now time.Time) error {
	var username string
	err := tx.QueryRowContext(ctx, "SELECT username FROM administrators WHERE id=?", accountID).Scan(&username)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrAdministratorNotFound
	}
	if err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, `UPDATE administrator_devices SET revoked_at=?
		WHERE administrator_id=? AND id=? AND revoked_at IS NULL`, now.Unix(), accountID, deviceID)
	if err != nil {
		return err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if count != 1 {
		return errDeviceNotFound
	}
	if _, err := tx.ExecContext(ctx, "DELETE FROM sessions WHERE digest IN (SELECT digest FROM administrator_session_devices WHERE administrator_id=? AND device_id=?)", accountID, deviceID); err != nil {
		return err
	}
	return adminEvent(ctx, tx, "Device access revoked", "A Nexora device was revoked for "+username+".",
		username, actor, now)
}
