package cpu

import (
	"context"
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
	TimestampMS               int64       `json:"timestamp_ms"`
	UtilizationPercent        *float64    `json:"utilization_percent"`
	PackageTemperatureCelsius *float64    `json:"package_temperature_celsius"`
	Processor                 Processor   `json:"processor"`
	LoadAverage               LoadAverage `json:"load_average"`
	Threads                   []Thread    `json:"threads"`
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
	TimestampMS int64    `json:"timestamp_ms"`
	Samples     []Sample `json:"samples"`
}

type Sample struct {
	TimestampMS               int64    `json:"timestamp_ms"`
	UtilizationPercent        *float64 `json:"utilization_percent"`
	PackageTemperatureCelsius *float64 `json:"package_temperature_celsius"`
}

type Sampler struct {
	reader interface{ Read() (Reading, error) }
	now    func() time.Time
	runMu  sync.Mutex
	mu     sync.RWMutex

	previous Reading
	current  Snapshot
	lastMS   int64
	history  []Sample
	oldest   int
	count    int
}

func NewSampler(reader interface{ Read() (Reading, error) }) *Sampler {
	return &Sampler{reader: reader, now: time.Now, history: make([]Sample, historyCapacity)}
}

// Run collects an immediate baseline and samples until the context is canceled.
func (s *Sampler) Run(ctx context.Context) {
	if !s.runMu.TryLock() {
		return
	}
	defer s.runMu.Unlock()

	ticker := time.NewTicker(sampleInterval)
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

func (s *Sampler) sample() {
	reading, err := s.reader.Read()
	nowMS := s.now().UnixMilli()

	s.mu.Lock()
	defer s.mu.Unlock()
	if nowMS == s.lastMS {
		return
	}
	if s.lastMS != 0 && nowMS < s.lastMS {
		// A wall-clock correction invalidates ordering and the previous interval.
		clear(s.history)
		s.oldest = 0
		s.count = 0
		s.previous = Reading{}
	} else if s.lastMS != 0 && nowMS-s.lastMS > maxSampleDelay.Milliseconds() {
		// Unix timestamps expose sleep even when the monotonic clock stops.
		s.append(Sample{TimestampMS: s.lastMS + sampleInterval.Milliseconds()})
		s.previous = Reading{}
	}
	s.lastMS = nowMS
	if err != nil {
		s.previous = Reading{}
		s.current = Snapshot{}
		s.append(Sample{TimestampMS: nowMS})
		return
	}

	snapshot := Snapshot{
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
	s.append(Sample{nowMS, snapshot.UtilizationPercent, snapshot.PackageTemperatureCelsius})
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
	var hottest *float64
	for label, temperature := range temperatures {
		if label == "Tctl" || strings.HasPrefix(label, "Tctl (") {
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

func (s *Sampler) append(sample Sample) {
	cutoff := sample.TimestampMS - historyRetention.Milliseconds()
	for s.count > 0 && (s.count == historyCapacity || s.history[s.oldest].TimestampMS < cutoff) {
		s.history[s.oldest] = Sample{}
		s.oldest = (s.oldest + 1) % historyCapacity
		s.count--
	}
	s.history[(s.oldest+s.count)%historyCapacity] = sample
	s.count++
}

func (s *Sampler) History(rangeName string) (History, bool) {
	var window time.Duration
	switch rangeName {
	case "1m":
		window = time.Minute
	case "5m":
		window = 5 * time.Minute
	case "15m":
		window = 15 * time.Minute
	case "1h":
		window = time.Hour
	case "24h":
		window = historyRetention
	default:
		return History{}, false
	}

	s.mu.RLock()
	endMS := s.now().UnixMilli()
	startMS := endMS - window.Milliseconds()
	first := sort.Search(s.count, func(i int) bool {
		return s.history[(s.oldest+i)%historyCapacity].TimestampMS >= startMS
	})
	points := make([]Sample, 0, s.count-first+1)
	for i := first; i < s.count; i++ {
		point := s.history[(s.oldest+i)%historyCapacity]
		if point.TimestampMS > endMS {
			break
		}
		points = append(points, point)
	}
	if s.lastMS != 0 && endMS-s.lastMS > maxSampleDelay.Milliseconds() {
		gapMS := s.lastMS + sampleInterval.Milliseconds()
		if gapMS >= startMS {
			points = append(points, Sample{TimestampMS: gapMS})
		}
	}
	s.mu.RUnlock()

	points = downsample(points)
	for i := range points {
		points[i].UtilizationPercent = copyValue(points[i].UtilizationPercent)
		points[i].PackageTemperatureCelsius = copyValue(points[i].PackageTemperatureCelsius)
	}
	return History{TimestampMS: endMS, Samples: points}, true
}

func downsample(points []Sample) []Sample {
	if len(points) <= historyLimit {
		return points
	}
	// Select actual extrema and span endpoints. Reserve room to break the
	// line once between every pair whose intervening data includes a gap.
	const buckets = (historyLimit - 1) / (2 * 5)
	selected := make([]Sample, 1, historyLimit)
	selected[0] = points[0]
	previous := 0
	for b := 0; b < buckets; b++ {
		start := 1 + b*(len(points)-1)/buckets
		end := 1 + (b+1)*(len(points)-1)/buckets
		bucket := points[start:end]
		indices := make([]int, 0, 5)
		indices = appendExtrema(indices, bucket, func(p Sample) *float64 { return p.UtilizationPercent })
		indices = appendExtrema(indices, bucket, func(p Sample) *float64 { return p.PackageTemperatureCelsius })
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

func appendExtrema(indices []int, bucket []Sample, value func(Sample) *float64) []int {
	low, high := -1, -1
	var minValue, maxValue float64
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

func omittedGap(span []Sample) (Sample, bool) {
	left, right := span[0], span[len(span)-1]
	usageConnects := left.UtilizationPercent != nil && right.UtilizationPercent != nil
	temperatureConnects := left.PackageTemperatureCelsius != nil && right.PackageTemperatureCelsius != nil
	usage, temperature := false, false
	var marker Sample
	found := false
	for _, point := range span[1 : len(span)-1] {
		usage = usage || point.UtilizationPercent == nil
		temperature = temperature || point.PackageTemperatureCelsius == nil
		if !found && ((usageConnects && point.UtilizationPercent == nil) ||
			(temperatureConnects && point.PackageTemperatureCelsius == nil)) {
			marker, found = point, true
		}
	}
	// A single marker can represent missing readings for both series. Copy
	// the other measurement only if its series stayed continuous in the span.
	if usage {
		marker.UtilizationPercent = nil
	}
	if temperature {
		marker.PackageTemperatureCelsius = nil
	}
	return marker, found
}
