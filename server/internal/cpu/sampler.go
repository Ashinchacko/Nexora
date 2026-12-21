package cpu

import (
	"context"
	"maps"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	sampleInterval   = 3 * time.Second
	maxSampleDelay   = sampleInterval + sampleInterval/2
	historyRetention = 24 * time.Hour
	historyCapacity  = 2 * (int(historyRetention/sampleInterval) + 1)
	historyLimit     = 300
)

type Snapshot struct {
	TemperatureCelsius        *float64           `json:"temperature_celsius"`
	TemperatureSource         string             `json:"temperature_source,omitempty"`
	ThermalSensors            map[string]float64 `json:"thermal_sensors,omitempty"`
	TimestampMS               int64              `json:"timestamp_ms"`
	UtilizationPercent        *float64           `json:"utilization_percent"`
	PackageTemperatureCelsius *float64           `json:"package_temperature_celsius"`
	Processor                 Processor          `json:"processor"`
	LoadAverage               LoadAverage        `json:"load_average"`
	Threads                   []Thread           `json:"threads"`
}

type Processor struct {
	Model               *string  `json:"model"`
	PhysicalCores       *int     `json:"physical_cores"`
	LogicalThreads      int      `json:"logical_threads"`
	BaseFrequencyMHz    *float64 `json:"base_frequency_mhz"`
	CurrentFrequencyMHz *float64 `json:"current_frequency_mhz"`
}

type LoadAverage struct {
	OneMinute      *float64 `json:"1m"`
	FiveMinutes    *float64 `json:"5m"`
	FifteenMinutes *float64 `json:"15m"`
}

type Thread struct {
	ID                 int      `json:"id"`
	UtilizationPercent *float64 `json:"utilization_percent"`
}

type History struct {
	HistoryWindow
	TimestampMS int64    `json:"timestamp_ms"`
	Samples     []Sample `json:"samples"`
}

type Sample struct {
	SampleAggregation
	TemperatureCelsius        *float64 `json:"temperature_celsius"`
	TimestampMS               int64    `json:"timestamp_ms"`
	UtilizationPercent        *float64 `json:"utilization_percent"`
	PackageTemperatureCelsius *float64 `json:"package_temperature_celsius"`
}

type MemoryHistory struct {
	HistoryWindow
	TimestampMS int64          `json:"timestamp_ms"`
	Samples     []MemorySample `json:"samples"`
}

type MemorySample struct {
	SampleAggregation
	TimestampMS      int64    `json:"timestamp_ms"`
	UsedBytes        *int64   `json:"used_bytes"`
	SwapUsedBytes    *int64   `json:"swap_used_bytes"`
	UsagePercent     *float64 `json:"usage_percent"`
	SwapUsagePercent *float64 `json:"swap_usage_percent"`
}

type observation struct {
	timestampMS              int64
	utilization, temperature *float64
	packageTemperature       *float64
	used, swapUsed           *int64
	network                  []networkObservation
	disks                    []diskPoint
}

type telemetryReader interface {
	Read() (Reading, error)
	ReadMemory() Memory
}

type Sampler struct {
	reader         telemetryReader
	storage        *storageCollector
	currentStorage StorageSnapshot
	diskLifetimes  map[string]diskLife
	networkReader  interface {
		ReadNetwork(string) ([]NetworkInterface, int, error)
	}
	netbird string
	now     func() time.Time
	runMu   sync.Mutex
	mu      sync.RWMutex

	previous          Reading
	current           Snapshot
	currentMemory     Memory
	currentNetwork    NetworkSnapshot
	networkInterfaces map[int]networkInterfaceState
	sampledAt         time.Time
	lastMS            int64
	collectionPeriod  time.Duration
	lastObservation   observation
	history           []observation
	oldest            int
	count             int
}

func NewSampler(reader telemetryReader, netbird ...string) *Sampler {
	s := NewSnapshotSampler(reader, netbird...)
	s.history = make([]observation, historyCapacity)
	return s
}

