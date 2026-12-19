package cpu

import (
	"encoding/binary"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
)

type NetworkInterface struct {
	Index     int      `json:"index"`
	Name      string   `json:"name"`
	Kind      string   `json:"type"`
	Status    string   `json:"link_status"`
	Addresses []string `json:"addresses"`
	SpeedMbps *int64   `json:"link_speed_mbps"`
	Received  *uint64  `json:"total_received_bytes"`
	Sent      *uint64  `json:"total_transmitted_bytes"`
	Download  *float64 `json:"download_bytes_per_second"`
	Upload    *float64 `json:"upload_bytes_per_second"`

	identity uint64 // Followed sysfs directory inode, for detecting link replacement.
}

// ReadNetwork collects interface metadata and counters. The second result is
// the ifindex of the default uplink, or zero when no uplink can be identified.
func (r *Reader) ReadNetwork(netbird string) ([]NetworkInterface, int, error) {
	var links map[int]nativeNetworkLink
	var addresses map[int][]string
	if filepath.Clean(r.root) == "/" {
		links = nativeNetworkLinks()
		addresses = nativeNetworkAddresses()
	}
	return r.readNetwork(netbird, links, addresses)
}

func (r *Reader) readNetwork(netbird string, links map[int]nativeNetworkLink, addresses map[int][]string) ([]NetworkInterface, int, error) {
	root := filepath.Join(r.root, "sys/class/net")
	entries, err := os.ReadDir(root)
	if err != nil {
		return nil, 0, fmt.Errorf("read network interface inventory: %w", err)
	}
	interfaces := make([]NetworkInterface, 0, len(entries))
	uplinks := make(map[string]int)
	seen := make(map[int]struct{})
	for _, entry := range entries {
		name := entry.Name()
		if name == "lo" {
			continue
		}
		dir := filepath.Join(root, name)
		index, err := strconv.Atoi(readText(filepath.Join(dir, "ifindex")))
		if err != nil || index <= 0 {
			continue
		}
		if _, duplicate := seen[index]; duplicate {
			continue
		}
		link := links[index]
		if link.name != name {
			link = nativeNetworkLink{}
		}
		flags, flagErr := strconv.ParseUint(readText(filepath.Join(dir, "flags")), 0, 32)
		if flagErr != nil && link.name != "" {
			flags, flagErr = uint64(link.flags), nil
		}
		hardwareType := readText(filepath.Join(dir, "type"))
		if flags&syscall.IFF_LOOPBACK != 0 || hardwareType == "772" {
			continue
		}
		seen[index] = struct{}{}
		iface := NetworkInterface{
			Index: index, Name: name,
			Kind:      networkInterfaceKind(dir, name, netbird, link.kind, hardwareType),
			Status:    networkInterfaceStatus(dir, flags, flagErr == nil),
			Addresses: []string{},
			Received:  networkCounter(filepath.Join(dir, "statistics/rx_bytes")),
			Sent:      networkCounter(filepath.Join(dir, "statistics/tx_bytes")),
		}
		if link.name != "" {
			iface.Addresses = append(iface.Addresses, addresses[index]...)
		}
		if iface.Kind == "Ethernet" && iface.Status == "up" {
			if speed, err := strconv.ParseInt(readText(filepath.Join(dir, "speed")), 10, 32); err == nil && speed > 0 {
				iface.SpeedMbps = &speed
			}
		}
		if info, err := os.Stat(dir); err == nil {
			if stat, ok := info.Sys().(*syscall.Stat_t); ok {
				iface.identity = uint64(stat.Ino)
			}
		}
		if iface.Status != "down" && name != netbird {
			uplinks[name] = index
		}
		interfaces = append(interfaces, iface)
	}

	primary := defaultNetworkIndex(readText(filepath.Join(r.root, "proc/net/route")), false, uplinks)
	if primary == 0 {
		primary = defaultNetworkIndex(readText(filepath.Join(r.root, "proc/net/ipv6_route")), true, uplinks)
	}
	priority := func(iface NetworkInterface) int {
		if iface.Index == primary {
			return 0
		}
		if iface.Name == netbird {
			return 1
		}
		return 2
	}
	slices.SortFunc(interfaces, func(a, b NetworkInterface) int {
		if difference := priority(a) - priority(b); difference != 0 {
			return difference
		}
		return strings.Compare(a.Name, b.Name)
	})
	return interfaces, primary, nil
}

func networkInterfaceKind(dir, name, netbird, kind, hardwareType string) string {
	if name == netbird {
		return "NetBird"
	}
	if networkPathExists(dir, "wireless") || networkPathExists(dir, "phy80211") {
		return "Wi-Fi"
	}
	if kind == "bridge" || networkPathExists(dir, "bridge") {
		return "Bridge"
	}
	if kind == "bond" || networkPathExists(dir, "bonding") {
		return "Bond"
	}
	switch kind {
	case "wireguard":
		return "WireGuard"
	case "vlan":
		return "VLAN"
	case "veth":
		return "Virtual Ethernet"
	case "tun", "tap", "gre", "gretap", "ip6gre", "ip6gretap", "ipip", "ip6tnl", "sit", "vti", "vti6", "vxlan", "geneve", "xfrm":
		return "Tunnel"
	}
	if target, err := os.Readlink(dir); err == nil && strings.Contains(target, "/devices/virtual/net/") {
		return "Virtual"
	}
	if kind != "" {
		return "Virtual"
	}
	if hardwareType == "1" {
		return "Ethernet"
	}
	return "Unknown"
}

func networkPathExists(dir, name string) bool {
	_, err := os.Stat(filepath.Join(dir, name))
	return err == nil
}

