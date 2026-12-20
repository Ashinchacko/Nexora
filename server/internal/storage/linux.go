//go:build linux

package storage

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

type blockNode struct {
	name, dir, sysPath, devno, parent string
	slaves                            []string
	size                              *uint64
	start                             *uint64
	partition                         bool
	result                            *Device
	aliases                           []string
	properties                        map[string]string
}

func ReadLinux(ctx context.Context, withSensors bool) (Inventory, error) {
	result, err := readLinux("/", readStatfs)
	if err != nil {
		return Inventory{}, err
	}
	matched := overlayHealth(result.Devices, "/run/nexora-storage-health/snapshot.json", time.Now())
	if withSensors {
		for i := range result.Devices {
			if ctx.Err() != nil {
				break
			}
			d := &result.Devices[i]
			if d.Transport == "nvme" && !matched[d.ID] {
				if d.TemperatureC = nvmeTemperature(d.Device); d.TemperatureC != nil {
					d.SMARTObservedAtMS = time.Now().UnixMilli()
				}
			}
		}
	}
	return result, nil
}

func readLinux(root string, statfs func(string) (statBlocks, error)) (Inventory, error) {
	nodes, byNumber, err := readNodes(root)
	if err != nil {
		return Inventory{}, err
	}
	for _, b := range nodes {
		if b.result != nil && b.result.Kind == "md" {
			readMD(b, nodes)
		}
	}
	volumes := attachFilesystems(root, nodes, byNumber, statfs)
	for _, b := range nodes {
		d := b.result
		if d == nil {
			continue
		}
		if len(d.RAIDIDs) > 1 {
			sort.Strings(d.RAIDIDs)
		}
		totalFilesystem(d)
		if d.Kind != "volume" && d.Kind != "md" {
			d.UnallocatedBytes = unallocated(b, nodes)
		}
	}
	inventory := Inventory{TimestampMS: time.Now().UnixMilli(), Devices: []Device{}, Arrays: []Device{}}
	keys := make([]string, 0, len(nodes))
	for name := range nodes {
		keys = append(keys, name)
	}
	sort.Strings(keys)
	for _, name := range keys {
		node := nodes[name]
		if node.result == nil {
			continue
		}
		if node.result.Kind == "md" {
			inventory.Arrays = append(inventory.Arrays, *node.result)
		} else {
			inventory.Devices = append(inventory.Devices, *node.result)
		}
	}
	inventory.Devices = append(inventory.Devices, volumes...)
	return inventory, nil
}

func readNodes(root string) (map[string]*blockNode, map[string]*blockNode, error) {
	entries, err := os.ReadDir(filepath.Join(root, "sys/class/block"))
	if err != nil {
		return nil, nil, fmt.Errorf("read block inventory: %w", err)
	}
	nodes := make(map[string]*blockNode, len(entries))
	byNumber := make(map[string]*blockNode)
	ids := byID(root)
	seen := make(map[string]string)
	for _, entry := range entries {
		name := entry.Name()
		dir := filepath.Join(root, "sys/class/block", name)
		sysPath, _ := filepath.EvalSymlinks(dir)
		number := readTrimmed(dir, "dev")
		if sysPath == "" || number == "" {
			continue
		}
		b := &blockNode{name: name, dir: dir, sysPath: sysPath, devno: number,
			size: sectors(readTrimmed(dir, "size")), slaves: childNames(dir, "slaves")}
		b.properties, b.aliases = udevBlockData(root, number)
		if parseUint(readTrimmed(dir, "partition")) != nil {
			b.partition = true
			b.parent = filepath.Base(filepath.Dir(sysPath))
			b.start = sectors(readTrimmed(dir, "start"))
		} else {
			b.result = deviceFor(b, ids[name])
			if b.result != nil {
				d := b.result
				if previous, exists := seen[d.ID]; exists {
					original := nodes[previous]
					original.result.ID = opaqueID(original.result.Kind, original.result.Identifier, original.sysPath)
					d.ID = opaqueID(d.Kind, d.Identifier, b.sysPath)
				} else {
					seen[d.ID] = name
				}
			}
		}
		nodes[name], byNumber[number] = b, b
	}
	return nodes, byNumber, nil
}

