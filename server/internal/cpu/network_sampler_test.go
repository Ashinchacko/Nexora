package cpu

import (
	"errors"
	"fmt"
	"testing"
	"time"
)

type networkSamplerReader struct {
	samplerReader
	interfaces []NetworkInterface
	primary    int
	err        error
	netbird    string
}

func (r *networkSamplerReader) ReadNetwork(netbird string) ([]NetworkInterface, int, error) {
	r.netbird = netbird
	return r.interfaces, r.primary, r.err
}

func TestNetworkSamplerRatesAndGaps(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	received, sent := uint64(1<<60), uint64(5000)
	reader := &networkSamplerReader{
		samplerReader: func() (Reading, error) { return Reading{}, errors.New("CPU read unavailable") },
		primary:       2,
		interfaces: []NetworkInterface{{
			Index: 2, Name: "enp2s0", Kind: "ethernet", Status: "up",
			Addresses: []string{"192.0.2.11/24"}, Received: &received, Sent: &sent,
		}},
	}
	s := NewSampler(reader, "netbird0")
	s.now = func() time.Time { return now }
	s.sample()
	first := s.CurrentNetwork()
	if first.TimestampMS != now.UnixMilli() || first.Primary != 2 || first.Interfaces[0].Download != nil || first.Interfaces[0].Upload != nil || reader.netbird != "netbird0" {
		t.Fatalf("first sample = %+v, configured overlay = %q", first, reader.netbird)
	}
	first.Interfaces[0].Addresses[0] = "changed"
	*first.Interfaces[0].Received = 0
	if current := s.CurrentNetwork().Interfaces[0]; *current.Received != received || current.Addresses[0] != "192.0.2.11/24" {
		t.Fatal("editing current network data mutated sampler state")
	}

	const elapsed = 3250123 * time.Microsecond
	now = now.Add(elapsed)
	nextReceived := received + 6500
	reader.interfaces[0].Received = &nextReceived
	s.sample()
	traffic := s.CurrentNetwork().Interfaces[0]
	assertMeasurement(t, traffic.Download, 6500/elapsed.Seconds())
	assertMeasurement(t, traffic.Upload, 0)

	now = now.Add(sampleInterval)
	resetReceived, increasedSent := uint64(1), sent+600
	reader.interfaces[0].Received, reader.interfaces[0].Sent = &resetReceived, &increasedSent
	s.sample()
	reset := s.CurrentNetwork().Interfaces[0]
	if reset.Download != nil {
		t.Fatal("counter reset returned a download rate")
	}
	assertMeasurement(t, reset.Upload, 200)

	reader.err = errors.New("network read unavailable")
	now = now.Add(sampleInterval)
	s.sample()
	if s.CurrentNetwork().TimestampMS != 0 {
		t.Fatal("network read failure kept current data available")
	}
	reader.err = nil
	now = now.Add(sampleInterval)
	s.sample()
	if recovered := s.CurrentNetwork().Interfaces[0]; recovered.Download != nil || recovered.Upload != nil {
		t.Fatal("recovery derived an interval across a failed network read")
	}
	now = now.Add(20 * time.Second)
	s.sample()
	if resumed := s.CurrentNetwork().Interfaces[0]; resumed.Download != nil || resumed.Upload != nil {
		t.Fatal("resumed sample derived an interval across suspend")
	}
	history, ok := s.NetworkHistory(2, "1m")
	if !ok || history.Index != 2 || history.TimestampMS != now.UnixMilli() || len(history.Samples) != 7 {
		t.Fatalf("network history = %+v, valid = %v", history, ok)
	}
	assertMeasurement(t, history.Samples[1].Download, 6500/elapsed.Seconds())
	for _, i := range []int{3, 4, 5, 6} {
		if point := history.Samples[i]; point.Download != nil || point.Upload != nil {
			t.Errorf("network history index %d should be a gap", i)
		}
	}
}

func TestNetworkSamplerSeparatesInterfaceLifetimes(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	received := uint64(100)
	reader := &networkSamplerReader{
		samplerReader: func() (Reading, error) { return Reading{}, nil },
		interfaces:    []NetworkInterface{{Index: 9, Name: "veth9", Kind: "bridge", Received: &received, identity: 10}},
	}
	s := NewSampler(reader)
	s.now = func() time.Time { return now }
	s.sample()
	now = now.Add(sampleInterval)
	nextReceived := uint64(400)
	reader.interfaces[0].Received = &nextReceived
	reader.interfaces[0].identity = 0 // Temporary lack of sysfs metadata.
	s.sample()
	assertMeasurement(t, s.CurrentNetwork().Interfaces[0].Download, 100)

	now = now.Add(sampleInterval)
	recreatedReceived := uint64(900)
	reader.interfaces[0].Received = &recreatedReceived
	reader.interfaces[0].identity = 11
	s.sample()
	history, ok := s.NetworkHistory(9, "1h")
	if !ok || len(history.Samples) != 1 || history.Samples[0].Download != nil {
		t.Fatalf("recreated interface retained earlier history: %+v, valid = %v", history, ok)
	}

	retained := reader.interfaces[0]
	reader.interfaces = nil
	now = now.Add(sampleInterval)
	s.sample()
	if _, ok := s.NetworkHistory(9, "1h"); ok {
		t.Fatal("removed interface still has a history endpoint")
	}
	reader.interfaces = []NetworkInterface{retained}
	now = now.Add(sampleInterval)
	s.sample()
	history, ok = s.NetworkHistory(9, "1h")
	if !ok || len(history.Samples) != 1 || history.Samples[0].TimestampMS != now.UnixMilli() {
		t.Fatalf("rediscovered interface reused old history: %+v, valid = %v", history, ok)
	}
}

func TestNetworkSamplerCapsInterfacesAndHistory(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	reader := &networkSamplerReader{
		samplerReader: func() (Reading, error) { return Reading{}, nil },
		primary:       100,
		interfaces:    []NetworkInterface{{Index: 100, Name: "enp2s0"}, {Index: 101, Name: "netbird0"}},
	}
	for i := 1; i <= maxNetworkInterfaces; i++ {
		reader.interfaces = append(reader.interfaces, NetworkInterface{Index: i, Name: fmt.Sprint("veth", i)})
	}
	s := NewSampler(reader, "netbird0")
	s.now = func() time.Time { return now }
	for i := range 350 {
		received := uint64(i)
		reader.interfaces[0].Received = &received
		s.sample()
		now = now.Add(sampleInterval)
	}
	current := s.CurrentNetwork()
	if len(current.Interfaces) != maxNetworkInterfaces || current.Primary != 100 || current.Interfaces[1].Index != 101 {
		t.Fatal("interface cap discarded the primary or overlay priority")
	}
	if _, ok := s.NetworkHistory(maxNetworkInterfaces, "1h"); ok {
		t.Fatal("history available for an interface excluded by the cap")
	}
	if _, ok := s.NetworkHistory(100, "day"); ok {
		t.Fatal("unsupported network history range accepted")
	}
	history, ok := s.NetworkHistory(100, "1h")
	if !ok || len(history.Samples) == 0 || len(history.Samples) > historyLimit {
		t.Fatalf("network history point count = %d, valid = %v", len(history.Samples), ok)
	}
}
