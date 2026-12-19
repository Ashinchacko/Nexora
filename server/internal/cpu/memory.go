package cpu

import (
	"math"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type Memory struct {
	TimestampMS             int64    `json:"timestamp_ms"`
	TotalBytes              *int64   `json:"total_bytes"`
	UsedBytes               *int64   `json:"used_bytes"`
	AvailableBytes          *int64   `json:"available_bytes"`
	FreeBytes               *int64   `json:"free_bytes"`
	PageCacheBytes          *int64   `json:"page_cache_bytes"`
	BuffersBytes            *int64   `json:"buffers_bytes"`
	ApplicationsKernelBytes *int64   `json:"applications_kernel_bytes"`
	UsagePercent            *float64 `json:"usage_percent"`
	Swap                    Swap     `json:"swap"`
}

type Swap struct {
	TotalBytes *int64 `json:"total_bytes"`
	UsedBytes  *int64 `json:"used_bytes"`
	FreeBytes  *int64 `json:"free_bytes"`
}

func (r *Reader) ReadMemory() Memory {
	data, err := os.ReadFile(filepath.Join(r.root, "proc/meminfo"))
	if err != nil {
		return Memory{}
	}
	memory := parseMeminfo(string(data))
	memory.TimestampMS = time.Now().UnixMilli()
	return memory
}

func parseMeminfo(data string) Memory {
	values := make(map[string]*int64)
	for line := range strings.Lines(data) {
		key, value, ok := strings.Cut(strings.TrimSpace(line), ":")
		if !ok {
			continue
		}
		switch key {
		case "MemTotal", "MemAvailable", "MemFree", "Buffers", "Cached", "SReclaimable", "Shmem", "SwapTotal", "SwapFree":
			if _, duplicate := values[key]; duplicate {
				values[key] = nil
			} else {
				values[key] = parseMemoryBytes(value)
			}
		}
	}

	total := values["MemTotal"]
	if total != nil && *total == 0 {
		total = nil
	}
	memory := Memory{
		TotalBytes:     total,
		AvailableBytes: memoryWithinTotal(values["MemAvailable"], total),
		FreeBytes:      memoryWithinTotal(values["MemFree"], total),
		BuffersBytes:   memoryWithinTotal(values["Buffers"], total),
		PageCacheBytes: memoryWithinTotal(memoryPageCache(values["Cached"], values["SReclaimable"], values["Shmem"]), total),
		Swap: Swap{
			TotalBytes: values["SwapTotal"],
			FreeBytes:  memoryWithinTotal(values["SwapFree"], values["SwapTotal"]),
		},
	}
	memory.UsedBytes = memoryAfterSubtracting(total, memory.AvailableBytes)
	if memory.UsedBytes != nil {
		percent := float64(*memory.UsedBytes) / float64(*total) * 100
		memory.UsagePercent = &percent
	}
	memory.ApplicationsKernelBytes = memoryAfterSubtracting(total, memory.FreeBytes, memory.BuffersBytes, memory.PageCacheBytes)
	memory.Swap.UsedBytes = memoryAfterSubtracting(memory.Swap.TotalBytes, memory.Swap.FreeBytes)
	return memory
}

func parseMemoryBytes(text string) *int64 {
	fields := strings.Fields(text)
	if len(fields) != 2 || fields[1] != "kB" {
		return nil
	}
	kib, err := strconv.ParseUint(fields[0], 10, 64)
	if err != nil || kib > math.MaxInt64/1024 {
		return nil
	}
	bytes := int64(kib * 1024)
	return &bytes
}

func memoryPageCache(cached, reclaimable, shared *int64) *int64 {
	if cached == nil || reclaimable == nil || shared == nil {
		return nil
	}
	// Adding two nonnegative int64 values fits in uint64, even if the sum
	// temporarily exceeds int64 before accounting for shared memory.
	sum := uint64(*cached) + uint64(*reclaimable)
	if uint64(*shared) > sum {
		return nil
	}
	sum -= uint64(*shared)
	if sum > math.MaxInt64 {
		return nil
	}
	cache := int64(sum)
	return &cache
}

func memoryWithinTotal(value, total *int64) *int64 {
	if value != nil && total != nil && *value > *total {
		return nil
	}
	return value
}

func memoryAfterSubtracting(total *int64, deductions ...*int64) *int64 {
	if total == nil {
		return nil
	}
	remaining := *total
	for _, deduction := range deductions {
		if deduction == nil || *deduction > remaining {
			return nil
		}
		remaining -= *deduction
	}
	return &remaining
}