func deviceFor(node *blockNode, idAlias string) *Device {
	n, dir := node.name, node.dir
	d := &Device{Device: n, Name: n, Path: "/dev/" + n, Health: "unavailable",
		Filesystems: []Filesystem{}, RAIDIDs: []string{}, Members: []Member{},
		CapacityBytes: node.size, Removable: readTrimmed(dir, "removable") == "1"}
	d.Model = first(readTrimmed(dir, "device/model"), readTrimmed(dir, "device/device/model"), node.properties["ID_MODEL"])
	d.Vendor = first(readTrimmed(dir, "device/vendor"), node.properties["ID_VENDOR"])
	d.Identifier = first(readTrimmed(dir, "wwid"), readTrimmed(dir, "device/wwid"),
		node.properties["ID_WWN_WITH_EXTENSION"], node.properties["ID_WWN"],
		idAlias, readTrimmed(dir, "device/serial"), node.properties["ID_SERIAL"])
	sequence := parseUint(readTrimmed(dir, "diskseq"))
	if sequence != nil {
		d.DiskSequence = *sequence
	}
	d.Generation = node.sysPath + ":" + node.devno + ":" + strconv.FormatUint(d.DiskSequence, 10)
	switch {
	case isDirectory(filepath.Join(dir, "md")):
		d.Kind, d.Transport = "md", "linux-md"
		d.Identifier = first(readTrimmed(dir, "md/uuid"), node.properties["MD_UUID"], d.Identifier)
		d.Name = first(readTrimmed(dir, "md/array_name"), node.properties["MD_NAME"], mdAlias(idAlias), n)
	case isDirectory(filepath.Join(dir, "dm")):
		d.Kind, d.Transport = "volume", "device-mapper"
		d.Identifier = first(readTrimmed(dir, "dm/uuid"), d.Identifier)
		if name := readTrimmed(dir, "dm/name"); name != "" {
			d.Name = name
			d.Path = "/dev/mapper/" + name
		}
	case !isDirectory(filepath.Join(dir, "device")) || strings.HasPrefix(n, "sr"):
		return nil
	case hasPathPart(node.sysPath, "usb"), node.properties["ID_BUS"] == "usb":
		d.Kind, d.Transport = "usb", "usb"
	case strings.HasPrefix(n, "nvme"):
		d.Kind, d.Transport = "nvme", "nvme"
	default:
		d.Kind = "unknown"
		switch readTrimmed(dir, "queue/rotational") {
		case "0":
			d.Kind = "ssd"
		case "1":
			d.Kind = "hdd"
		}
		switch {
		case hasPathPart(node.sysPath, "ata"), node.properties["ID_BUS"] == "ata":
			d.Transport = "sata"
		case strings.HasPrefix(n, "mmcblk"):
			d.Transport = "mmc"
		case strings.HasPrefix(n, "vd"):
			d.Transport = "virtio"
		case strings.HasPrefix(n, "sd"):
			d.Transport = "scsi"
		}
	}
	if d.Model != "" {
		d.Name = d.Model
	}
	identity := d.Identifier
	if identity == "" {
		identity = strings.Split(node.sysPath, string(filepath.Separator)+"block"+string(filepath.Separator))[0]
	}
	d.ID = opaqueID("block", identity, node.nameIfUnidentified(identity))
	return d
}

// The udev database preserves device aliases when a systemd service uses
// PrivateDevices and therefore cannot traverse the host's /dev symlinks.
func udevBlockData(root, number string) (map[string]string, []string) {
	major, minor, ok := strings.Cut(number, ":")
	if !ok || parseUint(major) == nil || parseUint(minor) == nil {
		return nil, nil
	}
	file, err := os.Open(filepath.Join(root, "run/udev/data", "b"+number))
	if err != nil {
		return nil, nil
	}
	defer file.Close()
	properties := make(map[string]string)
	var aliases []string
	scanner := bufio.NewScanner(file)
	for scanner.Scan() {
		line := scanner.Text()
		if strings.HasPrefix(line, "S:") {
			aliases = append(aliases, "/dev/"+strings.TrimPrefix(line, "S:"))
			continue
		}
		key, value, found := strings.Cut(strings.TrimPrefix(line, "E:"), "=")
		if found {
			properties[key] = value
		}
	}
	return properties, aliases
}

