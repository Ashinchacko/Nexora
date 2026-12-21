package cpu

import (
	"context"
	"errors"
	"testing"
	"time"
)

type samplerReader func() (Reading, error)

func (r samplerReader) Read() (Reading, error) { return r() }
func (r samplerReader) ReadMemory() Memory     { return Memory{} }

type memorySamplerReader struct {
	samplerReader
	memory *Memory
}

func (r memorySamplerReader) ReadMemory() Memory { return *r.memory }

func TestSamplerDeltasAndTopology(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	reading := Reading{
		Total: [8]uint64{100, 20, 30, 100, 100, 5, 5, 5},
		CPUs: map[int][8]uint64{
			8: {50, 10, 15, 50, 50, 2, 2, 2},
			2: {50, 10, 15, 50, 50, 3, 3, 3},
		},
		Temperatures: map[string]float64{"Package id 0": 36, "Package id 1": 48},
	}
	s := NewSampler(samplerReader(func() (Reading, error) { return reading, nil }))
	s.now = func() time.Time { return now }
	s.sample()
	first := s.Current()
	if first.TimestampMS != now.UnixMilli() || first.UtilizationPercent != nil || first.Threads[0].UtilizationPercent != nil {
		t.Fatalf("first sample = %+v, want timestamped baseline with null utilization", first)
	}
	assertMeasurement(t, first.PackageTemperatureCelsius, 48)
	if first.Processor.LogicalThreads != 2 || first.Threads[0].ID != 2 || first.Threads[1].ID != 8 {
		t.Fatalf("processor = %+v, threads = %+v, want sorted sparse IDs", first.Processor, first.Threads)
	}

	now = now.Add(sampleInterval)
	reading.Total = [8]uint64{110, 24, 38, 130, 120, 8, 7, 8}
	reading.CPUs = map[int][8]uint64{
		2: {60, 14, 23, 50, 50, 6, 5, 6},
		8: {50, 10, 15, 80, 70, 2, 2, 2},
	}
	s.sample()
	second := s.Current()
	assertMeasurement(t, second.UtilizationPercent, 37.5)
	assertMeasurement(t, second.Threads[0].UtilizationPercent, 100)
	assertMeasurement(t, second.Threads[1].UtilizationPercent, 0)
	*second.UtilizationPercent = 12
	*second.Threads[0].UtilizationPercent = 12
	assertMeasurement(t, s.Current().UtilizationPercent, 37.5)
	assertMeasurement(t, s.Current().Threads[0].UtilizationPercent, 100)

	now = now.Add(sampleInterval)
	reading.Total[0] += 20
	reading.CPUs = map[int][8]uint64{
		2: {61, 14, 23, 51, 50, 6, 5, 6},
		6: {1},
	}
	s.sample()
	replaced := s.Current()
	if replaced.UtilizationPercent != nil || replaced.Threads[1].ID != 6 || replaced.Threads[1].UtilizationPercent != nil {
		t.Fatalf("hotplug sample = %+v, want null aggregate and null for new CPU", replaced)
	}
	assertMeasurement(t, replaced.Threads[0].UtilizationPercent, 50)

	now = now.Add(sampleInterval)
	reading.Total = [8]uint64{1}
	reading.CPUs = map[int][8]uint64{2: {1}, 6: {1}}
	s.sample()
	reset := s.Current()
	if reset.UtilizationPercent != nil || reset.Threads[0].UtilizationPercent != nil || reset.Threads[1].UtilizationPercent != nil {
		t.Fatalf("reset sample = %+v, want null for decreased and unchanged counters", reset)
	}
}

