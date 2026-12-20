//go:build linux

package storage

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"
)

type storageFixture struct {
	dir string
	t   *testing.T
}

func (f storageFixture) write(name, contents string) {
	f.t.Helper()
	path := filepath.Join(f.dir, name)
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		f.t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(contents), 0644); err != nil {
		f.t.Fatal(err)
	}
}

func (f storageFixture) symlink(target, link string) {
	f.t.Helper()
	path := filepath.Join(f.dir, link)
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		f.t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(f.dir, target), path); err != nil {
		f.t.Fatal(err)
	}
}

func (f storageFixture) node(name, path, number, size string) string {
	path = "sys/devices/" + path
	f.write(path+"/dev", number)
	f.write(path+"/size", size)
	f.symlink(path, "sys/class/block/"+name)
	return path
}

func TestDiscoveryFilesystemDedupAndMD(t *testing.T) {
	f := storageFixture{t.TempDir(), t}
	system := f.node("nvme0n1", "pci0/nvme0/block/nvme0n1", "259:0", "1000")
	f.write(system+"/device/model", "System SSD")
	f.write(system+"/wwid", "eui.stable")
	partition := f.node("nvme0n1p1", "pci0/nvme0/block/nvme0n1/nvme0n1p1", "259:1", "700")
	f.write(partition+"/partition", "1")
	f.write(partition+"/start", "100")
	disk := f.node("sda", "pci0/ata1/block/sda", "8:0", "2000")
	f.write(disk+"/device/model", "Array disk")
	f.write(disk+"/queue/rotational", "1")
	f.write(disk+"/diskseq", "44")
	member := f.node("sda1", "pci0/ata1/block/sda/sda1", "8:1", "1400")
	f.write(member+"/partition", "1")
	f.write(member+"/start", "20")
	usb := f.node("sdb", "pci0/usb2/block/sdb", "8:16", "2000")
	f.write(usb+"/device/model", "Spare USB disk")
	f.write(usb+"/removable", "1")
	md := f.node("md127", "virtual/block/md127", "9:127", "1200")
	f.write(md+"/md/uuid", "stable-md")
	f.write(md+"/md/level", "raid5")
	f.write(md+"/md/array_state", "active")
	f.write(md+"/md/raid_disks", "2")
	f.write(md+"/md/degraded", "1")
	f.write(md+"/md/sync_action", "recover")
	f.write(md+"/md/sync_completed", "25 / 100")
	f.write(md+"/md/dev-sda1/slot", "0")
	f.write(md+"/md/dev-sda1/state", "in_sync")
	f.write(md+"/md/dev-sdb/slot", "none")
	f.write(md+"/md/dev-sdb/state", "spare")
	f.node("loop0", "virtual/block/loop0", "7:0", "1000")
	f.write("proc/self/mountinfo", "1 0 259:1 / / rw - ext4 /dev/nvme0n1p1 rw\n"+
		"2 0 259:1 /srv /bind\\040mount rw - ext4 /dev/nvme0n1p1 rw\n"+
		"3 0 9:127 / /array rw - xfs /dev/md127 rw\n"+
		"4 0 8:16 / /usb rw - ext4 /dev/sdb rw\n")
	calls := 0
	inventory, err := readLinux(f.dir, func(path string) (statBlocks, error) {
		calls++
		mountID := uint64(1)
		if filepath.Base(path) == "array" {
			mountID = 3
		}
		// The USB mount changed underneath mountinfo. Its statistics belong to another mount.
		return statBlocks{100, 70, 60, 4096, mountID}, nil
	})
	if err != nil || len(inventory.Devices) != 3 || len(inventory.Arrays) != 1 || calls != 3 {
		t.Fatalf("inventory=%+v statfs uses=%d err=%v", inventory, calls, err)
	}
	systemDisk, memberDisk, usbDisk := inventory.Devices[0], inventory.Devices[1], inventory.Devices[2]
	if systemDisk.Kind != "nvme" || !systemDisk.System || *systemDisk.UsedBytes != 30*4096 ||
		*systemDisk.AvailableBytes != 60*4096 || *systemDisk.UnallocatedBytes != 300*512 ||
		!contains(systemDisk.Filesystems[0].MountPoints, "/bind mount") {
		t.Fatalf("root disk: %+v", systemDisk)
	}
	if memberDisk.Kind != "hdd" || memberDisk.Health == "healthy" || memberDisk.DiskSequence != 44 ||
		memberDisk.UsedBytes != nil || memberDisk.UnallocatedBytes != nil || len(memberDisk.RAIDIDs) != 1 {
		t.Fatalf("member disk: %+v", memberDisk)
	}
	if usbDisk.Kind != "usb" || !usbDisk.Removable || usbDisk.UsedBytes != nil {
		t.Fatalf("USB disk: %+v", usbDisk)
	}
	array := inventory.Arrays[0]
	if array.Level != "raid5" || array.Health != "warning" || *array.CapacityBytes != 1200*512 ||
		*array.ActiveMembers != 1 || *array.SpareMembers != 1 || *array.SyncProgressPercent != 25 ||
		len(array.Members) != 3 || array.Members[0].DeviceID != memberDisk.ID ||
		array.Members[0].Device != "sda1" || *array.Members[0].CapacityBytes != 1400*512 ||
		array.Members[1].State != "missing" || *array.Members[1].Slot != 1 ||
		array.Members[2].State != "spare" || len(array.Filesystems) != 1 {
		t.Fatalf("array: %+v members: %+v", array, array.Members)
	}
}

