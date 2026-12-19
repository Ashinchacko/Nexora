package cpu

import (
	"encoding/json"
	"reflect"
	"testing"
)

func TestReadMemoryUsesProcFixture(t *testing.T) {
	root := t.TempDir()
	reader := NewReader(root)
	if got := reader.ReadMemory(); got != (Memory{}) {
		t.Fatalf("missing meminfo returned %+v", got)
	}
	writeCPUFixture(t, root, map[string]string{"proc/meminfo": "MemTotal: 8192 kB\n"})
	got := reader.ReadMemory()
	if got.TimestampMS <= 0 || got.TotalBytes == nil || *got.TotalBytes != 8*1024*1024 || got.UsedBytes != nil {
		t.Fatalf("unexpected timestamp or values: %+v", got)
	}
}

func TestParseMeminfo(t *testing.T) {
	kib := func(k int64) *int64 {
		value := k * 1024
		return &value
	}
	percent := func(value float64) *float64 { return &value }
	const maxKiB = 9_007_199_254_740_991
	tests := []struct {
		name string
		data string
		want Memory
	}{
		{
			name: "large page cache and active swap",
			data: "MemTotal: 16384 kB\nMemFree:\t1000 kB\nMemAvailable: 12000 kB\nBuffers: 256 kB\n" +
				"Cached: 10000 kB\nSReclaimable: 1200 kB\nShmem: 700 kB\nSwapCached: 55 kB\n" +
				"SwapTotal: 4096 kB\nSwapFree: 3072 kB\nHugePages_Total: 0\n",
			want: Memory{
				TotalBytes: kib(16384), UsedBytes: kib(4384), AvailableBytes: kib(12000), FreeBytes: kib(1000),
				PageCacheBytes: kib(10500), BuffersBytes: kib(256), ApplicationsKernelBytes: kib(4628),
				UsagePercent: percent(26.7578125), Swap: Swap{TotalBytes: kib(4096), UsedBytes: kib(1024), FreeBytes: kib(3072)},
			},
		},
		{
			name: "high usage and zero swap",
			data: "MemTotal: 16384 kB\nMemAvailable: 256 kB\nMemFree: 0 kB\nBuffers: 0 kB\n" +
				"Cached: 20 kB\nSReclaimable: 0 kB\nShmem: 20 kB\nSwapTotal: 0 kB\nSwapFree: 0 kB\n",
			want: Memory{
				TotalBytes: kib(16384), UsedBytes: kib(16128), AvailableBytes: kib(256), FreeBytes: kib(0),
				PageCacheBytes: kib(0), BuffersBytes: kib(0), ApplicationsKernelBytes: kib(16384),
				UsagePercent: percent(98.4375), Swap: Swap{TotalBytes: kib(0), UsedBytes: kib(0), FreeBytes: kib(0)},
			},
		},
		{
			name: "missing values do not become zero",
			data: "MemTotal: 8 kB\nMemFree: 3 kB\nBuffers: 1 kB\nCached: 6 kB\nSwapTotal: 0 kB\n",
			want: Memory{TotalBytes: kib(8), FreeBytes: kib(3), BuffersBytes: kib(1), Swap: Swap{TotalBytes: kib(0)}},
		},
		{
			name: "inconsistent totals and negative fields",
			data: "MemTotal: 16 kB\nMemAvailable: 17 kB\nMemFree: -1 kB\nBuffers: 18 kB\n" +
				"Cached: 3 kB\nSReclaimable: 1 kB\nShmem: 5 kB\nSwapTotal: 8 kB\nSwapFree: 9 kB\n",
			want: Memory{TotalBytes: kib(16), Swap: Swap{TotalBytes: kib(8)}},
		},
		{
			name: "invalid unit, extra tokens, duplicate field and malformed number",
			data: "MemTotal: 64 kB\nMemTotal: 65 kB\nMemFree: 1 MB\nBuffers: 6 kB extra\nSwapFree: zero kB\n",
		},
		{
			name: "positive total required for utilization",
			data: "MemTotal: 0 kB\nMemAvailable: 0 kB\nMemFree: 0 kB\n",
			want: Memory{AvailableBytes: kib(0), FreeBytes: kib(0)},
		},
		{
			name: "applications and kernel estimate cannot be negative",
			data: "MemTotal: 10 kB\nMemAvailable: 5 kB\nMemFree: 4 kB\nBuffers: 3 kB\n" +
				"Cached: 4 kB\nSReclaimable: 0 kB\nShmem: 0 kB\n",
			want: Memory{
				TotalBytes: kib(10), UsedBytes: kib(5), AvailableBytes: kib(5), FreeBytes: kib(4),
				PageCacheBytes: kib(4), BuffersBytes: kib(3), UsagePercent: percent(50),
			},
		},
		{
			name: "conversion and final cache overflow are unavailable",
			data: "MemTotal: 9007199254740992 kB\nMemAvailable: 14 kB\n" +
				"Cached: 9007199254740991 kB\nSReclaimable: 2 kB\nShmem: 1 kB\nSwapTotal: 18446744073709551616 kB\n",
			want: Memory{AvailableBytes: kib(14)},
		},
		{
			name: "cache within range after shared memory subtraction",
			data: "MemTotal: 9007199254740991 kB\nMemAvailable: 9007199254740991 kB\nMemFree: 0 kB\nBuffers: 0 kB\n" +
				"Cached: 9007199254740991 kB\nSReclaimable: 2 kB\nShmem: 3 kB\n",
			want: Memory{
				TotalBytes: kib(maxKiB), UsedBytes: kib(0), AvailableBytes: kib(maxKiB), FreeBytes: kib(0),
				PageCacheBytes: kib(maxKiB - 1), BuffersBytes: kib(0), ApplicationsKernelBytes: kib(1), UsagePercent: percent(0),
			},
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got := parseMeminfo(tt.data)
			if !reflect.DeepEqual(got, tt.want) {
				actual, _ := json.Marshal(got)
				expected, _ := json.Marshal(tt.want)
				t.Fatalf("got %s, want %s", actual, expected)
			}
		})
	}
}