func TestSamplerHistoryRecordsFailuresAndSuspend(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	var readErr error
	var counter uint64
	s := NewSampler(samplerReader(func() (Reading, error) {
		counter++
		counters := [8]uint64{counter}
		return Reading{Total: counters, CPUs: map[int][8]uint64{0: counters}, Temperatures: map[string]float64{"Package id 0": 41}}, readErr
	}))
	s.now = func() time.Time { return now }
	s.sample()
	now = now.Add(sampleInterval)
	s.sample()
	readErr = errors.New("read failed")
	now = now.Add(sampleInterval)
	s.sample()
	if s.Current().TimestampMS != 0 {
		t.Fatal("read failure retained current snapshot")
	}
	readErr = nil
	now = now.Add(sampleInterval)
	s.sample()
	now = now.Add(sampleInterval)
	s.sample()
	lastBeforeSuspend := now.UnixMilli()
	now = now.Add(20 * time.Second)
	s.sample()
	if s.Current().UtilizationPercent != nil {
		t.Fatal("first observation after a stall reported an interval")
	}

	history, ok := s.History("1m")
	if !ok || history.TimestampMS != now.UnixMilli() || len(history.Samples) != 7 {
		t.Fatalf("history = %+v, valid = %v", history, ok)
	}
	points := history.Samples
	for _, index := range []int{0, 2, 3, 5, 6} {
		if points[index].UtilizationPercent != nil {
			t.Errorf("usage at index %d should be null", index)
		}
	}
	for _, index := range []int{1, 4} {
		assertMeasurement(t, points[index].UtilizationPercent, 100)
	}
	if points[2].PackageTemperatureCelsius != nil || points[5].PackageTemperatureCelsius != nil || points[5].TimestampMS != lastBeforeSuspend+sampleInterval.Milliseconds() {
		t.Fatal("failure and missed interval should break both series")
	}
	assertMeasurement(t, points[3].PackageTemperatureCelsius, 41)
	assertMeasurement(t, points[6].PackageTemperatureCelsius, 41)
	*points[6].PackageTemperatureCelsius = 5
	assertMeasurement(t, s.Current().PackageTemperatureCelsius, 41)

	for _, name := range []string{"1m", "5m", "15m", "1h", "24h"} {
		if _, ok := s.History(name); !ok {
			t.Errorf("supported range %q rejected", name)
		}
	}
	if _, ok := s.History("day"); ok {
		t.Fatal("unsupported range accepted")
	}
}

func TestHottestPackageExcludesControlTemperatures(t *testing.T) {
	temperatures := map[string]float64{"Tctl": 73, "Tctl (hwmon2)": 79}
	if hottestPackage(temperatures) != nil {
		t.Fatal("a control temperature was reported as a package temperature")
	}
	temperatures["Tdie"] = 37
	temperatures["Package id 0"] = 43
	assertMeasurement(t, hottestPackage(temperatures), 43)
}

func TestCPUSelectedTemperatureUsesHighestCoreOnlyAsFallback(t *testing.T) {
	temperatures := map[string]float64{"Core 0": 51, "Core 1": 63, "Tctl": 71, "cpu_thermal": 59}
	got, source := cpuTemperatureReading(temperatures)
	if source != "core" || hottestPackage(temperatures) != nil {
		t.Fatalf("incorrect fallback source %q", source)
	}
	assertMeasurement(t, got, 63)
	temperatures["Package id 0"] = 56
	got, source = cpuTemperatureReading(temperatures)
	if source != "package" {
		t.Fatalf("incorrect preferred source %q", source)
	}
	assertMeasurement(t, got, 56)
}