func (n *blockNode) nameIfUnidentified(identity string) string {
	if identity == "" || identity == n.sysPath {
		return n.name
	}
	return ""
}

func mdAlias(alias string) string {
	if strings.HasPrefix(alias, "md-name-") {
		return strings.TrimPrefix(alias, "md-name-")
	}
	return ""
}

func opaqueID(prefix string, values ...string) string {
	sum := sha256.Sum256([]byte(strings.Join(values, "\x00")))
	return prefix + "_" + hex.EncodeToString(sum[:16])
}

func byID(root string) map[string]string {
	result := make(map[string]string)
	path := filepath.Join(root, "dev/disk/by-id")
	entries, _ := os.ReadDir(path)
	for _, entry := range entries {
		if entry.Type()&os.ModeSymlink == 0 {
			continue
		}
		target, err := os.Readlink(filepath.Join(path, entry.Name()))
		if err != nil {
			continue
		}
		name := filepath.Base(target)
		old := result[name]
		if old == "" || aliasPriority(entry.Name()) < aliasPriority(old) {
			result[name] = entry.Name()
		}
	}
	return result
}

func aliasPriority(name string) int {
	for i, prefix := range []string{"wwn-", "nvme-eui.", "md-uuid-", "ata-", "nvme-", "usb-", "md-name-"} {
		if strings.HasPrefix(name, prefix) {
			return i
		}
	}
	return 7
}

func hasPathPart(path, prefix string) bool {
	for _, part := range strings.Split(path, string(filepath.Separator)) {
		if strings.HasPrefix(part, prefix) {
			return true
		}
	}
	return false
}

func units(value, unit uint64) *uint64 {
	if unit == 0 || value > ^uint64(0)/unit {
		return nil
	}
	out := value * unit
	return &out
}

func sectors(s string) *uint64 {
	if n := parseUint(s); n != nil {
		return units(*n, 512)
	}
	return nil
}

func parseUint(s string) *uint64 {
	n, err := strconv.ParseUint(s, 10, 64)
	if err != nil {
		return nil
	}
	return &n
}

func parseInt(s string) *int {
	n, err := strconv.Atoi(s)
	if err != nil || n < 0 {
		return nil
	}
	return &n
}

func first(values ...string) string {
	for _, s := range values {
		if s != "" {
			return s
		}
	}
	return ""
}

func readTrimmed(dir, name string) string {
	raw, err := os.ReadFile(filepath.Join(dir, name))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(raw))
}

func childNames(dir, filename string) []string {
	entries, _ := os.ReadDir(filepath.Join(dir, filename))
	names := make([]string, len(entries))
	for i, entry := range entries {
		names[i] = entry.Name()
	}
	return names
}

func isDirectory(path string) bool {
	stat, err := os.Stat(path)
	return err == nil && stat.IsDir()
}

func unallocated(node *blockNode, nodes map[string]*blockNode) *uint64 {
	d := node.result
	if d.CapacityBytes == nil || len(d.RAIDIDs) != 0 {
		return nil
	}
	// When partitions are absent their space cannot safely be classified:
	// the whole device may contain an unmounted filesystem or other metadata.
	var spans [][2]uint64
	for _, child := range nodes {
		if !child.partition || child.parent != node.name {
			continue
		}
		if child.start == nil || child.size == nil || *child.start > *d.CapacityBytes ||
			*child.size > *d.CapacityBytes-*child.start {
			return nil
		}
		spans = append(spans, [2]uint64{*child.start, *child.start + *child.size})
	}
	if len(spans) == 0 {
		return nil
	}
	sort.Slice(spans, func(i, j int) bool { return spans[i][0] < spans[j][0] })
	var end, used uint64
	for _, span := range spans {
		if span[1] > end {
			used += span[1] - max(end, span[0])
			end = span[1]
		}
	}
	gap := *d.CapacityBytes - used
	return &gap
}
