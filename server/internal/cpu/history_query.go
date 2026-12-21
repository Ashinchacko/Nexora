package cpu

import (
	"context"
	"database/sql"
	"errors"
	"math"
	"strings"
)

var ErrInvalidHistoryWindow = errors.New("invalid monitoring history window")

// TimestampMS on the enclosing response remains the window's end for older clients.
type HistoryWindow struct {
	StartMS    int64  `json:"window_start_ms,omitempty"`
	EndMS      int64  `json:"window_end_ms,omitempty"`
	EarliestMS *int64 `json:"earliest_timestamp_ms"`
	IntervalMS int64  `json:"interval_ms,omitempty"`
}

// Each bit in GapBefore corresponds to a metric lane in the resource's sample.
// Extrema retain peaks when the main value is an average of several readings.
type SampleAggregation struct {
	GapBefore    uint8      `json:"gap_before,omitempty"`
	SampleCounts []int64    `json:"sample_counts,omitempty"`
	MinValues    []*float64 `json:"min_values,omitempty"`
	MaxValues    []*float64 `json:"max_values,omitempty"`
}

type metricAggregate struct {
	count           int64
	sum, low, high  float64
	firstMS, lastMS int64
	gap             bool
}

type bucketAggregate struct {
	lanes [maxHistoryLanes]metricAggregate
	atMS  int64
}

type historyRecord struct {
	atMS      int64
	values    [maxHistoryLanes]*float64
	aggregate SampleAggregation
}

func bucketFloor(ms, interval int64) int64 { return ms - ms%interval }

func bucketCeil(ms, interval int64) int64 {
	return bucketFloor(ms+interval-1, interval)
}

func historyInterval(name string) int64 {
	switch name {
	case "1m":
		return 1000
	case "5m":
		return 2000
	case "15m":
		return 5000
	case "1h":
		return 15000
	case "24h":
		return 300000
	default:
		return 0
	}
}

func queryWindow(name string, fromMS, toMS, nowMS int64) (HistoryWindow, error) {
	length := rangeDuration(name).Milliseconds()
	if length == 0 || fromMS < 0 || toMS < 0 {
		return HistoryWindow{}, ErrInvalidHistoryWindow
	}
	end := nowMS
	if toMS != 0 {
		if toMS > nowMS || toMS-length <= 0 || fromMS != toMS-length {
			return HistoryWindow{}, ErrInvalidHistoryWindow
		}
		end = toMS
	}
	if fromMS > end {
		return HistoryWindow{}, ErrInvalidHistoryWindow
	}
	return HistoryWindow{StartMS: end - length, EndMS: end, IntervalMS: historyInterval(name)}, nil
}

func (h *HistoryStore) CPUHistory(ctx context.Context, name string, fromMS, toMS int64) (History, error) {
	window, points, err := h.query(ctx, monitorCPU, "", 0, name, fromMS, toMS)
	result := History{HistoryWindow: window, TimestampMS: window.EndMS, Samples: make([]Sample, 0, len(points))}
	for _, p := range points {
		result.Samples = append(result.Samples, Sample{SampleAggregation: p.aggregate,
			TimestampMS: p.atMS, UtilizationPercent: p.values[0], TemperatureCelsius: p.values[1], PackageTemperatureCelsius: p.values[2]})
	}
	return result, err
}

func (h *HistoryStore) MemoryHistory(ctx context.Context, name string, fromMS, toMS int64) (MemoryHistory, error) {
	window, points, err := h.query(ctx, monitorMemory, "", 0, name, fromMS, toMS)
	result := MemoryHistory{HistoryWindow: window, TimestampMS: window.EndMS, Samples: make([]MemorySample, 0, len(points))}
	for _, p := range points {
		result.Samples = append(result.Samples, MemorySample{SampleAggregation: p.aggregate, TimestampMS: p.atMS,
			UsedBytes: historyBytes(p.values[0]), SwapUsedBytes: historyBytes(p.values[1]),
			UsagePercent: p.values[2], SwapUsagePercent: p.values[3]})
	}
	return result, err
}

func historyBytes(value *float64) *int64 {
	if value == nil || *value < 0 || *value >= float64(math.MaxInt64) {
		return nil
	}
	result := int64(math.Round(*value))
	return &result
}

func (h *HistoryStore) NetworkHistory(ctx context.Context, index int, name string, fromMS, toMS int64) (NetworkHistory, error) {
	window, points, err := h.query(ctx, monitorNetwork, "", index, name, fromMS, toMS)
	result := NetworkHistory{HistoryWindow: window, Index: index, TimestampMS: window.EndMS, Samples: make([]NetworkSample, 0, len(points))}
	for _, p := range points {
		result.Samples = append(result.Samples, NetworkSample{SampleAggregation: p.aggregate, TimestampMS: p.atMS,
			Download: p.values[0], Upload: p.values[1]})
	}
	return result, err
}