func TestSamplerMemoryAndCPUFailuresAreIndependent(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	var cpuErr error
	var usedRAM int64 = 1024
	var zeroSwap int64
	memory := Memory{UsedBytes: &usedRAM, Swap: Swap{UsedBytes: &zeroSwap}}
	s := NewSampler(memorySamplerReader{
		samplerReader: func() (Reading, error) { return Reading{}, cpuErr },
		memory:        &memory,
	})
	s.now = func() time.Time { return now }
	s.sample()
	current := s.CurrentMemory()
	if current.TimestampMS != s.Current().TimestampMS || current.TimestampMS != now.UnixMilli() {
		t.Fatal("memory and CPU timestamps should come from the same sampling interval")
	}
	if current.Swap.UsedBytes == nil || *current.Swap.UsedBytes != 0 {
		t.Fatal("an observed zero must remain zero")
	}
	*current.UsedBytes = 42
	if *s.CurrentMemory().UsedBytes != usedRAM || usedRAM != 1024 {
		t.Fatal("editing a returned measurement altered sampler state")
	}

	cpuErr = errors.New("CPU read failed")
	memory.Swap = Swap{}
	now = now.Add(sampleInterval)
	s.sample()
	if s.Current().TimestampMS != 0 || s.CurrentMemory().TimestampMS != now.UnixMilli() {
		t.Fatal("missing CPU measurement affected current memory")
	}

	cpuErr = nil
	memory = Memory{}
	now = now.Add(sampleInterval)
	s.sample()
	if s.Current().TimestampMS != now.UnixMilli() || s.CurrentMemory().TimestampMS != 0 {
		t.Fatal("missing memory measurement affected current CPU")
	}

	memory = Memory{Swap: Swap{UsedBytes: &zeroSwap}}
	now = now.Add(20 * time.Second)
	s.sample()
	if s.CurrentMemory().TimestampMS != now.UnixMilli() {
		t.Fatal("swap-only observation was treated as unavailable")
	}
	history, ok := s.MemoryHistory("1m")
	if !ok || history.TimestampMS != now.UnixMilli() || len(history.Samples) != 5 {
		t.Fatalf("history = %+v, valid = %v, want five dated observations", history, ok)
	}
	points := history.Samples
	if points[0].SwapUsedBytes == nil || *points[0].SwapUsedBytes != 0 || points[1].UsedBytes == nil || *points[1].UsedBytes != 1024 || points[1].SwapUsedBytes != nil {
		t.Fatal("history lost an observed zero or a RAM reading with missing swap")
	}
	for _, missing := range points[2:4] {
		if missing.UsedBytes != nil || missing.SwapUsedBytes != nil {
			t.Fatal("failed and skipped samples must remain gaps")
		}
	}
	if points[4].UsedBytes != nil || points[4].SwapUsedBytes == nil || *points[4].SwapUsedBytes != 0 {
		t.Fatal("history lost a swap reading with missing RAM")
	}
	if _, ok := s.MemoryHistory("day"); ok {
		t.Fatal("unsupported memory range accepted")
	}
}

func TestMemoryHistoryPreservesByteExtremaAndGaps(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	s := NewSampler(nil)
	s.now = func() time.Time { return now }
	baseline := int64(1 << 53)
	peak := baseline + 1
	swap := int64(0)
	for i := range 600 {
		point := observation{timestampMS: now.UnixMilli(), used: &baseline, swapUsed: &swap}
		if i == 100 {
			point.used = &peak
		}
		if i == 140 {
			point.swapUsed = nil
		}
		s.append(point)
		now = now.Add(sampleInterval)
	}
	history, ok := s.MemoryHistory("1h")
	if !ok || len(history.Samples) > historyLimit {
		t.Fatalf("history points = %d, valid = %v", len(history.Samples), ok)
	}
	var foundPeak, foundGap bool
	for _, point := range history.Samples {
		foundPeak = foundPeak || (point.UsedBytes != nil && *point.UsedBytes == peak)
		foundGap = foundGap || (point.SwapUsedBytes == nil && point.UsedBytes != nil)
	}
	if !foundPeak || !foundGap {
		t.Fatal("downsampling lost an exact byte extremum or a swap-only gap")
	}
}

func TestSamplerRetentionWithFrequentGaps(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	value := 20.0
	s := NewSampler(nil)
	s.now = func() time.Time { return now }
	const stride = 5 * time.Second
	for elapsed := time.Duration(0); elapsed <= 2*historyRetention; elapsed += stride {
		s.append(observation{timestampMS: now.UnixMilli(), utilization: &value})
		if elapsed == 2*historyRetention {
			break
		}
		s.append(observation{timestampMS: now.Add(sampleInterval).UnixMilli()})
		now = now.Add(stride)
	}
	history, _ := s.History("24h")
	points := history.Samples
	if len(points) == 0 || len(points) > historyLimit {
		t.Fatalf("history response contains %d samples", len(points))
	}
	if points[0].TimestampMS != now.Add(-historyRetention).UnixMilli() || points[len(points)-1].TimestampMS != now.UnixMilli() {
		t.Fatal("history did not retain the latest 24 hours")
	}
	if s.count > historyCapacity || s.history[s.oldest].timestampMS < now.Add(-historyRetention).UnixMilli() {
		t.Fatalf("ring did not prune old entries, count = %d", s.count)
	}
}

