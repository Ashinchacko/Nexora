package cpu

import (
	"encoding/binary"
	"reflect"
	"syscall"
	"testing"
)

func TestReadNetworkInventory(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/net/lo/ifindex":                  "1\n",
		"sys/class/net/lo-backup/ifindex":           "2\n",
		"sys/class/net/lo-backup/type":              "772\n",
		"sys/class/net/eth0/ifindex":                "3\n",
		"sys/class/net/eth0/type":                   "1\n",
		"sys/class/net/eth0/flags":                  "0x1003\n",
		"sys/class/net/eth0/operstate":              "up\n",
		"sys/class/net/eth0/speed":                  "1000\n",
		"sys/class/net/eth0/statistics/rx_bytes":    "18446744073709551615\n",
		"sys/class/net/eth0/statistics/tx_bytes":    "0\n",
		"sys/class/net/eth1/ifindex":                "4\n",
		"sys/class/net/eth1/type":                   "1\n",
		"sys/class/net/eth1/operstate":              "down\n",
		"sys/class/net/eth1/speed":                  "1000\n",
		"sys/class/net/overlay/ifindex":             "5\n",
		"sys/class/net/overlay/operstate":           "unknown\n",
		"sys/class/net/overlay/carrier":             "1\n",
		"sys/class/net/overlay/speed":               "10000\n",
		"sys/class/net/overlay/statistics/rx_bytes": "-1\n",
		"sys/class/net/overlay/statistics/tx_bytes": "18446744073709551616\n",
		"sys/class/net/overlay-alt/ifindex":         "6\n",
		"sys/class/net/overlay-alt/operstate":       "unknown\n",
		"sys/class/net/br0/ifindex":                 "7\n",
		"sys/class/net/br0/operstate":               "up\n",
		"sys/class/net/br0/bridge/forward_delay":    "1500\n",
		"sys/class/net/br0/speed":                   "10000\n",
		"sys/class/net/wlan0/ifindex":               "8\n",
		"sys/class/net/wlan0/operstate":             "up\n",
		"sys/class/net/wlan0/wireless/status":       "0\n",
		"sys/class/net/veth0/ifindex":               "9\n",
		"sys/class/net/veth0/type":                  "1\n",
		"sys/class/net/veth0/operstate":             "up\n",
		"sys/class/net/veth0/speed":                 "10000\n",
		"sys/class/net/eth0.100/ifindex":            "10\n",
		"sys/class/net/eth0.100/type":               "1\n",
		"sys/class/net/eth0.100/operstate":          "up\n",
		"sys/class/net/eth0.100/speed":              "1000\n",
		"sys/class/net/gone/ifindex":                "bad\n",
		"proc/net/route": "Iface Destination Gateway Flags RefCnt Use Metric Mask MTU Window IRTT\n" +
			"eth1 00000000 0100000A 0003 0 0 10 00000000 0 0 0\n" +
			"overlay 00000000 00000000 0001 0 0 20 00000000 0 0 0\n" +
			"wlan0 00000000 0100000A 0003 0 0 300 00000000 0 0 0\n" +
			"eth0 00000000 0100000A 0003 0 0 100 00000000 0 0 0\n",
	})
	links := map[int]nativeNetworkLink{
		3:  {name: "eth0"},
		5:  {name: "overlay", flags: syscall.IFF_UP, kind: "tun"},
		6:  {name: "overlay-alt", flags: syscall.IFF_UP, kind: "wireguard"},
		9:  {name: "veth0", flags: syscall.IFF_UP, kind: "veth"},
		10: {name: "eth0.100", flags: syscall.IFF_UP, kind: "vlan"},
	}
	addresses := map[int][]string{
		3: {"10.0.0.20/24", "fe80::20/64"},
		5: {"100.79.0.2/16"},
	}
	got, primary, err := NewReader(root).readNetwork("overlay", links, addresses)
	if err != nil || primary != 3 {
		t.Fatalf("primary = %d, err = %v", primary, err)
	}
	wantNames := []string{"eth0", "overlay", "br0", "eth0.100", "eth1", "overlay-alt", "veth0", "wlan0"}
	wantTypes := []string{"Ethernet", "NetBird", "Bridge", "VLAN", "Ethernet", "WireGuard", "Virtual Ethernet", "Wi-Fi"}
	wantStatuses := []string{"up", "up", "up", "up", "down", "unknown", "up", "up"}
	if len(got) != len(wantNames) {
		t.Fatalf("unexpected interfaces: %+v", got)
	}
	for i, iface := range got {
		if iface.Name != wantNames[i] || iface.Kind != wantTypes[i] || iface.Status != wantStatuses[i] || iface.identity == 0 {
			t.Errorf("unexpected interface at index %d: %+v", i, iface)
		}
		if i > 0 && iface.SpeedMbps != nil {
			t.Errorf("unexpected speed for %s: %d", iface.Name, *iface.SpeedMbps)
		}
	}
	if got[0].SpeedMbps == nil || *got[0].SpeedMbps != 1000 ||
		got[0].Received == nil || *got[0].Received != ^uint64(0) || got[0].Sent == nil || *got[0].Sent != 0 ||
		!reflect.DeepEqual(got[0].Addresses, addresses[3]) || !reflect.DeepEqual(got[1].Addresses, addresses[5]) ||
		got[1].Received != nil || got[1].Sent != nil {
		t.Fatalf("unexpected Ethernet or NetBird readings: %+v, %+v", got[0], got[1])
	}
}

