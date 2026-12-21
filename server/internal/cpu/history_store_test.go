package cpu

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

func value(v float64) *float64 { return &v }

func TestPersistentHistoryWindowsAndReopen(t *testing.T) {
	ctx := context.Background()
	// Cross midnight in UTC at an exact second. All five windows query the
	// same physical readings and include both ends when history covers them.
	now := time.Date(2026, 12, 21, 0, 3, 0, 0, time.UTC)
	path := filepath.Join(t.TempDir(), "monitoring.sqlite")
	writer, err := OpenHistoryStore(path)
	if err != nil {
		t.Fatal(err)
	}
	for sec := 24 * 3600; sec >= 0; {
		var batch monitorBatch
		for len(batch.rows) < 6000 && sec >= 0 {
			at := now.Add(-time.Duration(sec) * time.Second).UnixMilli()
			v := value(10)
			if sec == 70 {
				v = value(100)
			}
			batch.rows = append(batch.rows, monitorRow{kind: monitorCPU, atMS: at,
				values: [maxHistoryLanes]*float64{v, value(48)}})
			sec--
		}
		if err := writer.save(ctx, batch, now.UnixMilli(), sec < 0); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	reader, err := OpenHistoryStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	reader.now = func() time.Time { return now }
	for _, tc := range []struct {
		label    string
		duration time.Duration
		cadence  int64
		want     int
	}{
		{"1m", time.Minute, 1000, 61},
		{"5m", 5 * time.Minute, 2000, 151},
		{"15m", 15 * time.Minute, 5000, 181},
		{"1h", time.Hour, 15000, 241},
		{"24h", 24 * time.Hour, 300000, 289},
	} {
		t.Run(tc.label, func(t *testing.T) {
			h, err := reader.CPUHistory(ctx, tc.label, 0, 0)
			if err != nil {
				t.Fatal(err)
			}
			if h.StartMS != now.Add(-tc.duration).UnixMilli() || h.EndMS != now.UnixMilli() || h.IntervalMS != tc.cadence {
				t.Fatalf("unexpected window %+v", h.HistoryWindow)
			}
			if len(h.Samples) != tc.want {
				t.Fatalf("got %d points, want %d", len(h.Samples), tc.want)
			}
			if h.EarliestMS == nil || *h.EarliestMS != now.Add(-24*time.Hour).UnixMilli() {
				t.Fatalf("unexpected earliest reading %v", h.EarliestMS)
			}
			var prev int64
			var recorded int64
			spike := false
			for _, sample := range h.Samples {
				if sample.TimestampMS <= prev || sample.TimestampMS < h.StartMS || sample.TimestampMS > h.EndMS ||
					sample.UtilizationPercent == nil || sample.GapBefore != 0 {
					t.Fatalf("invalid series sample %+v within %+v", sample, h.HistoryWindow)
				}
				if len(sample.MaxValues) != 0 && sample.MaxValues[0] != nil && *sample.MaxValues[0] == 100 {
					spike = true
				}
				recorded += sample.SampleCounts[0]
				prev = sample.TimestampMS
			}
			if recorded != int64(tc.duration/time.Second)+1 {
				t.Fatalf("valid samples = %d", recorded)
			}
			if tc.label != "1m" && !spike {
				t.Fatal("aggregating the window removed a CPU spike")
			}
		})
	}
	pastEnd := now.Add(-5 * time.Minute).UnixMilli()
	pastStart := pastEnd - (5 * time.Minute).Milliseconds()
	past, err := reader.CPUHistory(ctx, "5m", pastStart, pastEnd)
	if err != nil || past.StartMS != pastStart || past.EndMS != pastEnd || len(past.Samples) != 151 {
		t.Fatalf("bad past window %+v, %v", past.HistoryWindow, err)
	}
	tail, err := reader.CPUHistory(ctx, "5m", now.Add(-4*time.Second).UnixMilli(), 0)
	if err != nil || tail.StartMS != now.Add(-5*time.Minute).UnixMilli() || len(tail.Samples) != 4 {
		t.Fatalf("bad incremental window %+v (%d points), %v", tail.HistoryWindow, len(tail.Samples), err)
	}
	if _, err := reader.CPUHistory(ctx, "5m", pastStart+1, pastEnd); !errors.Is(err, ErrInvalidHistoryWindow) {
		t.Fatalf("invalid window was accepted: %v", err)
	}

	var pages, pageSize int64
	if err := reader.db.QueryRowContext(ctx, "PRAGMA page_count").Scan(&pages); err != nil {
		t.Fatal(err)
	}
	if err := reader.db.QueryRowContext(ctx, "PRAGMA page_size").Scan(&pageSize); err != nil {
		t.Fatal(err)
	}
	t.Logf("One 24-hour 1 Hz CPU and temperature series used %d MiB including rollups and indexes", pages*pageSize/1024/1024)
}

func TestPersistentHistoryRetentionGapsAndMissingLanes(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "monitoring.sqlite")
	store, err := OpenHistoryStore(path)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	now := time.Date(2026, 12, 21, 22, 0, 0, 0, time.UTC)
	store.now = func() time.Time { return now }
	past := now.Add(-48 * time.Hour)
	batch := monitorBatch{aliases: map[int]networkAlias{2: {index: 2, series: "physical-eth"}}}
	add := func(at time.Time, kind monitorKind, series string, values ...*float64) {
		row := monitorRow{kind: kind, series: series, atMS: at.UnixMilli()}
		copy(row.values[:], values)
		batch.rows = append(batch.rows, row)
	}
	add(now.Add(-8*24*time.Hour), monitorCPU, "", value(99))
	for i := 0; i <= 90; i++ {
		at := past.Add(time.Duration(i) * time.Second)
		if i < 24 || i > 44 {
			add(at, monitorCPU, "", value(20))
		}
	}
	add(now.Add(-21*time.Second), monitorCPU, "", value(0), value(39))
	add(now.Add(-20*time.Second), monitorCPU, "", nil, value(40))
	add(now.Add(-19*time.Second), monitorCPU, "", value(20), value(41))
	add(now.Add(-8*time.Second), monitorCPU, "", value(30), value(42))
	add(now.Add(-8*time.Second), monitorMemory, "", value(300), value(0), value(25))
	add(now.Add(-8*time.Second), monitorNetwork, "old-index-2", value(1000))
	add(now.Add(-7*time.Second), monitorNetwork, "physical-eth", value(0), value(12))
	add(now.Add(-6*time.Second), monitorStorage, "device", nil, value(300), value(90), value(43))
	if err := store.save(ctx, batch, now.UnixMilli(), true); err != nil {
		t.Fatal(err)
	}

	live, err := store.CPUHistory(ctx, "1m", 0, 0)
	if err != nil || len(live.Samples) != 4 {
		t.Fatalf("bad live sample results %+v, %v", live, err)
	}
	if live.EarliestMS == nil || *live.EarliestMS != past.UnixMilli() {
		t.Fatalf("collection retained expired readings: %v", live.EarliestMS)
	}
	if live.Samples[0].UtilizationPercent == nil || *live.Samples[0].UtilizationPercent != 0 ||
		live.Samples[1].UtilizationPercent != nil || live.Samples[2].GapBefore != 1 || live.Samples[3].GapBefore != 3 {
		t.Fatalf("missing and zero values or gaps were lost: %+v", live.Samples)
	}

	archived, err := store.CPUHistory(ctx, "5m", past.UnixMilli(), past.Add(5*time.Minute).UnixMilli())
	if err != nil || archived.IntervalMS != archiveIntervalMS || len(archived.Samples) != 6 {
		t.Fatalf("invalid archive result %+v, %v", archived, err)
	}
	if archived.Samples[2].GapBefore != 1 {
		t.Fatalf("archive lost the gap between adjacent nonempty buckets: %+v", archived.Samples)
	}

	memory, err := store.MemoryHistory(ctx, "1m", 0, 0)
	if err != nil || len(memory.Samples) != 1 || memory.Samples[0].SwapUsedBytes == nil ||
		*memory.Samples[0].SwapUsedBytes != 0 || memory.Samples[0].SwapUsagePercent != nil {
		t.Fatalf("bad memory results %+v, %v", memory, err)
	}
	network, err := store.NetworkHistory(ctx, 2, "1m", 0, 0)
	if err != nil || len(network.Samples) != 1 || network.Samples[0].Download == nil || *network.Samples[0].Download != 0 {
		t.Fatalf("ifindex reuse resolved to wrong series %+v, %v", network, err)
	}
	disk, err := store.StorageHistory(ctx, "device", "1m", 0, 0)
	if err != nil || len(disk.Samples) != 1 || disk.Samples[0].Read != nil || disk.Samples[0].UtilizationPercent == nil ||
		*disk.Samples[0].UtilizationPercent != 90 || disk.Samples[0].TemperatureCelsius == nil || *disk.Samples[0].TemperatureCelsius != 43 {
		t.Fatalf("bad disk results %+v, %v", disk, err)
	}
}
