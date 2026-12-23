package nexora

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"mime"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"
)

type NotificationInput struct {
	Category, Severity, Title, Description, Resource, Actor, Route, Key string
}

type notification struct {
	ID           string `json:"id"`
	Cursor       int64  `json:"cursor"`
	ServerID     string `json:"server_id"`
	Category     string `json:"category"`
	Severity     string `json:"severity"`
	Title        string `json:"title"`
	Description  string `json:"description"`
	Timestamp    int64  `json:"timestamp_ms"`
	Resource     string `json:"resource"`
	Actor        string `json:"actor"`
	Route        string `json:"route"`
	Read         bool   `json:"read"`
	Acknowledged bool   `json:"acknowledged"`
	Active       bool   `json:"active"`
	Dismissed    bool   `json:"dismissed"`
}

type notificationPage struct {
	Events []notification `json:"events"`
	Next   int64          `json:"next_cursor"`
	Unread int            `json:"unread"`
	More   bool           `json:"more"`
}

const notificationPageSize = 100

func initNotificationSchema(db interface {
	Exec(string, ...any) (sql.Result, error)
}) error {
	_, err := db.Exec(`
		CREATE TABLE IF NOT EXISTS notification_sequence (
			id INTEGER PRIMARY KEY CHECK(id = 1),
			cursor INTEGER NOT NULL
		);
		INSERT OR IGNORE INTO notification_sequence VALUES (1, 0);
		CREATE TABLE IF NOT EXISTS notifications (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			cursor INTEGER NOT NULL UNIQUE,
			event_key TEXT NOT NULL,
			incident_key TEXT NOT NULL DEFAULT '',
			incident_revision TEXT NOT NULL DEFAULT '',
			category TEXT NOT NULL,
			severity TEXT NOT NULL,
			title TEXT NOT NULL,
			description TEXT NOT NULL,
			resource TEXT NOT NULL,
			actor TEXT NOT NULL,
			route TEXT NOT NULL,
			timestamp_ms INTEGER NOT NULL,
			active INTEGER NOT NULL DEFAULT 0
		);
		CREATE UNIQUE INDEX IF NOT EXISTS notification_event_dedup
			ON notifications(event_key) WHERE event_key <> '';
		CREATE UNIQUE INDEX IF NOT EXISTS notification_active_incident
			ON notifications(incident_key) WHERE incident_key <> '' AND active = 1;
		CREATE TABLE IF NOT EXISTS notification_receipts (
			administrator_id INTEGER NOT NULL REFERENCES administrators(id) ON DELETE CASCADE,
			notification_id INTEGER NOT NULL REFERENCES notifications(id) ON DELETE CASCADE,
			seen INTEGER NOT NULL DEFAULT 0,
			acknowledged INTEGER NOT NULL DEFAULT 0,
			dismissed INTEGER NOT NULL DEFAULT 0,
			cursor INTEGER NOT NULL,
			PRIMARY KEY(administrator_id, notification_id)
		);
	`)
	return err
}

func notificationText(s string, limit int) string {
	s = strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return ' '
		}
		return r
	}, s))
	if chars := []rune(s); len(chars) > limit {
		return string(chars[:limit])
	}
	return s
}

func validNotificationSeverity(value string) bool {
	switch value {
	case "info", "warning", "critical":
		return true
	}
	return false
}

func validNotificationCategory(value string) bool {
	switch value {
	case "storage", "health", "apps", "app_updates", "system", "system_updates", "security", "backup", "files":
		return true
	}
	return false
}

func nextNotificationCursor(ctx context.Context, tx *sql.Tx) (int64, error) {
	var cursor int64
	err := tx.QueryRowContext(ctx, `UPDATE notification_sequence SET cursor = cursor + 1
		WHERE id = 1 RETURNING cursor`).Scan(&cursor)
	return cursor, err
}

func insertNotification(ctx context.Context, tx *sql.Tx, input NotificationInput, now time.Time) error {
	return writeNotification(ctx, tx, input, now, "", "")
}

