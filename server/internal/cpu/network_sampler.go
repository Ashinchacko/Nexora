package cpu

import (
	"cmp"
	"slices"
	"time"
)

const maxNetworkInterfaces = 64

type NetworkSnapshot struct {
	TimestampMS int64              `json:"timestamp_ms"`
	Primary     int                `json:"primary_index"`
	Interfaces  []NetworkInterface `json:"interfaces"`
}

type NetworkHistory struct {
	HistoryWindow
	Index       int             `json:"index"`
	TimestampMS int64           `json:"timestamp_ms"`
	Samples     []NetworkSample `json:"samples"`
}

type NetworkSample struct {
	SampleAggregation
	TimestampMS int64    `json:"timestamp_ms"`
	Download    *float64 `json:"download_bytes_per_second"`
	Upload      *float64 `json:"upload_bytes_per_second"`
}

type networkObservation struct {
	index            int
	download, upload *float64
}

type networkInterfaceState struct {
	sinceMS       int64
	interfaceData NetworkInterface
}

// sampleNetwork runs under the sampler write lock. The reader supplies the
// primary and configured overlay first so the cap preserves both choices.
func (s *Sampler) sampleNetwork(interfaces []NetworkInterface, primary int, err error, nowMS, elapsedMS int64, elapsed time.Duration) []networkObservation {
	if err != nil {
		// Keep known interfaces for history queries. The empty current snapshot
		// also prevents deriving an interval across the failed read.
		s.currentNetwork = NetworkSnapshot{}
		return nil
	}
	limit := min(len(interfaces), maxNetworkInterfaces)
	current := NetworkSnapshot{TimestampMS: nowMS, Interfaces: make([]NetworkInterface, 0, limit)}
	active := make(map[int]networkInterfaceState, limit)
	points := make([]networkObservation, 0, limit)
	contiguous := elapsed > 0 && elapsed <= s.gapLimit() && elapsedMS > 0 && elapsedMS <= s.gapLimit().Milliseconds() &&
		s.currentNetwork.TimestampMS == nowMS-elapsedMS
	for _, iface := range interfaces {
		if len(current.Interfaces) == maxNetworkInterfaces {
			break
		}
		if _, duplicate := active[iface.Index]; duplicate || iface.Index <= 0 {
			continue
		}
		iface.Download, iface.Upload = nil, nil
		sinceMS := nowMS
		if old, ok := s.networkInterfaces[iface.Index]; ok && sameNetworkInterface(old.interfaceData, iface) {
			sinceMS = old.sinceMS
			if iface.identity == 0 {
				iface.identity = old.interfaceData.identity
			}
			if contiguous && old.interfaceData.Status != "down" && iface.Status != "down" {
				iface.Download = networkRate(old.interfaceData.Received, iface.Received, elapsed)
				iface.Upload = networkRate(old.interfaceData.Sent, iface.Sent, elapsed)
			}
		}
		current.Interfaces = append(current.Interfaces, iface)
		active[iface.Index] = networkInterfaceState{sinceMS, iface}
		points = append(points, networkObservation{iface.Index, iface.Download, iface.Upload})
	}
	if _, ok := active[primary]; ok {
		current.Primary = primary
	}
	slices.SortFunc(points, func(a, b networkObservation) int { return cmp.Compare(a.index, b.index) })
	s.currentNetwork, s.networkInterfaces = current, active
	return points
}

func sameNetworkInterface(previous, current NetworkInterface) bool {
	if previous.identity != 0 && current.identity != 0 {
		return previous.identity == current.identity
	}
	return previous.Name == current.Name && previous.Kind == current.Kind
}

func networkRate(previous, current *uint64, elapsed time.Duration) *float64 {
	if previous == nil || current == nil || *current < *previous {
		return nil
	}
	rate := float64(*current-*previous) / elapsed.Seconds()
	return &rate
}

func (s *Sampler) CurrentNetwork() NetworkSnapshot {
	s.mu.RLock()
	current := s.currentNetwork
	s.mu.RUnlock()
	current.Interfaces = slices.Clone(current.Interfaces)
	for i := range current.Interfaces {
		iface := &current.Interfaces[i]
		iface.Addresses = slices.Clone(iface.Addresses)
		iface.SpeedMbps = copyValue(iface.SpeedMbps)
		iface.Received = copyValue(iface.Received)
		iface.Sent = copyValue(iface.Sent)
		iface.Download = copyValue(iface.Download)
		iface.Upload = copyValue(iface.Upload)
	}
	return current
}

func (s *Sampler) NetworkHistory(index int, rangeName string) (NetworkHistory, bool) {
	window := rangeDuration(rangeName)
	if window == 0 {
		return NetworkHistory{}, false
	}
	s.mu.RLock()
	state, known := s.networkInterfaces[index]
	if !known {
		s.mu.RUnlock()
		return NetworkHistory{}, false
	}
	endMS, points := historyWindow(s, window, state.sinceMS, func(point observation) (*float64, *float64) {
		i, ok := slices.BinarySearchFunc(point.network, index, func(p networkObservation, target int) int {
			return cmp.Compare(p.index, target)
		})
		if !ok {
			return nil, nil
		}
		return point.network[i].download, point.network[i].upload
	})
	s.mu.RUnlock()
	points = downsample(points)
	samples := make([]NetworkSample, len(points))
	for i, point := range points {
		samples[i] = NetworkSample{TimestampMS: point.timestampMS, Download: copyValue(point.first), Upload: copyValue(point.second)}
	}
	return NetworkHistory{Index: index, TimestampMS: endMS, Samples: samples}, true
}