func TestDiscoveryMultiDeviceBtrfs(t *testing.T) {
	f := storageFixture{t.TempDir(), t}
	for i, name := range []string{"sda", "sdb"} {
		node := f.node(name, "pci/ata"+fmt.Sprint(i)+"/block/"+name, "8:"+fmt.Sprint(i*16), "4000")
		f.write(node+"/device/model", "Disk")
		f.symlink(node, "sys/fs/btrfs/fixture-uuid/devices/"+name)
	}
	f.write("sys/fs/btrfs/fixture-uuid/allocation/data/raid1/total_bytes", "100")
	f.write("proc/self/mountinfo", "1 0 0:30 /@ / rw - btrfs /dev/sda rw\n"+
		"2 0 0:31 /@home /home rw - btrfs /dev/sdb rw\n")
	reads := 0
	inventory, err := readLinux(f.dir, func(_ string) (statBlocks, error) {
		reads++
		return statBlocks{100, 100, 90, 4096, 1}, nil
	})
	if err != nil || len(inventory.Devices) != 3 || len(inventory.Arrays) != 0 || reads != 1 {
		t.Fatalf("inventory=%+v reads=%d err=%v", inventory, reads, err)
	}
	for _, d := range inventory.Devices[:2] {
		if !d.System || d.UsedBytes != nil {
			t.Fatalf("physical disk: %+v", d)
		}
	}
	volume := inventory.Devices[2]
	if volume.Kind != "volume" || volume.Transport != "btrfs" || volume.CapacityBytes != nil || *volume.UsedBytes != 0 ||
		!contains(volume.Filesystems[0].Profiles, "data:raid1") || len(volume.Filesystems[0].MountPoints) != 2 {
		t.Fatalf("volume: %+v", volume)
	}
}

func TestSMARTHealthEvidence(t *testing.T) {
	d := Device{Health: "unavailable"}
	applySMART(&d, []byte(`{"smartctl":{"exit_status":2}}`))
	if d.Health != "unavailable" {
		t.Fatal(d.Health)
	}
	applySMART(&d, []byte(`{"smart_status":{"passed":true},"nvme_smart_health_information_log":{"critical_warning":2,"temperature":48,"power_on_hours":20,"percentage_used":11}}`))
	if d.Health != "warning" || *d.TemperatureC != 48 || *d.PowerOnHours != 20 || *d.WearPercent != 11 {
		t.Fatalf("%+v", d)
	}
	d = Device{Health: "unavailable"}
	applySMART(&d, []byte(`{"smart_status":{"passed":false}}`))
	if d.Health != "failing" {
		t.Fatal(d.Health)
	}
}

func TestHealthCacheRejectsStaleAndRecycledDevices(t *testing.T) {
	now := time.Unix(20_000, 0)
	snapshot := healthCache{Version: 1, TimestampMS: now.Add(-time.Minute).UnixMilli(),
		Disks: []healthReading{{Device: "sda", Sequence: 17, Health: "healthy"}}}
	current := []Device{{ID: "old", Device: "sda", DiskSequence: 18, Health: "unavailable"}}
	if got := mergeHealth(current, snapshot, now); len(got) != 0 || current[0].Health != "unavailable" {
		t.Fatalf("stale device cache matched: %v %+v", got, current)
	}
	current[0].DiskSequence = 17
	if got := mergeHealth(current, snapshot, now.Add(20*time.Minute)); len(got) != 0 {
		t.Fatalf("expired cache matched: %v", got)
	}
	if got := mergeHealth(current, snapshot, now); !got["old"] || current[0].Health != "healthy" ||
		current[0].SMARTObservedAtMS != snapshot.TimestampMS {
		t.Fatalf("fresh matching observation missing: %v %+v", got, current)
	}
}

func contains(values []string, needle string) bool {
	for _, value := range values {
		if value == needle {
			return true
		}
	}
	return false
}