func writeNotification(ctx context.Context, tx *sql.Tx, input NotificationInput, now time.Time, incident, revision string) error {
	if !validNotificationCategory(input.Category) || !validNotificationSeverity(input.Severity) {
		return errors.New("invalid notification classification")
	}
	input.Title = notificationText(input.Title, 120)
	input.Description = notificationText(input.Description, 480)
	if input.Title == "" || input.Description == "" {
		return errors.New("missing notification text")
	}
	if input.Key != "" {
		var exists bool
		if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM notifications WHERE event_key = ?)", input.Key).Scan(&exists); err != nil {
			return err
		}
		if exists {
			return nil
		}
	}
	cursor, err := nextNotificationCursor(ctx, tx)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO notifications
		(cursor, event_key, incident_key, incident_revision, category, severity, title, description, resource, actor, route, timestamp_ms, active)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`, cursor, input.Key, incident, revision, input.Category, input.Severity,
		input.Title, input.Description, notificationText(input.Resource, 160), notificationText(input.Actor, 120),
		notificationText(input.Route, 80), now.UnixMilli(), incident != "")
	return err
}

func (s *Store) AddNotification(ctx context.Context, input NotificationInput) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := insertNotification(ctx, tx, input, time.Now()); err != nil {
		return err
	}
	return tx.Commit()
}

func notificationRank(severity string) int {
	switch severity {
	case "critical":
		return 2
	case "warning":
		return 1
	default:
		return 0
	}
}

// incident records a stable alert until verified recovery. When evidence materially
// worsens, advance its incremental cursor and clear old acknowledgements.
func (s *Store) incident(ctx context.Context, key, revision string, input NotificationInput, active bool, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var id int64
	var severity, previous string
	err = tx.QueryRowContext(ctx, `SELECT id, severity, incident_revision FROM notifications
		WHERE incident_key = ? AND active = 1`, key).Scan(&id, &severity, &previous)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		if !active {
			return nil
		}
		if err := writeNotification(ctx, tx, input, now, key, revision); err != nil {
			return err
		}
	case err != nil:
		return err
	case active:
		if notificationRank(input.Severity) < notificationRank(severity) ||
			(input.Severity == severity && (revision == "" || previous == revision)) {
			return nil
		}
		cursor, err := nextNotificationCursor(ctx, tx)
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `UPDATE notifications SET cursor = ?, incident_revision = ?, severity = ?,
			title = ?, description = ?, timestamp_ms = ? WHERE id = ?`, cursor, revision, input.Severity,
			notificationText(input.Title, 120), notificationText(input.Description, 480), now.UnixMilli(), id); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, "DELETE FROM notification_receipts WHERE notification_id = ?", id); err != nil {
			return err
		}
	default:
		cursor, err := nextNotificationCursor(ctx, tx)
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, "UPDATE notifications SET active = 0, cursor = ? WHERE id = ?", cursor, id); err != nil {
			return err
		}
		if err := insertNotification(ctx, tx, input, now); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func notificationServerID(ca []byte) string {
	if block, _ := pem.Decode(ca); block != nil {
		ca = block.Bytes
	}
	id := sha256.Sum256(ca)
	return hex.EncodeToString(id[:])
}

func (s *Store) notificationList(ctx context.Context, account int64, serverID string, after *int64) (notificationPage, error) {
	page := notificationPage{Events: []notification{}}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return page, err
	}
	defer tx.Rollback()
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM notifications n LEFT JOIN notification_receipts r
		ON r.notification_id=n.id AND r.administrator_id=? WHERE coalesce(r.seen, 0)=0 AND coalesce(r.dismissed, 0)=0`,
		account).Scan(&page.Unread); err != nil {
		return page, err
	}
	query := `SELECT n.id,max(n.cursor,coalesce(r.cursor,0)) AS changed,n.category,n.severity,n.title,n.description,n.resource,n.actor,n.route,n.timestamp_ms,n.active,
		coalesce(r.seen,0),coalesce(r.acknowledged,0),coalesce(r.dismissed,0)
		FROM notifications n LEFT JOIN notification_receipts r ON r.notification_id=n.id AND r.administrator_id=?`
	args := []any{account}
	if after == nil {
		query += " ORDER BY changed DESC LIMIT ?"
		args = append(args, notificationPageSize)
	} else {
		page.Next = *after
		query += " WHERE max(n.cursor,coalesce(r.cursor,0)) > ? ORDER BY changed LIMIT ?"
		args = append(args, *after, notificationPageSize+1)
	}
	rows, err := tx.QueryContext(ctx, query, args...)
	if err != nil {
		return page, err
	}
	defer rows.Close()
	for rows.Next() {
		if len(page.Events) == notificationPageSize {
			page.More = true
			break
		}
		var row notification
		var id int64
		if err := rows.Scan(&id, &row.Cursor, &row.Category, &row.Severity, &row.Title, &row.Description, &row.Resource,
			&row.Actor, &row.Route, &row.Timestamp, &row.Active, &row.Read, &row.Acknowledged, &row.Dismissed); err != nil {
			return page, err
		}
		row.ID = strconv.FormatInt(id, 10)
		row.ServerID = serverID
		page.Next = max(page.Next, row.Cursor)
		page.Events = append(page.Events, row)
	}
	if after == nil {
		for first, last := 0, len(page.Events)-1; first < last; first, last = first+1, last-1 {
			page.Events[first], page.Events[last] = page.Events[last], page.Events[first]
		}
	}
	return page, rows.Err()
}

var errNotificationRequired = errors.New("notification must remain available")