func networkInterfaceStatus(dir string, flags uint64, hasFlags bool) string {
	if hasFlags && flags&syscall.IFF_UP == 0 {
		return "down"
	}
	switch readText(filepath.Join(dir, "operstate")) {
	case "up":
		return "up"
	case "down", "lowerlayerdown", "notpresent", "dormant", "testing":
		return "down"
	}
	switch readText(filepath.Join(dir, "carrier")) {
	case "1":
		return "up"
	case "0":
		return "down"
	}
	return "unknown"
}

func networkCounter(path string) *uint64 {
	value, err := strconv.ParseUint(readText(path), 10, 64)
	if err != nil {
		return nil
	}
	return &value
}

func defaultNetworkIndex(data string, ipv6 bool, uplinks map[string]int) int {
	const ipv6Unspecified = "00000000000000000000000000000000"
	const routeUp = 0x1
	const routeReject = 0x200
	var bestName string
	var bestMetric uint64
	for line := range strings.Lines(data) {
		fields := strings.Fields(line)
		var name, metricText, flagsText string
		metricBase := 10
		if ipv6 {
			if len(fields) != 10 || fields[0] != ipv6Unspecified || fields[1] != "00" ||
				fields[2] != ipv6Unspecified || fields[3] != "00" {
				continue
			}
			name, metricText, flagsText, metricBase = fields[9], fields[5], fields[8], 16
		} else {
			if len(fields) < 8 || fields[1] != "00000000" || fields[7] != "00000000" {
				continue
			}
			name, metricText, flagsText = fields[0], fields[6], fields[3]
		}
		if uplinks[name] == 0 {
			continue
		}
		flags, flagsErr := strconv.ParseUint(flagsText, 16, 32)
		metric, metricErr := strconv.ParseUint(metricText, metricBase, 32)
		if flagsErr != nil || metricErr != nil || flags&routeUp == 0 || flags&routeReject != 0 {
			continue
		}
		if bestName == "" || metric < bestMetric || (metric == bestMetric && name < bestName) {
			bestName, bestMetric = name, metric
		}
	}
	return uplinks[bestName]
}

type nativeNetworkLink struct {
	name, kind string
	flags      uint32
}

func nativeNetworkLinks() map[int]nativeNetworkLink {
	links := make(map[int]nativeNetworkLink)
	for _, msg := range networkNetlinkDump(syscall.RTM_GETLINK) {
		if msg.Header.Type != syscall.RTM_NEWLINK || len(msg.Data) < syscall.SizeofIfInfomsg {
			continue
		}
		attrs, err := syscall.ParseNetlinkRouteAttr(&msg)
		if err != nil {
			continue
		}
		index := int(int32(binary.NativeEndian.Uint32(msg.Data[4:8])))
		link := nativeNetworkLink{flags: binary.NativeEndian.Uint32(msg.Data[8:12])}
		for _, attr := range attrs {
			switch attr.Attr.Type & 0x3fff {
			case syscall.IFLA_IFNAME:
				link.name, _, _ = strings.Cut(string(attr.Value), "\x00")
			case syscall.IFLA_LINKINFO:
				link.kind = networkLinkInfoKind(attr.Value)
			}
		}
		if index > 0 && link.name != "" {
			links[index] = link
		}
	}
	return links
}

func networkLinkInfoKind(data []byte) string {
	const infoKind = 1 // IFLA_INFO_KIND in Linux if_link.h.
	for len(data) >= 4 {
		length := int(binary.NativeEndian.Uint16(data[:2]))
		if length < 4 || length > len(data) {
			break
		}
		if binary.NativeEndian.Uint16(data[2:4])&0x3fff == infoKind {
			kind, _, _ := strings.Cut(string(data[4:length]), "\x00")
			return kind
		}
		aligned := (length + 3) &^ 3
		if aligned > len(data) {
			break
		}
		data = data[aligned:]
	}
	return ""
}

func nativeNetworkAddresses() map[int][]string {
	addresses := make(map[int][]string)
	for _, msg := range networkNetlinkDump(syscall.RTM_GETADDR) {
		index, address := networkLinkAddress(msg)
		if address.IsValid() {
			addresses[index] = append(addresses[index], address.String())
		}
	}
	for index, list := range addresses {
		slices.Sort(list)
		addresses[index] = slices.Compact(list)
	}
	return addresses
}

func networkLinkAddress(msg syscall.NetlinkMessage) (int, netip.Prefix) {
	if msg.Header.Type != syscall.RTM_NEWADDR || len(msg.Data) < syscall.SizeofIfAddrmsg {
		return 0, netip.Prefix{}
	}
	var addressBytes int
	switch msg.Data[0] {
	case syscall.AF_INET:
		addressBytes = 4
	case syscall.AF_INET6:
		addressBytes = 16
	default:
		return 0, netip.Prefix{}
	}
	attrs, err := syscall.ParseNetlinkRouteAttr(&msg)
	if err != nil {
		return 0, netip.Prefix{}
	}
	var address netip.Addr
	for _, attr := range attrs {
		if len(attr.Value) != addressBytes {
			continue
		}
		switch attr.Attr.Type & 0x3fff {
		case syscall.IFA_LOCAL:
			address, _ = netip.AddrFromSlice(attr.Value)
		case syscall.IFA_ADDRESS:
			if !address.IsValid() {
				address, _ = netip.AddrFromSlice(attr.Value)
			}
		}
	}
	index := int(binary.NativeEndian.Uint32(msg.Data[4:8]))
	return index, netip.PrefixFrom(address, int(msg.Data[1]))
}

func networkNetlinkDump(request int) []syscall.NetlinkMessage {
	data, err := syscall.NetlinkRIB(request, syscall.AF_UNSPEC)
	if err != nil {
		return nil
	}
	messages, err := syscall.ParseNetlinkMessage(data)
	if err != nil {
		return nil
	}
	return messages
}
