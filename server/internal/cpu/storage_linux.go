package cpu

import (
	"crypto/sha256"
	"encoding/hex"
	"math"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"unicode"
)

type StorageDevice struct {
	ID               string              `json:"id"`
	Name             string              `json:"name"`
	Model            string              `json:"model"`
	Vendor           string              `json:"vendor"`
	Serial           string              `json:"serial"`
	Kind             string              `json:"kind"`
	Transport        string              `json:"transport"`
	Removable        bool                `json:"removable"`
	System           bool                `json:"system"`
	CapacityBytes    *int64              `json:"capacity_bytes"`
	UnallocatedBytes *int64              `json:"unallocated_bytes"`
	Filesystems      []StorageFilesystem `json:"filesystems"`
	ChildIDs         []string            `json:"child_ids"`
	RAID             *StorageRAID        `json:"raid"`
	Health           *StorageHealth      `json:"health"`
	Read             *float64            `json:"read_bytes_per_second"`
	Write            *float64            `json:"write_bytes_per_second"`
	Partitions       []string            `json:"-"`
	PartitionDetails []StoragePartition  `json:"partitions,omitempty"`
}

type StoragePartition struct {
	Name          string   `json:"name"`
	Type          string   `json:"type,omitempty"`
	CapacityBytes *int64   `json:"capacity_bytes,omitempty"`
	Mounts        []string `json:"mounts,omitempty"`
}

type StorageFilesystem struct {
	UUID           string            `json:"uuid,omitempty"`
	MountIDs       map[string]uint64 `json:"-"`
	Label          string            `json:"label,omitempty"`
	Type           string            `json:"type"`
	Mounts         []string          `json:"mounts"`
	TotalBytes     *int64            `json:"total_bytes"`
	UsedBytes      *int64            `json:"used_bytes"`
	AvailableBytes *int64            `json:"available_bytes"`
	Profile        string            `json:"profile"`
}

func storageID(key string) string {
	hash := sha256.Sum256([]byte(key))
	return hex.EncodeToString(hash[:16])
}

func storageFirst(options ...string) string {
	for _, v := range options {
		if v != "" {
			return v
		}
	}
	return ""
}

func storageEntries(path string) []string {
	entries, _ := os.ReadDir(path)
	var names []string
	for _, e := range entries {
		names = append(names, e.Name())
	}
	return names
}

func storageUEVENT(root, number string) map[string]string {
	props := map[string]string{}
	for line := range strings.Lines(readText(filepath.Join(root, "run/udev/data/b"+number))) {
		if k, v, ok := strings.Cut(strings.TrimPrefix(strings.TrimSpace(line), "E:"), "="); ok {
			props[k] = v
		}
	}
	return props
}

// The kernel SCSI model field can truncate a full ATA model at 16 bytes.
func storageModel(encoded string) string {
	value, err := strconv.Unquote(`"` + encoded + `"`)
	if err != nil || strings.IndexFunc(value, unicode.IsControl) >= 0 {
		return ""
	}
	return strings.TrimSpace(value)
}

func storageByID(root string) map[string]string {
	result := map[string]string{}
	dir := filepath.Join(root, "dev/disk/by-id")
	for _, id := range storageEntries(dir) {
		if target, err := os.Readlink(filepath.Join(dir, id)); err == nil {
			name := filepath.Base(target)
			if result[name] == "" || strings.HasPrefix(id, "wwn-") {
				result[name] = id
			}
		}
	}
	return result
}

func storageClass(dir, name string, props map[string]string) (string, string) {
	if info, err := os.Stat(filepath.Join(dir, "md")); err == nil && info.IsDir() {
		return "RAID", "Linux MD"
	}
	if strings.HasPrefix(name, "dm-") {
		return "Logical", "Device mapper"
	}
	path, _ := filepath.EvalSymlinks(dir)
	bus := strings.ToUpper(props["ID_BUS"])
	switch {
	case strings.Contains(path, "/usb") || bus == "USB":
		bus = "USB"
	case strings.HasPrefix(name, "nvme"):
		return "NVMe SSD", "NVMe"
	case strings.Contains(path, "/ata") || props["ID_ATA_SATA"] == "1":
		bus = "SATA"
	case strings.HasPrefix(name, "mmcblk"):
		return "Flash", "MMC"
	case strings.HasPrefix(name, "vd"):
		bus = "Virtio"
	}
	switch readText(filepath.Join(dir, "queue/rotational")) {
	case "1":
		return "HDD", bus
	case "0":
		return "SSD", bus
	default:
		return "Disk", bus
	}
}