// NewSnapshotSampler keeps only the current readings. Durable history has a
// separate collector and does not depend on the HTTPS service lifecycle.
func NewSnapshotSampler(reader telemetryReader, netbird ...string) *Sampler {
	s := &Sampler{reader: reader, now: time.Now}
	if r, ok := reader.(*Reader); ok {
		s.storage = &storageCollector{reader: r}
	}
	s.networkReader, _ = reader.(interface {
		ReadNetwork(string) ([]NetworkInterface, int, error)
	})
	if len(netbird) > 0 {
		s.netbird = netbird[0]
	}
	return s
}

// Run collects an immediate baseline and samples until the context is canceled.
func (s *Sampler) Run(ctx context.Context) {
	if !s.runMu.TryLock() {
		return
	}
	defer s.runMu.Unlock()

	ticker := time.NewTicker(s.period())
	defer ticker.Stop()
	for ctx.Err() == nil {
		s.sample()
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (s *Sampler) period() time.Duration {
	if s.collectionPeriod != 0 {
		return s.collectionPeriod
	}
	return sampleInterval
}

func (s *Sampler) gapLimit() time.Duration {
	return s.period() + s.period()/2
}

func (s *Sampler) sample() {
	var disks storageRead
	if s.storage != nil {
		disks = s.storage.read(s.now())
	}
	reading, err := s.reader.Read()
	memory := s.reader.ReadMemory()
	var interfaces []NetworkInterface
	var primary int
	var networkErr error
	if s.networkReader != nil {
		interfaces, primary, networkErr = s.networkReader.ReadNetwork(s.netbird)
	}
	now := s.now()
	nowMS := now.UnixMilli()

	s.mu.Lock()
	defer s.mu.Unlock()
	if nowMS == s.lastMS {
		return
	}
	elapsedMS := nowMS - s.lastMS
	elapsed := now.Sub(s.sampledAt)
	if s.lastMS != 0 && nowMS < s.lastMS {
		// A wall-clock correction invalidates ordering and the previous interval.
		clear(s.history)
		s.oldest = 0
		s.count = 0
		s.previous = Reading{}
		s.networkInterfaces = nil
		s.diskLifetimes = nil
		s.currentStorage = StorageSnapshot{}
	} else if s.lastMS != 0 && nowMS-s.lastMS > s.gapLimit().Milliseconds() {
		// Unix timestamps expose sleep even when the monotonic clock stops.
		s.append(observation{timestampMS: s.lastMS + s.period().Milliseconds()})
		s.previous = Reading{}
	}
	s.lastMS = nowMS
	s.sampledAt = now
	memory.TimestampMS = 0
	if memory != (Memory{}) {
		memory.TimestampMS = nowMS
	}
	s.currentMemory = memory
	point := observation{timestampMS: nowMS, used: memory.UsedBytes, swapUsed: memory.Swap.UsedBytes}
	if s.networkReader != nil {
		point.network = s.sampleNetwork(interfaces, primary, networkErr, nowMS, elapsedMS, elapsed)
	}
	if s.storage != nil {
		point.disks = s.sampleDisks(disks, nowMS, elapsedMS, elapsed)
	}
	if err != nil {
		s.previous = Reading{}
		s.current = Snapshot{}
		s.append(point)
		return
	}

	temperature, source := cpuTemperatureReading(reading.Temperatures)
	snapshot := Snapshot{
		TemperatureCelsius:        temperature,
		TemperatureSource:         source,
		ThermalSensors:            maps.Clone(reading.Temperatures),
		TimestampMS:               nowMS,
		PackageTemperatureCelsius: hottestPackage(reading.Temperatures),
		Processor: Processor{
			PhysicalCores:       copyValue(reading.PhysicalCores),
			LogicalThreads:      len(reading.CPUs),
			BaseFrequencyMHz:    copyValue(reading.BaseMHz),
			CurrentFrequencyMHz: copyValue(reading.CurrentMHz),
		},
		LoadAverage: LoadAverage{
			OneMinute:      copyValue(reading.Load[0]),
			FiveMinutes:    copyValue(reading.Load[1]),
			FifteenMinutes: copyValue(reading.Load[2]),
		},
		Threads: make([]Thread, 0, len(reading.CPUs)),
	}
	if reading.Model != "" {
		snapshot.Processor.Model = &reading.Model
	}

	// The aggregate interval requires the same set of online CPUs at both ends.
	sameCPUs := len(s.previous.CPUs) == len(reading.CPUs) && len(reading.CPUs) > 0
	for id, counters := range reading.CPUs {
		thread := Thread{ID: id}
		if previous, ok := s.previous.CPUs[id]; ok {
			thread.UtilizationPercent = utilization(previous, counters)
		} else {
			sameCPUs = false
		}
		snapshot.Threads = append(snapshot.Threads, thread)
	}
	slices.SortFunc(snapshot.Threads, func(a, b Thread) int { return a.ID - b.ID })
	if sameCPUs {
		snapshot.UtilizationPercent = utilization(s.previous.Total, reading.Total)
	}
	s.previous = Reading{Total: reading.Total, CPUs: reading.CPUs, Temperatures: reading.Temperatures}
	s.current = snapshot
	point.utilization = snapshot.UtilizationPercent
	point.temperature = snapshot.TemperatureCelsius
	point.packageTemperature = snapshot.PackageTemperatureCelsius
	s.append(point)
}

func utilization(previous, current [8]uint64) *float64 {
	var busy, idle float64
	for i, value := range current {
		if value < previous[i] {
			return nil
		}
		delta := float64(value - previous[i])
		if i == 3 || i == 4 { // idle and iowait
			idle += delta
		} else {
			busy += delta
		}
	}
	if busy+idle == 0 {
		return nil
	}
	percent := min(100, 100*busy/(busy+idle))
	return &percent
}

func hottestPackage(temperatures map[string]float64) *float64 {
	return hottestTemperature(temperatures, "package")
}

func cpuTemperatureSource(label string) string {
	if prefix, _, ok := strings.Cut(label, " ("); ok {
		label = prefix
	}
	switch {
	case strings.HasPrefix(label, "Package id "), label == "Tdie",
		strings.ReplaceAll(strings.ToLower(label), "_", "-") == "x86-pkg-temp":
		return "package"
	case strings.HasPrefix(label, "Core "):
		return "core"
	case cpuThermalType.MatchString(strings.ReplaceAll(strings.ToLower(label), "_", "-")):
		return "thermal_zone"
	}
	return ""
}

func cpuTemperatureReading(temperatures map[string]float64) (*float64, string) {
	for _, source := range []string{"package", "core", "thermal_zone"} {
		if value := hottestTemperature(temperatures, source); value != nil {
			return value, source
		}
	}
	return nil, ""
}

func hottestTemperature(temperatures map[string]float64, source string) *float64 {
	var hottest *float64
	for label, temperature := range temperatures {
		if cpuTemperatureSource(label) != source {
			continue
		}
		if hottest == nil || temperature > *hottest {
			hottest = &temperature
		}
	}
	return hottest
}

func copyValue[T any](value *T) *T {
	if value == nil {
		return nil
	}
	copy := *value
	return &copy
}

func (s *Sampler) Current() Snapshot {
	s.mu.RLock()
	current := s.current
	s.mu.RUnlock()
	current.UtilizationPercent = copyValue(current.UtilizationPercent)
	current.PackageTemperatureCelsius = copyValue(current.PackageTemperatureCelsius)
	current.TemperatureCelsius = copyValue(current.TemperatureCelsius)
	current.ThermalSensors = maps.Clone(current.ThermalSensors)
	current.Processor.Model = copyValue(current.Processor.Model)
	current.Processor.PhysicalCores = copyValue(current.Processor.PhysicalCores)
	current.Processor.BaseFrequencyMHz = copyValue(current.Processor.BaseFrequencyMHz)
	current.Processor.CurrentFrequencyMHz = copyValue(current.Processor.CurrentFrequencyMHz)
	current.LoadAverage.OneMinute = copyValue(current.LoadAverage.OneMinute)
	current.LoadAverage.FiveMinutes = copyValue(current.LoadAverage.FiveMinutes)
	current.LoadAverage.FifteenMinutes = copyValue(current.LoadAverage.FifteenMinutes)
	current.Threads = slices.Clone(current.Threads)
	for i := range current.Threads {
		current.Threads[i].UtilizationPercent = copyValue(current.Threads[i].UtilizationPercent)
	}
	return current
}

func (s *Sampler) CurrentMemory() Memory {
	s.mu.RLock()
	memory := s.currentMemory
	s.mu.RUnlock()
	memory.TotalBytes = copyValue(memory.TotalBytes)
	memory.UsedBytes = copyValue(memory.UsedBytes)
	memory.AvailableBytes = copyValue(memory.AvailableBytes)
	memory.FreeBytes = copyValue(memory.FreeBytes)
	memory.PageCacheBytes = copyValue(memory.PageCacheBytes)
	memory.BuffersBytes = copyValue(memory.BuffersBytes)
	memory.ApplicationsKernelBytes = copyValue(memory.ApplicationsKernelBytes)
	memory.UsagePercent = copyValue(memory.UsagePercent)
	memory.Swap.TotalBytes = copyValue(memory.Swap.TotalBytes)
	memory.Swap.UsedBytes = copyValue(memory.Swap.UsedBytes)
	memory.Swap.FreeBytes = copyValue(memory.Swap.FreeBytes)
	return memory
}

func (s *Sampler) append(point observation) {
	if len(s.history) == 0 {
		s.lastObservation = point
		return
	}
	cutoff := point.timestampMS - historyRetention.Milliseconds()
	for s.count > 0 && (s.count == historyCapacity || s.history[s.oldest].timestampMS < cutoff) {
		s.history[s.oldest] = observation{}
		s.oldest = (s.oldest + 1) % historyCapacity
		s.count--
	}
	s.history[(s.oldest+s.count)%historyCapacity] = point
	s.count++
}

func (s *Sampler) History(rangeName string) (History, bool) {
	window := rangeDuration(rangeName)
	if window == 0 {
		return History{}, false
	}
	packageTemperatures := make(map[int64]*float64)
	s.mu.RLock()
	endMS, points := historyWindow(s, window, 0, func(point observation) (*float64, *float64) {
		if point.packageTemperature != nil {
			packageTemperatures[point.timestampMS] = point.packageTemperature
		}
		return point.utilization, point.temperature
	})
	s.mu.RUnlock()
	points = downsample(points)
	samples := make([]Sample, len(points))
	for i, point := range points {
		samples[i] = Sample{
			TimestampMS:        point.timestampMS,
			UtilizationPercent: copyValue(point.first),
			TemperatureCelsius: copyValue(point.second),
		}
		if point.second != nil {
			samples[i].PackageTemperatureCelsius = copyValue(packageTemperatures[point.timestampMS])
		}
	}
	return History{TimestampMS: endMS, Samples: samples}, true
}

func (s *Sampler) MemoryHistory(rangeName string) (MemoryHistory, bool) {
	endMS, points, ok := historyPoints(s, rangeName, func(point observation) (*int64, *int64) {
		return point.used, point.swapUsed
	})
	if !ok {
		return MemoryHistory{}, false
	}
	samples := make([]MemorySample, len(points))
	for i, point := range points {
		samples[i] = MemorySample{TimestampMS: point.timestampMS, UsedBytes: copyValue(point.first), SwapUsedBytes: copyValue(point.second)}
	}
	return MemoryHistory{TimestampMS: endMS, Samples: samples}, true
}

type historyPoint[T int64 | float64] struct {
	timestampMS   int64
	first, second *T
}

func historyPoints[T int64 | float64](s *Sampler, rangeName string, values func(observation) (*T, *T)) (int64, []historyPoint[T], bool) {
	window := rangeDuration(rangeName)
	if window == 0 {
		return 0, nil, false
	}
	s.mu.RLock()
	endMS, points := historyWindow(s, window, 0, values)
	s.mu.RUnlock()
	return endMS, downsample(points), true
}

func rangeDuration(rangeName string) time.Duration {
	switch rangeName {
	case "1m":
		return time.Minute
	case "5m":
		return 5 * time.Minute
	case "15m":
		return 15 * time.Minute
	case "1h":
		return time.Hour
	case "24h":
		return historyRetention
	default:
		return 0
	}
}

// historyWindow requires the sampler read lock while projecting the shared ring.
func historyWindow[T int64 | float64](s *Sampler, window time.Duration, minimumMS int64, values func(observation) (*T, *T)) (int64, []historyPoint[T]) {
	endMS := s.now().UnixMilli()
	startMS := max(minimumMS, endMS-window.Milliseconds())
	first := sort.Search(s.count, func(i int) bool {
		return s.history[(s.oldest+i)%historyCapacity].timestampMS >= startMS
	})
	points := make([]historyPoint[T], 0, s.count-first+1)
	for i := first; i < s.count; i++ {
		point := s.history[(s.oldest+i)%historyCapacity]
		if point.timestampMS > endMS {
			break
		}
		firstValue, secondValue := values(point)
		points = append(points, historyPoint[T]{point.timestampMS, firstValue, secondValue})
	}
	if s.lastMS != 0 && endMS-s.lastMS > maxSampleDelay.Milliseconds() {
		gapMS := s.lastMS + s.period().Milliseconds()
		if gapMS >= startMS {
			points = append(points, historyPoint[T]{timestampMS: gapMS})
		}
	}
	return endMS, points
}

func downsample[T int64 | float64](points []historyPoint[T]) []historyPoint[T] {
	if len(points) <= historyLimit {
		return points
	}
	// Select actual extrema and span endpoints. Reserve room to break the
	// line once between every pair whose intervening data includes a gap.
	const buckets = (historyLimit - 1) / (2 * 5)
	selected := make([]historyPoint[T], 1, historyLimit)
	selected[0] = points[0]
	previous := 0
	for b := 0; b < buckets; b++ {
		start := 1 + b*(len(points)-1)/buckets
		end := 1 + (b+1)*(len(points)-1)/buckets
		bucket := points[start:end]
		indices := make([]int, 0, 5)
		indices = appendExtrema(indices, bucket, func(p historyPoint[T]) *T { return p.first })
		indices = appendExtrema(indices, bucket, func(p historyPoint[T]) *T { return p.second })
		indices = append(indices, len(bucket)-1)
		slices.Sort(indices)
		for _, i := range slices.Compact(indices) {
			index := start + i
			if gap, ok := omittedGap(points[previous : index+1]); ok {
				selected = append(selected, gap)
			}
			selected = append(selected, points[index])
			previous = index
		}
	}
	return selected
}

func appendExtrema[T int64 | float64](indices []int, bucket []historyPoint[T], value func(historyPoint[T]) *T) []int {
	low, high := -1, -1
	var minValue, maxValue T
	for i, point := range bucket {
		measurement := value(point)
		if measurement == nil {
			continue
		}
		if low == -1 || *measurement < minValue {
			low, minValue = i, *measurement
		}
		if high == -1 || *measurement > maxValue {
			high, maxValue = i, *measurement
		}
	}
	if low >= 0 {
		indices = append(indices, low, high)
	}
	return indices
}

func omittedGap[T int64 | float64](span []historyPoint[T]) (historyPoint[T], bool) {
	left, right := span[0], span[len(span)-1]
	firstConnects := left.first != nil && right.first != nil
	secondConnects := left.second != nil && right.second != nil
	firstMissing, secondMissing := false, false
	var marker historyPoint[T]
	found := false
	for _, point := range span[1 : len(span)-1] {
		firstMissing = firstMissing || point.first == nil
		secondMissing = secondMissing || point.second == nil
		if !found && ((firstConnects && point.first == nil) ||
			(secondConnects && point.second == nil)) {
			marker, found = point, true
		}
	}
	// A single marker can represent missing readings for both series. Copy
	// the other measurement only if its series stayed continuous in the span.
	if firstMissing {
		marker.first = nil
	}
	if secondMissing {
		marker.second = nil
	}
	return marker, found
}