func (h *HistoryStore) StorageHistory(ctx context.Context, id, name string, fromMS, toMS int64) (StorageHistory, error) {
	window, points, err := h.query(ctx, monitorStorage, id, 0, name, fromMS, toMS)
	result := StorageHistory{HistoryWindow: window, ID: id, TimestampMS: window.EndMS, Samples: make([]StorageSample, 0, len(points))}
	for _, p := range points {
		result.Samples = append(result.Samples, StorageSample{SampleAggregation: p.aggregate, TimestampMS: p.atMS,
			Read: p.values[0], Write: p.values[1], UtilizationPercent: p.values[2], TemperatureCelsius: p.values[3]})
	}
	return result, err
}

func (h *HistoryStore) query(ctx context.Context, kind monitorKind, series string, index int, name string, fromMS, toMS int64) (HistoryWindow, []historyRecord, error) {
	nowMS := h.now().UnixMilli()
	window, err := queryWindow(name, fromMS, toMS, nowMS)
	if err != nil {
		return window, nil, err
	}

	tx, err := h.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return window, nil, err
	}
	defer tx.Rollback()

	if kind == monitorNetwork {
		err := tx.QueryRowContext(ctx, "SELECT series FROM monitor_network_series WHERE ifindex=?", index).Scan(&series)
		if errors.Is(err, sql.ErrNoRows) {
			return window, nil, nil
		}
		if err != nil {
			return window, nil, err
		}
	}

	oldest := bucketFloor(nowMS-archiveRetention.Milliseconds(), archiveIntervalMS)
	earliest, err := earliestReading(ctx, tx, kind, series, oldest, nowMS)
	if err != nil || earliest == nil {
		return window, nil, err
	}
	window.EarliestMS = earliest
	rawBefore, err := historyMeta(ctx, tx, "raw_before")
	if err != nil {
		return window, nil, err
	}
	archiveBefore, err := historyMeta(ctx, tx, "archive_before")
	if err != nil {
		return window, nil, err
	}
	start := max(window.StartMS, oldest)
	end := window.EndMS + 1
	if start >= end {
		return window, nil, nil
	}
	useRecentRollups := window.IntervalMS >= archiveIntervalMS
	if start < rawBefore && *earliest < rawBefore {
		window.IntervalMS = max(window.IntervalMS, archiveIntervalMS)
	}
	if toMS == 0 && fromMS > start {
		// Revisit the last bucket and its predecessor so callers can replace
		// provisional averages and gap markers with their completed values.
		start = max(start, bucketFloor(fromMS, window.IntervalMS)-window.IntervalMS)
	}

	archiveStart := bucketCeil(start, archiveIntervalMS)
	archiveEnd := min(archiveBefore, bucketFloor(end, archiveIntervalMS))
	if !useRecentRollups {
		archiveEnd = min(archiveEnd, rawBefore)
	}
	aggregator := historyAggregator{interval: window.IntervalMS}
	readRaw := func(low, high int64) error {
		return readRawWindow(ctx, tx, kind, series, max(low, rawBefore), high, aggregator.add)
	}
	if archiveStart < archiveEnd {
		if err := readRaw(start, archiveStart); err != nil {
			return window, nil, err
		}
		if err := readArchivedWindow(ctx, tx, kind, series, archiveStart, archiveEnd, aggregator.add); err != nil {
			return window, nil, err
		}
		start = archiveEnd
	}
	if err := readRaw(start, end); err != nil {
		return window, nil, err
	}
	aggregator.finish()
	return window, aggregator.points, nil
}

func earliestReading(ctx context.Context, tx *sql.Tx, kind monitorKind, series string, start, end int64) (*int64, error) {
	var earliest sql.NullInt64
	err := tx.QueryRowContext(ctx, `
		SELECT min(first_ms) FROM (
			SELECT min(ts_ms) AS first_ms FROM monitor_raw WHERE kind=? AND series=? AND ts_ms BETWEEN ? AND ?
			UNION ALL
			SELECT (SELECT first_ms FROM monitor_rollup WHERE kind=? AND series=? AND bucket_ms BETWEEN ? AND ?
				AND first_ms <= ? ORDER BY bucket_ms LIMIT 1)
		)`, kind, series, start, end, kind, series, start, end, end).Scan(&earliest)
	if err != nil || !earliest.Valid {
		return nil, err
	}
	return &earliest.Int64, nil
}

