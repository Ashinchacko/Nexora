package cpu

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"syscall"
	"time"
)

const inventoryRefresh = 5 * time.Second

// The independent history worker reads counters every second. Processor
// attributes and interface addresses are part of the current snapshot API.
type historyReader struct {
	*Reader
	temperatureAt time.Time
	temperatures  map[string]float64
	networkAt     time.Time
	interfaces    []NetworkInterface
	primary       int
}

func (r *historyReader) Read() (Reading, error) {
	stats, err := os.ReadFile(filepath.Join(r.root, "proc/stat"))
	if err != nil {
		return Reading{}, err
	}
	reading, err := parseCPUStat(string(stats))
	if err != nil {
		return Reading{}, err
	}
	now := time.Now()
	if r.temperatureAt.IsZero() || now.Sub(r.temperatureAt) >= inventoryRefresh {
		r.temperatures = r.readCPUTemperatures()
		r.temperatureAt = now
	}
	reading.Temperatures = r.temperatures
	return reading, nil
}

func (r *historyReader) ReadNetwork(netbird string) ([]NetworkInterface, int, error) {
	now := time.Now()
	if now.Sub(r.networkAt) < inventoryRefresh {
		active := make([]NetworkInterface, 0, len(r.interfaces))
		for _, iface := range r.interfaces {
			dir := filepath.Join(r.root, "sys/class/net", iface.Name)
			info, err := os.Stat(dir)
			if err != nil {
				break
			}
			stat, ok := info.Sys().(*syscall.Stat_t)
			if !ok || uint64(stat.Ino) != iface.identity {
				break
			}
			iface.Received = networkCounter(filepath.Join(dir, "statistics/rx_bytes"))
			iface.Sent = networkCounter(filepath.Join(dir, "statistics/tx_bytes"))
			active = append(active, iface)
		}
		if len(active) == len(r.interfaces) {
			return active, r.primary, nil
		}
	}
	interfaces, primary, err := r.Reader.ReadNetwork(netbird)
	if err == nil {
		r.interfaces, r.primary, r.networkAt = interfaces, primary, now
	}
	return interfaces, primary, err
}

