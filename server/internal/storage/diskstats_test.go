package storage

import (
	"strings"
	"testing"
	"time"
)

func TestDiskstatsSectorRatesAndResets(t *testing.T) {
	const fixture = " 8  0 sda  3 0 100 8 4 0 300 14 0 40 67 0 0 0 0\n" +
		" 8 16 sdb  3 0 broken 8 4 0 300 14 0 40 67\n" +
		" 8 1 sda1  3 0 100 8\n" +
		"259 3 nvme0n1 0 0 0 0 0 0 0 0 0 0 0\n"
	counters, err := parseDiskstats(strings.NewReader(fixture))
	if err != nil || len(counters) != 2 {
		t.Fatalf("counters = %#v, err = %v", counters, err)
	}
	prior := counters["sda"]
	next := prior
	next.ReadSectors += 15
	next.WrittenSectors += 30
	read, write := Rates(prior, next, 2500*time.Millisecond)
	if read == nil || *read != 3072 || write == nil || *write != 6144 {
		t.Fatalf("expected 512-byte sectors and the actual duration: %v, %v", read, write)
	}
	empty := counters["nvme0n1"]
	read, write = Rates(empty, empty, time.Second)
	if read == nil || *read != 0 || write == nil || *write != 0 {
		t.Fatal("unchanged counters should produce measured zero")
	}
	replaced := next
	replaced.DiskSequence = 3
	for _, bad := range []Counters{replaced, empty, {Major: prior.Major, ReadSectors: 0, WrittenSectors: 0}} {
		if read, write := Rates(prior, bad, time.Second); read != nil || write != nil {
			t.Fatal("reset or a different device produced rates")
		}
	}
}