func TestReadNetworkIPv6FallbackAndMissingInventory(t *testing.T) {
	root := t.TempDir()
	reader := NewReader(root)
	if _, _, err := reader.ReadNetwork("wt0"); err == nil {
		t.Fatal("missing inventory should return an error")
	}
	const zero = "00000000000000000000000000000000"
	writeCPUFixture(t, root, map[string]string{
		"sys/class/net/enp1/ifindex": "20\n",
		"sys/class/net/enp2/ifindex": "21\n",
		"proc/net/route":             "enp1 00000000 0100000A 0201 0 0 0 00000000 0 0 0\n",
		"proc/net/ipv6_route": zero + " 00 " + zero + " 00 " + zero + " 00000400 00000000 00000000 00000001 enp1\n" +
			zero + " 00 " + zero + " 00 " + zero + " 000000fe 00000000 00000000 00000001 enp2\n",
	})
	got, primary, err := reader.ReadNetwork("wt0")
	if err != nil || primary != 21 || len(got) != 2 || got[0].Index != 21 {
		t.Fatalf("got interfaces %+v, primary %d, error %v", got, primary, err)
	}
	writeCPUFixture(t, root, map[string]string{"proc/net/ipv6_route": "malformed\n"})
	if _, primary, err := reader.ReadNetwork("wt0"); err != nil || primary != 0 {
		t.Fatalf("primary = %d, err = %v with no valid default routes", primary, err)
	}
}

func TestNetworkNetlinkAttributes(t *testing.T) {
	appendAttribute := func(data []byte, kind uint16, value []byte) []byte {
		length := 4 + len(value)
		attr := make([]byte, (length+3)&^3)
		binary.NativeEndian.PutUint16(attr[:2], uint16(length))
		binary.NativeEndian.PutUint16(attr[2:4], kind)
		copy(attr[4:], value)
		return append(data, attr...)
	}
	linkInfo := appendAttribute(nil, 2, []byte{0})
	linkInfo = appendAttribute(linkInfo, 1, []byte("wireguard\x00"))
	if kind := networkLinkInfoKind(linkInfo); kind != "wireguard" {
		t.Fatalf("link kind = %q", kind)
	}
	if kind := networkLinkInfoKind([]byte{0, 0, 1, 0}); kind != "" {
		t.Fatalf("malformed link kind = %q", kind)
	}

	data := make([]byte, syscall.SizeofIfAddrmsg)
	data[0], data[1] = syscall.AF_INET, 24
	binary.NativeEndian.PutUint32(data[4:8], 3)
	data = appendAttribute(data, syscall.IFA_LOCAL, []byte{10, 0, 0, 20})
	data = appendAttribute(data, syscall.IFA_ADDRESS, []byte{10, 0, 0, 21})
	msg := syscall.NetlinkMessage{Header: syscall.NlMsghdr{Type: syscall.RTM_NEWADDR}, Data: data}
	index, prefix := networkLinkAddress(msg)
	if index != 3 || prefix.String() != "10.0.0.20/24" {
		t.Fatalf("got index %d, local address %s", index, prefix)
	}
}