func (s *Store) notificationAction(ctx context.Context, account, id int64, action string) error {
	switch action {
	case "read_all":
		return s.markAllNotificationsRead(ctx, account)
	case "read", "acknowledge", "dismiss":
	default:
		return errNotificationRequired
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var active bool
	var severity string
	if err := tx.QueryRowContext(ctx, "SELECT active,severity FROM notifications WHERE id=?", id).Scan(&active, &severity); err != nil {
		return err
	}
	if action == "dismiss" && (active || severity != "info") {
		return errNotificationRequired
	}
	var alreadyDone bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM notification_receipts
		WHERE administrator_id=? AND notification_id=? AND seen=1 AND acknowledged>=? AND dismissed>=?)`,
		account, id, action == "acknowledge", action == "dismiss").Scan(&alreadyDone); err != nil || alreadyDone {
		return err
	}
	cursor, err := nextNotificationCursor(ctx, tx)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO notification_receipts(administrator_id,notification_id,seen,acknowledged,dismissed,cursor)
		VALUES (?,?,1,?,?,?) ON CONFLICT(administrator_id,notification_id) DO UPDATE SET
		seen=1, acknowledged=max(notification_receipts.acknowledged,excluded.acknowledged),
		dismissed=max(notification_receipts.dismissed,excluded.dismissed), cursor=excluded.cursor`,
		account, id, action == "acknowledge", action == "dismiss", cursor)
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) markAllNotificationsRead(ctx context.Context, account int64) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	const unread = `FROM notifications n LEFT JOIN notification_receipts r
		ON r.notification_id=n.id AND r.administrator_id=? WHERE coalesce(r.seen,0)=0`
	var count int64
	if err := tx.QueryRowContext(ctx, "SELECT count(*) "+unread, account).Scan(&count); err != nil || count == 0 {
		return err
	}
	var end int64
	if err := tx.QueryRowContext(ctx, `UPDATE notification_sequence SET cursor=cursor+? WHERE id=1 RETURNING cursor`, count).
		Scan(&end); err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO notification_receipts(administrator_id,notification_id,seen,cursor)
		SELECT ?,n.id,1,?+row_number() OVER (ORDER BY n.id) `+unread+`
		ON CONFLICT(administrator_id,notification_id) DO UPDATE SET seen=1,cursor=excluded.cursor`, account, end-count, account)
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (a *api) notificationRoutes(mux *http.ServeMux) {
	serverID := notificationServerID(a.ca)
	mux.HandleFunc("GET /api/v1/notifications", a.authenticated(func(w http.ResponseWriter, r *http.Request, account administrator, _ []byte) {
		query, err := url.ParseQuery(r.URL.RawQuery)
		var after *int64
		if len(query) != 0 || err != nil {
			if err != nil || len(query) != 1 || len(query["after"]) != 1 {
				apiError(w, http.StatusBadRequest, "invalid_query")
				return
			}
			raw := query.Get("after")
			value, err := strconv.ParseInt(raw, 10, 64)
			if err != nil || value < 0 || strconv.FormatInt(value, 10) != raw {
				apiError(w, http.StatusBadRequest, "invalid_query")
				return
			}
			after = &value
		}
		result, err := a.store.notificationList(r.Context(), account.ID, serverID, after)
		if err != nil {
			apiError(w, http.StatusInternalServerError, "server_error")
			return
		}
		reply(w, http.StatusOK, result)
	}))
	mux.HandleFunc("POST /api/v1/notifications/read", a.authenticated(func(w http.ResponseWriter, r *http.Request, account administrator, _ []byte) {
		typ, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
		var request struct {
			ID     string `json:"id"`
			Action string `json:"action"`
		}
		if typ != "application/json" || DecodeJSON(http.MaxBytesReader(w, r.Body, 512), &request) != nil {
			apiError(w, http.StatusBadRequest, "invalid_request")
			return
		}
		var id int64
		if request.Action != "read_all" {
			var err error
			id, err = strconv.ParseInt(request.ID, 10, 64)
			if err != nil || id <= 0 || strconv.FormatInt(id, 10) != request.ID {
				apiError(w, http.StatusBadRequest, "invalid_notification")
				return
			}
		} else if request.ID != "" {
			apiError(w, http.StatusBadRequest, "invalid_notification")
			return
		}
		switch err := a.store.notificationAction(r.Context(), account.ID, id, request.Action); {
		case errors.Is(err, sql.ErrNoRows):
			apiError(w, http.StatusNotFound, "notification_missing")
		case errors.Is(err, errNotificationRequired):
			apiError(w, http.StatusConflict, "notification_action_unavailable")
		case err != nil:
			apiError(w, http.StatusInternalServerError, "server_error")
		default:
			reply(w, http.StatusOK, map[string]bool{"saved": true})
		}
	}))
}