// Stable hardware identifiers take precedence over location. The final
// fallback is deliberately limited to this kernel device's lifetime.
func storageIdentity(dir string, d StorageDevice, props map[string]string, byID string) string {
	key := storageFirst(readText(filepath.Join(dir, "md/uuid")), readText(filepath.Join(dir, "dm/uuid")),
		props["MD_UUID"], props["DM_UUID"], readText(filepath.Join(dir, "wwid")), readText(filepath.Join(dir, "device/wwid")),
		props["ID_WWN_WITH_EXTENSION"], props["ID_WWN"], byID, props["ID_SERIAL"], d.Serial)
	if key != "" {
		return d.Kind + ":" + key
	}
	if props["ID_PATH"] != "" {
		return "path:" + props["ID_PATH"] + ":" + d.Model
	}
	return "kernel:" + d.Name + ":" + readText(filepath.Join(dir, "diskseq")) + ":" + d.Model
}

func (r *Reader) ReadStorage() ([]StorageDevice, error) {
	base := filepath.Join(r.root, "sys/class/block")
	entries, err := os.ReadDir(base)
	if err != nil {
		return nil, err
	}
	byID := storageByID(r.root)
	byNumber := map[string]string{}
	properties := map[string]map[string]string{}
	partitions := map[string]string{}
	devices := map[string]*StorageDevice{}
	keys := map[string]string{}
	duplicates := map[string]int{}
	for _, e := range entries {
		name := e.Name()
		dir := filepath.Join(base, name)
		number := readText(filepath.Join(dir, "dev"))
		if number == "" {
			continue
		}
		if strings.HasPrefix(name, "loop") || strings.HasPrefix(name, "ram") || strings.HasPrefix(name, "zram") || strings.HasPrefix(name, "fd") || strings.HasPrefix(name, "sr") || strings.HasPrefix(name, "nbd") || strings.HasPrefix(name, "zd") {
			continue
		}
		byNumber[number] = name
		props := storageUEVENT(r.root, number)
		properties[name] = props
		if readText(filepath.Join(dir, "partition")) != "" {
			path, _ := filepath.EvalSymlinks(dir)
			partitions[name] = filepath.Base(filepath.Dir(path))
			continue
		}
		kind, bus := storageClass(dir, name, props)
		if path, _ := filepath.EvalSymlinks(dir); kind != "RAID" && kind != "Logical" && strings.Contains(path, "/devices/virtual/block/") {
			continue
		}
		d := &StorageDevice{Name: name, Kind: kind, Transport: bus, Removable: readText(filepath.Join(dir, "removable")) == "1",
			CapacityBytes: storageMemberSize(filepath.Join(dir, "size")), Filesystems: []StorageFilesystem{}, ChildIDs: []string{},
			Model:  storageFirst(readText(filepath.Join(dir, "dm/name")), props["MD_NAME"], storageModel(props["ID_MODEL_ENC"]), readText(filepath.Join(dir, "device/model")), props["ID_MODEL"]),
			Vendor: storageFirst(readText(filepath.Join(dir, "device/vendor")), props["ID_VENDOR"]),
			Serial: storageFirst(readText(filepath.Join(dir, "device/serial")), props["ID_SERIAL_SHORT"])}
		if kind == "RAID" && d.Model == "" {
			d.Model = name
		}
		keys[name] = storageIdentity(dir, *d, props, byID[name])
		duplicates[keys[name]]++
		devices[name] = d
	}
	for name, d := range devices {
		key := keys[name]
		if duplicates[key] > 1 {
			key += ":" + storageFirst(properties[name]["ID_PATH"], name)
		}
		d.ID = storageID(key)
	}
	owners := map[string]*StorageDevice{}
	for name, d := range devices {
		owners[name] = d
	}
	for name, parent := range partitions {
		if d := devices[parent]; d != nil {
			owners[name] = d
			d.Partitions = append(d.Partitions, name)
		}
	}
	for name, d := range devices {
		slices.Sort(d.Partitions)
		for _, slave := range storageEntries(filepath.Join(base, name, "slaves")) {
			if child := owners[slave]; child != nil && child.ID != d.ID {
				d.ChildIDs = append(d.ChildIDs, child.ID)
			}
		}
		// This is space outside partition extents, not free filesystem space.
		// Avoid mistaking the contents of an unpartitioned disk for unused space.
		if len(d.Partitions) > 0 && d.CapacityBytes != nil {
			remaining := *d.CapacityBytes
			valid := true
			for _, partition := range d.Partitions {
				size := storageMemberSize(filepath.Join(base, partition, "size"))
				if size == nil || *size > remaining {
					valid = false
					break
				}
				remaining -= *size
			}
			if valid {
				d.UnallocatedBytes = &remaining
			}
		}
	}
	mounts := ParseStorageMounts(readText(filepath.Join(r.root, "proc/self/mountinfo")))
	r.attachFilesystems(devices, owners, byNumber, properties, mounts)
	partitionMounts := map[string][]StorageMount{}
	for _, mount := range mounts {
		name := byNumber[mount.Number]
		if name == "" && strings.HasPrefix(mount.Source, "/dev/") {
			name = filepath.Base(mount.Source)
		}
		if _, ok := partitions[name]; ok {
			partitionMounts[name] = append(partitionMounts[name], mount)
		}
	}
	for _, d := range devices {
		for _, name := range d.Partitions {
			part := StoragePartition{Name: name, Type: properties[name]["ID_FS_TYPE"], CapacityBytes: storageMemberSize(filepath.Join(base, name, "size"))}
			for _, mount := range partitionMounts[name] {
				part.Type = mount.Type
				part.Mounts = append(part.Mounts, mount.Path)
			}
			slices.Sort(part.Mounts)
			part.Mounts = slices.Compact(part.Mounts)
			d.PartitionDetails = append(d.PartitionDetails, part)
		}
	}
	byStableID := map[string]*StorageDevice{}
	for _, d := range devices {
		byStableID[d.ID] = d
	}
	var markSystem func(*StorageDevice)
	visited := map[string]bool{}
	markSystem = func(d *StorageDevice) {
		if d == nil || visited[d.ID] {
			return
		}
		visited[d.ID] = true
		d.System = true
		for _, id := range d.ChildIDs {
			markSystem(byStableID[id])
		}
	}
	for _, d := range devices {
		if d.System {
			markSystem(d)
		}
	}
	out := make([]StorageDevice, 0, len(devices))
	for _, d := range devices {
		slices.Sort(d.ChildIDs)
		d.ChildIDs = slices.Compact(d.ChildIDs)
		slices.SortFunc(d.Filesystems, func(a, b StorageFilesystem) int {
			return strings.Compare(a.Type+strings.Join(a.Mounts, " "), b.Type+strings.Join(b.Mounts, " "))
		})
		out = append(out, *d)
	}
	slices.SortFunc(out, func(a, b StorageDevice) int {
		if a.System != b.System {
			if a.System {
				return -1
			}
			return 1
		}
		if (len(a.Filesystems) > 0) != (len(b.Filesystems) > 0) {
			if len(a.Filesystems) > 0 {
				return -1
			}
			return 1
		}
		return strings.Compare(a.Name, b.Name)
	})
	return out, nil
}

