package cpu

import (
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func TestStorageInventoryAndSubvolumes(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sdd/dev":              "8:48",
		"sys/class/block/sdd/queue/rotational": "0",
		"sys/class/block/sdd/device/model":     "My SSD",
		"sys/class/block/sdd/size":             "10000",
		"run/udev/data/b8:48":                  "E:ID_ATA_SATA=1\nE:ID_SERIAL_SHORT=id-ssd\n",
		"sys/class/block/sdd/sdd1/dev":         "8:49", "sys/class/block/sdd/sdd1/size": "1000", "sys/class/block/sdd/sdd1/partition": "1",
		"sys/class/block/sdd/sdd2/dev": "8:50", "sys/class/block/sdd/sdd2/size": "8900", "sys/class/block/sdd/sdd2/partition": "2",
		"sys/fs/btrfs/testfs/devices/sdd2/dev": "8:50", "sys/fs/btrfs/testfs/allocation/data/single/used_bytes": "10",
		"sys/class/block/loop0/dev": "7:0", "sys/class/block/zram0/dev": "252:0",
		"boot/empty": "", "var/log/empty": "", "home path/empty": "",
		"proc/self/mountinfo": "1 1 0:19 /@ / rw - btrfs /dev/sdd2 rw\n2 1 0:21 /@log /var/log rw - btrfs /dev/sdd2 rw\n3 1 0:22 /@home /home\\040path rw - btrfs /dev/sdd2 rw\n4 1 8:49 / /boot rw - vfat /dev/sdd1 rw\n5 1 8:49 /foo /bind rw - vfat /dev/sdd1 rw\n",
	})
	for _, part := range []string{"sdd1", "sdd2"} {
		if err := os.Symlink("sdd/"+part, filepath.Join(root, "sys/class/block", part)); err != nil {
			t.Fatal(err)
		}
	}
	devices, err := NewReader(root).ReadStorage()
	if err != nil || len(devices) != 1 {
		t.Fatal(devices, err)
	}
	d := devices[0]
	if !d.System || d.Kind != "SSD" || d.Transport != "SATA" || d.Model != "My SSD" || d.Serial != "id-ssd" || len(d.ID) != 32 || *d.CapacityBytes != 5120000 || *d.UnallocatedBytes != 51200 || len(d.Partitions) != 2 {
		t.Fatalf("disk %+v", d)
	}
	if len(d.Filesystems) != 2 || len(d.Filesystems[0].Mounts) != 3 || !slices.Contains(d.Filesystems[0].Mounts, "/home path") || d.Filesystems[0].Profile != "data single" || len(d.Filesystems[1].Mounts) != 2 {
		t.Fatal(d.Filesystems)
	}
	for _, fs := range d.Filesystems {
		if fs.TotalBytes == nil || *fs.TotalBytes <= 0 || *fs.UsedBytes+*fs.AvailableBytes > *fs.TotalBytes {
			t.Fatal(fs)
		}
	}
}

func TestStorageMultiDeviceAndUnmounted(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sda/dev": "8:0", "sys/class/block/sda/queue/rotational": "1", "sys/class/block/sda/size": "500",
		"run/udev/data/b8:0":          "E:ID_BUS=usb\nE:ID_WWN=12345\n",
		"sys/class/block/nvme0n1/dev": "259:0", "sys/class/block/nvme0n1/size": "1000",
		"sys/fs/btrfs/pool/devices/sda/dev": "8:0", "sys/fs/btrfs/pool/devices/nvme0n1/dev": "259:0",
		"sys/fs/btrfs/pool/allocation/data/raid1/used_bytes": "1",
		"sys/class/block/sdb/dev":                            "8:16", "sys/class/block/sdb/size": "1000",
		"run/udev/data/b8:16": "E:ID_FS_USAGE=filesystem\nE:ID_FS_TYPE=btrfs\nE:ID_FS_UUID=offline\n",
		"proc/self/mountinfo": "1 1 0:11 / / rw - btrfs /dev/sda rw\n2 1 0:12 /a /vol rw - btrfs /dev/nvme0n1 rw\n",
	})
	devices, err := NewReader(root).ReadStorage()
	if err != nil || len(devices) != 4 {
		t.Fatal(devices, err)
	}
	for _, d := range devices {
		if d.RAID != nil || d.UnallocatedBytes != nil {
			t.Fatal(d)
		}
		switch d.Name {
		case "sda":
			if !d.System || d.Kind != "HDD" || d.Transport != "USB" || len(d.Filesystems) != 0 {
				t.Fatal(d)
			}
		case "nvme0n1":
			if !d.System || d.Transport != "NVMe" || len(d.Filesystems) != 0 {
				t.Fatal(d)
			}
		case "sdb":
			if d.System || len(d.Filesystems) != 1 || d.Filesystems[0].UsedBytes != nil {
				t.Fatal(d)
			}
		case "btrfs-pool":
			if d.Kind != "Logical" || len(d.ChildIDs) != 2 || len(d.Filesystems) != 1 || d.Filesystems[0].Profile != "data raid1" || d.Filesystems[0].TotalBytes == nil {
				t.Fatal(d)
			}
		default:
			t.Fatal(d)
		}
	}
}

func TestStorageLogicalRootAndStableIdentifier(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/block/sda/dev": "8:0", "sys/class/block/sda/size": "1000", "sys/class/block/sda/wwid": "wwid-one",
		"sys/class/block/md42/dev": "9:42", "sys/class/block/md42/md/uuid": "md-uuid", "sys/class/block/md42/slaves/sda/dev": "8:0",
		"sys/class/block/dm-0/dev": "253:0", "sys/class/block/dm-0/dm/uuid": "mapper-uuid", "sys/class/block/dm-0/dm/name": "decrypted", "sys/class/block/dm-0/slaves/md42/dev": "9:42",
		"proc/self/mountinfo": "1 1 253:0 / / rw - ext4 /dev/mapper/decrypted rw\n",
	})
	d, err := NewReader(root).ReadStorage()
	if err != nil || len(d) != 3 {
		t.Fatal(d, err)
	}
	for _, v := range d {
		if !v.System {
			t.Fatal(v)
		}
		if v.Name == "dm-0" {
			if len(v.Filesystems) != 1 || v.Kind != "Logical" {
				t.Fatal(v)
			}
		} else if len(v.Filesystems) != 0 {
			t.Fatal(v)
		}
		if v.Name == "md42" && v.Kind != "RAID" {
			t.Fatal(v)
		}
	}
	if err := os.Rename(filepath.Join(root, "sys/class/block/sda"), filepath.Join(root, "sys/class/block/sdz")); err != nil {
		t.Fatal(err)
	}
	after, err := NewReader(root).ReadStorage()
	if err != nil || len(after) != 3 {
		t.Fatal(after, err)
	}
	for _, before := range d {
		if before.Name == "sda" && !slices.ContainsFunc(after, func(v StorageDevice) bool { return v.Name == "sdz" && v.ID == before.ID }) {
			t.Fatal("renumbering lost identity")
		}
	}
}

func TestLongATAName(t *testing.T) {
	if storageModel(`FULL\x20MODEL\x2f123456789\x20`) != "FULL MODEL/123456789" || storageModel(`bad\x00name`) != "" {
		t.Fatal("unsafe or truncated model")
	}
}