// Collect runs until its context is canceled. A dropped client or unavailable
// NetBird interface cannot interrupt sampling of the local machine.
func (h *HistoryStore) Collect(ctx context.Context, reader *Reader, netbird string, report func(error)) {
	fast := &historyReader{Reader: reader}
	sampler := &Sampler{
		reader: fast, networkReader: fast, storage: &storageCollector{reader: reader},
		netbird: netbird, now: time.Now, collectionPeriod: fastMonitoringPeriod,
	}
	bootID := readText(filepath.Join(reader.root, "proc/sys/kernel/random/boot_id"))
	ticker := time.NewTicker(fastMonitoringPeriod)
	defer ticker.Stop()

	batch := monitorBatch{aliases: make(map[int]networkAlias)}
	var lastSampleMS int64
	err := h.db.QueryRowContext(ctx, "SELECT coalesce((SELECT value FROM monitor_meta WHERE key='last_sample'),0)").Scan(&lastSampleMS)
	if err != nil && report != nil && ctx.Err() == nil {
		report(fmt.Errorf("read monitoring history checkpoint: %w", err))
	}
	var lastWrite, lastMaintenance, lastError time.Time
	flush := func(ctx context.Context, now time.Time) {
		maintenance := now.Sub(lastMaintenance) >= time.Minute
		if err := h.save(ctx, batch, bucketFloor(now.UnixMilli(), fastMonitoringPeriod.Milliseconds()), maintenance); err != nil {
			if report != nil && ctx.Err() == nil && now.Sub(lastError) > time.Minute {
				report(fmt.Errorf("persist monitoring history: %w", err))
				lastError = now
			}
			// Keep at most 30 seconds in memory during a sustained write failure.
			if !lastWrite.IsZero() && now.Sub(lastWrite) > 30*time.Second {
				batch.rows = batch.rows[:0]
				clear(batch.aliases)
			}
			if lastWrite.IsZero() {
				lastWrite = now
			}
			return
		}
		batch.rows = batch.rows[:0]
		batch.latestMS = 0
		clear(batch.aliases)
		lastWrite = now
		if maintenance {
			lastMaintenance = now
			_, _ = h.db.ExecContext(ctx, "PRAGMA incremental_vacuum(32)")
		}
	}

	for ctx.Err() == nil {
		sampler.sample()
		ts := bucketFloor(sampler.lastObservation.timestampMS, fastMonitoringPeriod.Milliseconds())
		if ts > lastSampleMS {
			batch.capture(sampler, reader, bootID, ts)
			lastSampleMS, batch.latestMS = ts, ts
		}
		now := time.Now()
		if now.Sub(lastWrite) >= 3*time.Second {
			flush(ctx, now)
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
	if len(batch.rows) > 0 {
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		flush(shutdown, time.Now())
	}
}

func (b *monitorBatch) capture(s *Sampler, reader *Reader, bootID string, ts int64) {
	point := s.lastObservation
	add := func(kind monitorKind, series string, first, second, third, fourth *float64) {
		if first != nil || second != nil || third != nil || fourth != nil {
			b.rows = append(b.rows, monitorRow{kind, series, ts, [maxHistoryLanes]*float64{first, second, third, fourth}})
		}
	}
	add(monitorCPU, "", point.utilization, point.temperature, point.packageTemperature, nil)
	mem := s.currentMemory
	add(monitorMemory, "", bytesAsFloat(point.used), bytesAsFloat(point.swapUsed),
		mem.UsagePercent, utilizationOfCapacity(mem.Swap.UsedBytes, mem.Swap.TotalBytes))
	for _, iface := range s.currentNetwork.Interfaces {
		series := networkSeries(reader, bootID, iface)
		b.aliases[iface.Index] = networkAlias{index: iface.Index, series: series}
		add(monitorNetwork, series, iface.Download, iface.Upload, nil, nil)
	}
	devices := make(map[string]StorageDevice, len(s.currentStorage.Devices))
	for _, device := range s.currentStorage.Devices {
		devices[device.ID] = device
	}
	for _, disk := range point.disks {
		device := devices[disk.id]
		var temperature *float64
		if device.Health != nil {
			temperature = device.Health.TemperatureC
		}
		add(monitorStorage, disk.id, disk.read, disk.write, storageUsagePercent(device), temperature)
	}
}

func networkSeries(reader *Reader, bootID string, iface NetworkInterface) string {
	// Physical interfaces survive ifindex reassignment. Virtual interfaces with
	// reused names belong to different lifetimes and must never share rates.
	identity := bootID + ":" + strconv.FormatUint(iface.identity, 10)
	if iface.Kind == "Ethernet" || iface.Kind == "Wi-Fi" {
		address := readText(filepath.Join(reader.root, "sys/class/net", iface.Name, "address"))
		if len(address) == 17 && address != "00:00:00:00:00:00" {
			identity = address
		}
	}
	return iface.Kind + ":" + iface.Name + ":" + identity
}

func bytesAsFloat(value *int64) *float64 {
	if value == nil {
		return nil
	}
	size := float64(*value)
	return &size
}

func utilizationOfCapacity(used, total *int64) *float64 {
	if used == nil || total == nil || *total <= 0 || *used < 0 || *used > *total {
		return nil
	}
	value := 100 * float64(*used) / float64(*total)
	return &value
}

func storageUsagePercent(device StorageDevice) *float64 {
	var used, total float64
	for _, fs := range device.Filesystems {
		if len(fs.Mounts) == 0 || utilizationOfCapacity(fs.UsedBytes, fs.TotalBytes) == nil {
			continue
		}
		used += float64(*fs.UsedBytes)
		total += float64(*fs.TotalBytes)
	}
	if total <= 0 {
		return nil
	}
	value := 100 * used / total
	return &value
}