func readStorageUsage(fs *StorageFilesystem, path string) {
	var st syscall.Statfs_t
	if syscall.Statfs(path, &st) != nil || st.Bsize <= 0 || st.Blocks == 0 || st.Bfree > st.Blocks || st.Bavail > st.Bfree || st.Blocks > math.MaxInt64/uint64(st.Bsize) {
		return
	}
	total := int64(st.Blocks) * int64(st.Bsize)
	used := int64(st.Blocks-st.Bfree) * int64(st.Bsize)
	available := int64(st.Bavail) * int64(st.Bsize)
	fs.TotalBytes, fs.UsedBytes, fs.AvailableBytes = &total, &used, &available
}

var storageEscapes = strings.NewReplacer(`\040`, " ", `\011`, "\t", `\012`, "\n", `\134`, `\`)

// StorageMount describes one supported local filesystem in Linux mountinfo.
// Keep mount IDs internal so consumers can reject stale sampled mount paths.
type StorageMount struct {
	ID                               uint64
	Number, Root, Path, Type, Source string
	ReadOnly                         bool
}

func ParseStorageMounts(data string) []StorageMount {
	var mounts []StorageMount
	for line := range strings.Lines(data) {
		left, right, ok := strings.Cut(line, " - ")
		fields, info := strings.Fields(left), strings.Fields(right)
		if !ok || len(fields) < 6 || len(info) < 3 {
			continue
		}
		switch info[0] {
		case "btrfs", "ext2", "ext3", "ext4", "vfat", "exfat", "xfs", "f2fs", "ntfs", "ntfs3", "jfs", "reiserfs", "bcachefs", "hfsplus", "udf", "iso9660":
		default:
			continue
		}
		id, err := strconv.ParseUint(fields[0], 10, 64)
		mount, root := storageEscapes.Replace(fields[4]), storageEscapes.Replace(fields[3])
		if err != nil || id == 0 || !filepath.IsAbs(mount) || filepath.Clean(mount) != mount ||
			!filepath.IsAbs(root) || filepath.Clean(root) != root {
			continue
		}
		options, super := strings.Split(fields[5], ","), strings.Split(info[2], ",")
		mounts = append(mounts, StorageMount{
			ID: id, Number: fields[2], Root: root, Path: mount, Type: info[0], Source: storageEscapes.Replace(info[1]),
			ReadOnly: !slices.Contains(options, "rw") || !slices.Contains(super, "rw") || slices.Contains(super, "degraded"),
		})
	}
	return mounts
}

type btrfsVolume struct {
	id, profile, label string
	active             []string
	members            []string
}

func (r *Reader) storageVolumes(props map[string]map[string]string) map[string]*btrfsVolume {
	volumes := map[string]*btrfsVolume{}
	add := func(id, name string) {
		if id == "" || !validStorageComponent(name) {
			return
		}
		if volumes[id] == nil {
			volumes[id] = &btrfsVolume{id: id}
		}
		volumes[id].members = append(volumes[id].members, name)
	}
	for name, p := range props {
		if p["ID_FS_TYPE"] == "btrfs" {
			add(p["ID_FS_UUID"], name)
		}
	}
	dir := filepath.Join(r.root, "sys/fs/btrfs")
	for _, id := range storageEntries(dir) {
		for _, name := range storageEntries(filepath.Join(dir, id, "devices")) {
			add(id, name)
		}
		vol := volumes[id]
		if vol == nil {
			continue
		}
		vol.active = storageEntries(filepath.Join(dir, id, "devices"))
		vol.label = readText(filepath.Join(dir, id, "label"))
		var profiles []string
		for _, category := range []string{"data", "metadata", "system"} {
			path := filepath.Join(dir, id, "allocation", category)
			for _, profile := range storageEntries(path) {
				switch profile {
				case "single", "dup", "raid0", "raid1", "raid10", "raid1c3", "raid1c4", "raid5", "raid6":
				default:
					continue
				}
				if st, err := os.Stat(filepath.Join(path, profile)); err == nil && st.IsDir() {
					profiles = append(profiles, category+" "+profile)
				}
			}
		}
		vol.profile = strings.Join(profiles, ", ")
	}
	byMember := map[string]*btrfsVolume{}
	for _, vol := range volumes {
		slices.Sort(vol.members)
		vol.members = slices.Compact(vol.members)
		for _, name := range vol.members {
			byMember[name] = vol
		}
	}
	return byMember
}

func (r *Reader) attachFilesystems(devices, owners map[string]*StorageDevice, byNumber map[string]string, props map[string]map[string]string, mounts []StorageMount) {
	volumes := r.storageVolumes(props)
	// A Btrfs volume may span several disks or partitions. Report its filesystem
	// statistics once at the volume level, never as usage on each physical member.
	for _, vol := range volumes {
		name := "btrfs-" + vol.id
		if devices[name] != nil {
			continue
		}
		array := r.btrfsArray(vol, owners)
		if len(vol.members) < 2 && array == nil {
			continue
		}
		logical := &StorageDevice{ID: storageID("btrfs:" + vol.id), Name: name, Model: "Btrfs", Kind: "Logical", Transport: "Btrfs", Filesystems: []StorageFilesystem{}, ChildIDs: []string{}}
		for _, part := range vol.members {
			if d := owners[part]; d != nil {
				logical.ChildIDs = append(logical.ChildIDs, d.ID)
			}
		}
		logical.Model = storageFirst(vol.label, "Btrfs")
		logical.RAID = array
		if len(logical.ChildIDs) > 0 {
			devices[name] = logical
		}
	}
	type ownedFS struct {
		device *StorageDevice
		fs     StorageFilesystem
	}
	unique := map[string]*ownedFS{}
	add := func(name, kind string) *ownedFS {
		d := owners[name]
		if d == nil {
			return nil
		}
		key := name
		profile, label, uuid := "", storageFirst(storageModel(props[name]["ID_FS_LABEL_ENC"]), props[name]["ID_FS_LABEL"]), props[name]["ID_FS_UUID"]
		if kind == "btrfs" {
			if vol := volumes[name]; vol != nil {
				key = "btrfs:" + vol.id
				profile, label, uuid = vol.profile, storageFirst(vol.label, label), vol.id
				if logical := devices["btrfs-"+vol.id]; logical != nil {
					d = logical
				}
			}
		}
		if d == nil {
			return nil
		}
		if unique[key] == nil {
			unique[key] = &ownedFS{d, StorageFilesystem{Type: kind, Mounts: []string{}, Profile: profile, Label: label, UUID: uuid}}
		}
		return unique[key]
	}
	for _, m := range mounts {
		name := byNumber[m.Number]
		if name == "" && strings.HasPrefix(m.Source, "/dev/") {
			name = filepath.Base(m.Source)
			if strings.HasPrefix(m.Source, "/dev/mapper/") {
				for dev, d := range devices {
					if d.Kind == "Logical" && d.Model == name {
						name = dev
						break
					}
				}
			}
		}
		mount := m.Path
		f := add(name, m.Type)
		if f == nil {
			continue
		}
		if mount == "/" {
			f.device.System = true
		}
		if f.fs.MountIDs == nil {
			f.fs.MountIDs = make(map[string]uint64)
		}
		f.fs.MountIDs[mount] = m.ID
		if !slices.Contains(f.fs.Mounts, mount) {
			f.fs.Mounts = append(f.fs.Mounts, mount)
		}
		if f.fs.TotalBytes == nil {
			readStorageUsage(&f.fs, filepath.Join(r.root, mount))
		}
	}
	for name, p := range props {
		if p["ID_FS_USAGE"] == "filesystem" && p["ID_FS_TYPE"] != "" {
			add(name, p["ID_FS_TYPE"])
		}
	}
	for _, f := range unique {
		slices.Sort(f.fs.Mounts)
		if f.device.Transport == "Btrfs" && f.device.RAID != nil && len(f.fs.Mounts) > 0 {
			f.device.CapacityBytes = f.fs.TotalBytes
			f.device.RAID.State = "mounted"
		}
		f.device.Filesystems = append(f.device.Filesystems, f.fs)
	}
}

// A mounted Btrfs profile is independent of MD. Use the existing member
// history contract without assigning MD slots or inferring SMART health.
func (r *Reader) btrfsArray(v *btrfsVolume, owners map[string]*StorageDevice) *StorageRAID {
	var data, meta []string
	for _, entry := range strings.Split(v.profile, ", ") {
		category, profile, _ := strings.Cut(entry, " ")
		switch category {
		case "data":
			data = append(data, profile)
		case "metadata":
			meta = append(meta, profile)
		}
	}
	if len(data) != 1 || !slices.Equal(data, meta) || !strings.HasPrefix(data[0], "raid") {
		return nil
	}
	if len(v.members) == 1 && data[0] != "raid0" {
		return nil
	}
	a := &StorageRAID{UUID: v.id, Level: "Btrfs RAID " + strings.ToUpper(strings.TrimPrefix(data[0], "raid")), Health: "unavailable", Members: []StorageMember{}}
	dir := filepath.Join(r.root, "sys/fs/btrfs", v.id, "devinfo")
	entries := storageEntries(dir)
	missing := 0
	complete := len(entries) > 0
	for _, id := range entries {
		switch readText(filepath.Join(dir, id, "missing")) {
		case "0":
		case "1":
			missing++
		default:
			complete = false
		}
	}
	if complete {
		count := len(entries)
		present := count - missing
		a.Configured = &count
		a.Active = &present
		a.Failed = &missing
		if missing > 0 {
			a.Health = "degraded"
		} else {
			a.Health = "all present"
		}
	}
	for _, name := range v.active {
		d := owners[name]
		if d == nil {
			continue
		}
		ioID := d.ID
		if name != d.Name {
			ioID = storageID("btrfs-member:" + v.id + ":" + d.ID + ":" + name)
		}
		a.Members = append(a.Members, StorageMember{DeviceID: d.ID, IOID: ioID, Name: name, State: "present", CapacityBytes: storageMemberSize(filepath.Join(r.root, "sys/class/block", name, "size"))})
	}
	return a
}
