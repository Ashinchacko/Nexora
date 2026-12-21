package cpu

import (
	"context"
	"database/sql"
	"fmt"
	"net/url"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

const (
	fastMonitoringPeriod = time.Second
	archiveIntervalMS    = int64(15000)
	rawRetention         = 24 * time.Hour
	archiveRetention     = 7 * 24 * time.Hour
	maxHistoryLanes      = 4
)

type monitorKind int

const (
	monitorCPU monitorKind = iota
	monitorMemory
	monitorNetwork
	monitorStorage
)

type monitorRow struct {
	kind   monitorKind
	series string
	atMS   int64
	values [maxHistoryLanes]*float64
}

type networkAlias struct {
	index  int
	series string
}

type monitorBatch struct {
	rows     []monitorRow
	aliases  map[int]networkAlias
	latestMS int64
}

type HistoryStore struct {
	db  *sql.DB
	now func() time.Time
}

var laneColumns = [maxHistoryLanes]string{"a", "b", "c", "d"}

func OpenHistoryStore(path string) (*HistoryStore, error) {
	file, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	dsn := (&url.URL{Scheme: "file", Path: filepath.ToSlash(file)}).String()
	db, err := sql.Open("sqlite", dsn+"?_pragma=busy_timeout(3000)&_pragma=synchronous(FULL)&_pragma=journal_size_limit(8388608)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	rollupColumns := []string{"kind INTEGER NOT NULL", "series TEXT NOT NULL", "bucket_ms INTEGER NOT NULL", "first_ms INTEGER NOT NULL"}
	for _, lane := range laneColumns {
		rollupColumns = append(rollupColumns, lane+"_count INTEGER NOT NULL", lane+"_sum REAL", lane+"_min REAL",
			lane+"_max REAL", lane+"_first INTEGER", lane+"_last INTEGER")
	}
	rollupColumns = append(rollupColumns, "PRIMARY KEY(kind,series,bucket_ms)")
	_, err = db.Exec(`
		PRAGMA auto_vacuum=INCREMENTAL;
		PRAGMA journal_mode=WAL;
		CREATE TABLE IF NOT EXISTS monitor_raw (
			kind INTEGER NOT NULL, series TEXT NOT NULL, ts_ms INTEGER NOT NULL,
			a REAL, b REAL, c REAL, d REAL, PRIMARY KEY(kind,series,ts_ms)
		) WITHOUT ROWID;
		CREATE INDEX IF NOT EXISTS monitor_raw_expiry ON monitor_raw(ts_ms);
		CREATE TABLE IF NOT EXISTS monitor_rollup (` + strings.Join(rollupColumns, ", ") + `) WITHOUT ROWID;
		CREATE INDEX IF NOT EXISTS monitor_rollup_expiry ON monitor_rollup(bucket_ms);
		CREATE TABLE IF NOT EXISTS monitor_meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
		CREATE TABLE IF NOT EXISTS monitor_network_series (
			ifindex INTEGER PRIMARY KEY, series TEXT NOT NULL, last_ms INTEGER NOT NULL
		);
	`)
	if err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("open monitoring history: %w", err)
	}
	return &HistoryStore{db: db, now: time.Now}, nil
}

func (h *HistoryStore) Close() error { return h.db.Close() }

func (h *HistoryStore) save(ctx context.Context, batch monitorBatch, nowMS int64, maintain bool) error {
	tx, err := h.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	if len(batch.rows) > 0 {
		write, err := tx.PrepareContext(ctx, `INSERT OR IGNORE INTO monitor_raw VALUES (?,?,?,?,?,?,?)`)
		if err != nil {
			return err
		}
		defer write.Close()
		for _, row := range batch.rows {
			if _, err := write.ExecContext(ctx, row.kind, row.series, row.atMS, row.values[0], row.values[1], row.values[2], row.values[3]); err != nil {
				return err
			}
		}
	}

	if len(batch.aliases) > 0 {
		write, err := tx.PrepareContext(ctx, `INSERT INTO monitor_network_series VALUES (?,?,?)
			ON CONFLICT(ifindex) DO UPDATE SET series=excluded.series,last_ms=excluded.last_ms
			WHERE excluded.last_ms >= monitor_network_series.last_ms`)
		if err != nil {
			return err
		}
		defer write.Close()
		for _, alias := range batch.aliases {
			if _, err := write.ExecContext(ctx, alias.index, alias.series, nowMS); err != nil {
				return err
			}
		}
	}

	if batch.latestMS > 0 {
		if _, err := tx.ExecContext(ctx, `INSERT INTO monitor_meta VALUES ('last_sample',?)
			ON CONFLICT(key) DO UPDATE SET value=max(monitor_meta.value,excluded.value)`, batch.latestMS); err != nil {
			return err
		}
	}
	if maintain {
		if err := maintainHistory(ctx, tx, nowMS); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func historyMeta(ctx context.Context, tx *sql.Tx, key string) (int64, error) {
	var ms int64
	err := tx.QueryRowContext(ctx, "SELECT coalesce((SELECT value FROM monitor_meta WHERE key=?),0)", key).Scan(&ms)
	return ms, err
}

func archiveExpression() string {
	archiveMS := strconv.FormatInt(archiveIntervalMS, 10)
	columns := []string{"kind", "series", "(ts_ms / " + archiveMS + ") * " + archiveMS + " AS bucket", "min(ts_ms)"}
	for _, lane := range laneColumns {
		columns = append(columns, "count("+lane+")", "sum("+lane+")", "min("+lane+")", "max("+lane+")",
			"min(CASE WHEN "+lane+" IS NOT NULL THEN ts_ms END)", "max(CASE WHEN "+lane+" IS NOT NULL THEN ts_ms END)")
	}
	return "INSERT OR REPLACE INTO monitor_rollup SELECT " + strings.Join(columns, ", ") +
		" FROM monitor_raw WHERE ts_ms >= ? AND ts_ms < ? GROUP BY kind,series,bucket"
}

var archiveSQL = archiveExpression()

func maintainHistory(ctx context.Context, tx *sql.Tx, nowMS int64) error {
	before := bucketFloor(nowMS-archiveIntervalMS, archiveIntervalMS)
	previous, err := historyMeta(ctx, tx, "archive_before")
	if err != nil {
		return err
	}
	if before <= previous {
		return nil
	}
	oldest := bucketFloor(nowMS-archiveRetention.Milliseconds(), archiveIntervalMS)
	if _, err := tx.ExecContext(ctx, archiveSQL, max(previous, oldest), before); err != nil {
		return err
	}
	rawBefore := bucketFloor(nowMS-rawRetention.Milliseconds(), archiveIntervalMS)
	for _, step := range []struct {
		query string
		args  []any
	}{
		{"INSERT OR REPLACE INTO monitor_meta VALUES ('archive_before',?),('raw_before',?)", []any{before, rawBefore}},
		{"DELETE FROM monitor_raw WHERE ts_ms < ?", []any{rawBefore}},
		{"DELETE FROM monitor_rollup WHERE bucket_ms < ?", []any{oldest}},
		{"DELETE FROM monitor_network_series WHERE last_ms < ?", []any{oldest}},
	} {
		if _, err := tx.ExecContext(ctx, step.query, step.args...); err != nil {
			return err
		}
	}
	return nil
}