func readRawWindow(ctx context.Context, tx *sql.Tx, kind monitorKind, series string, start, end int64, add func(int64, [maxHistoryLanes]metricAggregate)) error {
	if start >= end {
		return nil
	}
	rows, err := tx.QueryContext(ctx, `SELECT ts_ms,a,b,c,d FROM monitor_raw
		WHERE kind=? AND series=? AND ts_ms>=? AND ts_ms<? ORDER BY ts_ms`, kind, series, start, end)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var at int64
		var values [maxHistoryLanes]sql.NullFloat64
		if err := rows.Scan(&at, &values[0], &values[1], &values[2], &values[3]); err != nil {
			return err
		}
		var lanes [maxHistoryLanes]metricAggregate
		for i, value := range values {
			if value.Valid {
				lanes[i] = metricAggregate{count: 1, sum: value.Float64, low: value.Float64,
					high: value.Float64, firstMS: at, lastMS: at}
			}
		}
		add(at, lanes)
	}
	return rows.Err()
}

var readArchiveSQL = func() string {
	columns := []string{"bucket_ms"}
	for _, lane := range laneColumns {
		columns = append(columns, lane+"_count", lane+"_sum", lane+"_min", lane+"_max", lane+"_first", lane+"_last")
	}
	return "SELECT " + strings.Join(columns, ", ") + " FROM monitor_rollup WHERE kind=? AND series=? AND bucket_ms>=? AND bucket_ms<? ORDER BY bucket_ms"
}()

func readArchivedWindow(ctx context.Context, tx *sql.Tx, kind monitorKind, series string, start, end int64, add func(int64, [maxHistoryLanes]metricAggregate)) error {
	rows, err := tx.QueryContext(ctx, readArchiveSQL, kind, series, start, end)
	if err != nil {
		return err
	}
	defer rows.Close()
	var bucket int64
	var lanes [maxHistoryLanes]metricAggregate
	var first, last [maxHistoryLanes]sql.NullInt64
	var sum, low, high [maxHistoryLanes]sql.NullFloat64
	args := []any{&bucket}
	for i := range lanes {
		args = append(args, &lanes[i].count, &sum[i], &low[i], &high[i], &first[i], &last[i])
	}
	for rows.Next() {
		if err := rows.Scan(args...); err != nil {
			return err
		}
		at := bucket
		for i := range lanes {
			lane := &lanes[i]
			lane.firstMS, lane.lastMS = first[i].Int64, last[i].Int64
			lane.sum, lane.low, lane.high = sum[i].Float64, low[i].Float64, high[i].Float64
			lane.gap = lane.count > 0 && (lane.lastMS-lane.firstMS)/fastMonitoringPeriod.Milliseconds()+1 > lane.count
			at = max(at, lane.lastMS)
		}
		add(at, lanes)
	}
	return rows.Err()
}

type historyAggregator struct {
	interval int64
	key      int64
	bucket   bucketAggregate
	priorMS  [maxHistoryLanes]int64
	points   []historyRecord
}

func (a *historyAggregator) add(at int64, lanes [maxHistoryLanes]metricAggregate) {
	key := bucketFloor(at, a.interval)
	if a.key != key {
		a.finish()
		a.bucket = bucketAggregate{}
		a.key = key
	}
	a.bucket.atMS = at
	for i, lane := range lanes {
		if lane.count == 0 {
			continue
		}
		current := &a.bucket.lanes[i]
		if current.count == 0 {
			*current = lane
			continue
		}
		current.count += lane.count
		current.sum += lane.sum
		current.low, current.high = min(current.low, lane.low), max(current.high, lane.high)
		current.gap = current.gap || lane.gap || lane.firstMS-current.lastMS > fastMonitoringPeriod.Milliseconds()
		current.lastMS = lane.lastMS
	}
}

func (a *historyAggregator) finish() {
	if a.bucket.atMS <= 0 {
		return
	}
	result := historyRecord{atMS: a.bucket.atMS}
	var low, high [maxHistoryLanes]*float64
	var samples [maxHistoryLanes]int64
	spread := false
	for i, metric := range a.bucket.lanes {
		if metric.count == 0 {
			continue
		}
		samples[i] = metric.count
		value := metric.sum / float64(metric.count)
		result.values[i] = &value
		if metric.low != metric.high {
			minimum, maximum := metric.low, metric.high
			low[i], high[i] = &minimum, &maximum
			spread = true
		}
		if a.priorMS[i] > 0 && (metric.gap || metric.firstMS-a.priorMS[i] > fastMonitoringPeriod.Milliseconds()) {
			result.aggregate.GapBefore |= 1 << i
		}
		a.priorMS[i] = metric.lastMS
	}
	if spread {
		result.aggregate.MinValues = low[:]
		result.aggregate.MaxValues = high[:]
	}
	result.aggregate.SampleCounts = samples[:]
	a.points = append(a.points, result)
}
