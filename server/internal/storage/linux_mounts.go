//go:build linux

package storage

import (
	"bufio"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"golang.org/x/sys/unix"
)

type statBlocks struct {
	blocks, free, available, unit uint64
	mountID                       uint64
}
type mountEntry struct {
	id                               uint64
	devno, destination, kind, source string
}
type btrfsVolume struct {
	id                string
	devices, profiles []string
	multiple, missing bool
}

func readStatfs(path string) (statBlocks, error) {
	fd, err := unix.Open(path, unix.O_PATH|unix.O_CLOEXEC, 0)
	if err != nil {
		return statBlocks{}, err
	}
	defer unix.Close(fd)
	var info unix.Statx_t
	if err := unix.Statx(fd, "", unix.AT_EMPTY_PATH, unix.STATX_MNT_ID, &info); err != nil {
		return statBlocks{}, err
	}
	if info.Mask&unix.STATX_MNT_ID == 0 {
		return statBlocks{}, nil
	}
	var stat unix.Statfs_t
	if err := unix.Fstatfs(fd, &stat); err != nil {
		return statBlocks{}, err
	}
	// Linux f_frsize is the unit of block counts. Older kernels may omit it.
	unit := stat.Frsize
	if unit <= 0 {
		unit = stat.Bsize
	}
	if unit <= 0 {
		return statBlocks{}, nil
	}
	return statBlocks{stat.Blocks, stat.Bfree, stat.Bavail, uint64(unit), info.Mnt_id}, nil
}

func readMounts(root string) []mountEntry {
	file, err := os.Open(filepath.Join(root, "proc/self/mountinfo"))
	if err != nil {
		return nil
	}
	defer file.Close()
	scanner := bufio.NewScanner(file)
	scanner.Buffer(make([]byte, 4096), 1024*1024)
	escapes := strings.NewReplacer(`\040`, " ", `\011`, "\t", `\012`, "\n", `\134`, "\\")
	var mounts []mountEntry
	for scanner.Scan() {
		left, right, found := strings.Cut(scanner.Text(), " - ")
		prefix, suffix := strings.Fields(left), strings.Fields(right)
		if !found || len(prefix) < 6 || len(suffix) < 3 {
			continue
		}
		id, err := strconv.ParseUint(prefix[0], 10, 64)
		path := escapes.Replace(prefix[4])
		if err != nil || id == 0 || !strings.HasPrefix(path, "/") || filepath.Clean(path) != path {
			continue
		}
		mounts = append(mounts, mountEntry{id, prefix[2], path, suffix[0], escapes.Replace(suffix[1])})
	}
	return mounts
}

func attachFilesystems(root string, nodes map[string]*blockNode, byNumber map[string]*blockNode, statfs func(string) (statBlocks, error)) []Device {
	type association struct {
		fs    Filesystem
		owner *Device
	}
	btrfs := readBtrfs(root)
	aliases := make(map[string]*blockNode)
	for _, node := range nodes {
		names := node.aliases
		if node.result != nil {
			names = append(names, node.result.Path)
		}
		for _, alias := range names {
			if existing, ok := aliases[alias]; !ok {
				aliases[alias] = node
			} else if existing != node {
				aliases[alias] = nil
			}
		}
	}
	virtual := make(map[string]*Device)
	fs := make(map[string]*association)
	mounts := readMounts(root)
	counts := make(map[string]int)
	for _, mount := range mounts {
		counts[mount.destination]++
	}
	for _, mount := range mounts {
		node := byNumber[mount.devno]
		if node == nil || mount.kind == "btrfs" {
			if !strings.HasPrefix(mount.source, "/dev/") {
				continue
			}
			source := filepath.Join(root, strings.TrimPrefix(mount.source, "/"))
			base := filepath.Base(source)
			if resolved, err := filepath.EvalSymlinks(source); err == nil {
				base = filepath.Base(resolved)
			}
			if found := nodes[base]; found != nil {
				node = found
			} else if known := aliases[mount.source]; known != nil {
				node = known
			}
		}
		if node == nil {
			continue
		}
		key := opaqueID("fs", mount.kind, node.devno)
		owner := ownerOf(node, nodes)
		profiles := []string{}
		if mount.kind == "btrfs" {
			volume, ok := btrfs[node.name]
			if !ok {
				continue
			} // Without member inventory, attribution is ambiguous.
			key = opaqueID("btrfs", volume.id)
			profiles = volume.profiles
			if volume.multiple {
				owner = virtual[key]
				if owner == nil {
					owner = &Device{ID: key, Name: "Btrfs filesystem", Kind: "volume", Identifier: volume.id,
						Health: "unknown", Transport: "btrfs", RAIDIDs: []string{}, Members: []Member{}}
					if volume.missing {
						owner.Health, owner.State = "warning", "degraded"
					}
					virtual[key] = owner
				}
			}
		}
		if owner == nil {
			continue
		}
		current := fs[key]
		if current == nil {
			current = &association{Filesystem{ID: key, Type: mount.kind, MountPoints: []string{}, Profiles: profiles}, owner}
			fs[key] = current
		}
		current.fs.MountPoints = appendUnique(current.fs.MountPoints, mount.destination)
		if mount.destination == "/" || mount.destination == "/boot" || mount.destination == "/efi" || mount.destination == "/boot/efi" {
			current.owner.System = true
			markSystem(node, nodes, make(map[string]bool))
			if mount.kind == "btrfs" {
				for _, source := range btrfs[node.name].devices {
					markSystem(nodes[source], nodes, make(map[string]bool))
				}
			}
		}
		// Prefer the first accessible mount for each filesystem. Bind mounts
		// and Btrfs subvolumes do not contribute additional usage.
		if current.fs.TotalBytes == nil && counts[mount.destination] == 1 && !strings.HasPrefix(mount.kind, "fuse") {
			blocks, err := statfs(filepath.Join(root, strings.TrimPrefix(mount.destination, "/")))
			// A disappeared or covered mount can resolve to another filesystem.
			if err == nil && blocks.mountID == mount.id && blocks.blocks != 0 &&
				blocks.free <= blocks.blocks && blocks.available <= blocks.free {
				current.fs.TotalBytes = units(blocks.blocks, blocks.unit)
				current.fs.UsedBytes = units(blocks.blocks-blocks.free, blocks.unit)
				current.fs.AvailableBytes = units(blocks.available, blocks.unit)
			}
		}
	}
	keys := make([]string, 0, len(fs))
	for id := range fs {
		keys = append(keys, id)
	}
	sort.Strings(keys)
	for _, id := range keys {
		entry := fs[id]
		sort.Strings(entry.fs.MountPoints)
		entry.owner.Filesystems = append(entry.owner.Filesystems, entry.fs)
	}
	result := make([]Device, 0, len(virtual))
	for _, id := range keys {
		if b := virtual[id]; b != nil {
			totalFilesystem(b)
			result = append(result, *b)
		}
	}
	return result
}