func TestDownsamplePreservesGapsAndExtrema(t *testing.T) {
	const count = 1600
	points := make([]historyPoint[float64], count)
	for i := range points {
		ordinaryUsage, ordinaryTemp := 25.0, 39.0
		point := historyPoint[float64]{int64(i), &ordinaryUsage, &ordinaryTemp}
		if i%15 == 4 || i%15 == 7 {
			point.first = nil
		}
		if i%16 == 3 || i%16 == 6 {
			point.second = nil
		}
		points[i] = point
	}
	peakUsage, peakTemp := 98.0, 73.0
	points[420].first = &peakUsage
	points[780].second = &peakTemp
	result := downsample(points)
	if len(result) > historyLimit || result[0] != points[0] || result[len(result)-1] != points[len(points)-1] {
		t.Fatal("downsampling violated point cap or discarded endpoints")
	}
	usagePeak, tempPeak := false, false
	for i, point := range result {
		original := points[point.timestampMS]
		if (point.first != nil && point.first != original.first) ||
			(point.second != nil && point.second != original.second) {
			t.Fatalf("returned measurements are not original observations: %+v", point)
		}
		usagePeak = usagePeak || point.first == &peakUsage
		tempPeak = tempPeak || point.second == &peakTemp
		if i == 0 {
			continue
		}
		prior := result[i-1]
		if prior.timestampMS >= point.timestampMS {
			t.Fatalf("points out of order at index %d", i)
		}
		for _, omitted := range points[prior.timestampMS+1 : point.timestampMS] {
			if (prior.first != nil && point.first != nil && omitted.first == nil) ||
				(prior.second != nil && point.second != nil && omitted.second == nil) {
				t.Fatalf("retained interval %d through %d bridges a gap at %d", prior.timestampMS, point.timestampMS, omitted.timestampMS)
			}
		}
	}
	if !usagePeak || !tempPeak {
		t.Fatal("downsampling discarded extrema")
	}
}

func TestSamplerRunStopsAfterCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	called, done := make(chan struct{}), make(chan struct{})
	s := NewSampler(samplerReader(func() (Reading, error) {
		close(called)
		return Reading{}, errors.New("no fixture")
	}))
	go func() {
		s.Run(ctx)
		close(done)
	}()
	select {
	case <-called:
	case <-time.After(2 * time.Second):
		t.Fatal("sampler did not take an immediate reading")
	}
	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("sampler did not stop after cancellation")
	}
}

func assertMeasurement(t *testing.T, measured *float64, want float64) {
	t.Helper()
	if measured == nil {
		t.Fatalf("measurement is null, want %v", want)
	}
	if *measured != want {
		t.Fatalf("measurement = %v, want %v", *measured, want)
	}
}

func TestGenericTemperatureKeepsPackageAndCoreReadingsDistinct(t *testing.T) {
	reading := Reading{Temperatures: map[string]float64{"Core 0": 45, "Core 3": 52, "Tctl": 80}}
	s := NewSampler(samplerReader(func() (Reading, error) { return reading, nil }))
	s.sample()
	current := s.Current()
	if current.TemperatureSource != "core" || current.PackageTemperatureCelsius != nil {
		t.Fatalf("core-only temperature was mislabeled: %+v", current)
	}
	assertMeasurement(t, current.TemperatureCelsius, 52)
	history, _ := s.History("1m")
	if len(history.Samples) != 1 || history.Samples[0].PackageTemperatureCelsius != nil {
		t.Fatalf("core-only historical temperature was mislabeled: %+v", history)
	}
	assertMeasurement(t, history.Samples[0].TemperatureCelsius, 52)

	reading.Temperatures["Package id 0"] = 49
	selected, source := cpuTemperatureReading(reading.Temperatures)
	if source != "package" {
		t.Fatalf("failed to prefer package temperature, got %s", source)
	}
	assertMeasurement(t, selected, 49)
}