func readBtrfs(root string) map[string]btrfsVolume {
	dir := filepath.Join(root, "sys/fs/btrfs")
	volumes := make(map[string]btrfsVolume)
	for _, id := range childNames(dir, ".") {
		if id == "features" {
			continue
		}
		base := filepath.Join(dir, id)
		devices := childNames(base, "devices")
		if len(devices) == 0 {
			continue
		}
		var profiles []string
		for _, usage := range []string{"data", "metadata", "system"} {
			profileDir := filepath.Join(base, "allocation", usage)
			for _, profile := range childNames(profileDir, ".") {
				switch profile {
				case "single", "dup", "raid0", "raid1", "raid10", "raid5", "raid6", "raid1c3", "raid1c4":
					if isDirectory(filepath.Join(profileDir, profile)) {
						profiles = append(profiles, usage+":"+profile)
					}
				}
			}
		}
		info := childNames(base, "devinfo")
		var missing bool
		for _, device := range info {
			if readTrimmed(base, filepath.Join("devinfo", device, "missing")) == "1" {
				missing = true
			}
		}
		for _, device := range devices {
			volumes[device] = btrfsVolume{id, devices, profiles, len(devices) > 1 || len(info) > 1 || missing, missing}
		}
	}
	return volumes
}

func ownerOf(node *blockNode, nodes map[string]*blockNode) *Device {
	if node.partition {
		node = nodes[node.parent]
	}
	if node == nil {
		return nil
	}
	return node.result
}

func markSystem(node *blockNode, nodes map[string]*blockNode, visited map[string]bool) {
	if node == nil || visited[node.name] {
		return
	}
	visited[node.name] = true
	if dev := ownerOf(node, nodes); dev != nil {
		dev.System = true
	}
	if node.partition {
		markSystem(nodes[node.parent], nodes, visited)
	}
	for _, slave := range node.slaves {
		markSystem(nodes[slave], nodes, visited)
	}
}

func totalFilesystem(d *Device) {
	if len(d.Filesystems) == 0 {
		return
	}
	var total, used, available uint64
	for _, fs := range d.Filesystems {
		if fs.TotalBytes == nil || fs.UsedBytes == nil || fs.AvailableBytes == nil ||
			^uint64(0)-total < *fs.TotalBytes || ^uint64(0)-used < *fs.UsedBytes ||
			^uint64(0)-available < *fs.AvailableBytes {
			return
		}
		total, used, available = total+*fs.TotalBytes, used+*fs.UsedBytes, available+*fs.AvailableBytes
	}
	d.FilesystemTotalBytes, d.UsedBytes, d.AvailableBytes = &total, &used, &available
}
