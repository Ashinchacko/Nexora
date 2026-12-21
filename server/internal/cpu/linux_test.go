package cpu

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func writeCPUFixture(t *testing.T, root string, files map[string]string) {
	t.Helper()
	for name, contents := range files {
		path := filepath.Join(root, name)
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte(contents), 0600); err != nil {
			t.Fatal(err)
		}
	}
}

func TestReaderLinuxCountersTopologyAndClocks(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"proc/stat": "cpu  1 2 3 4 5 6 7 8 100 200\n" +
			"cpu0 1 2 3 4 5 6 7 8 900 900\n" +
			"cpu2 0 0 0 0 0 0 0 0\n" +
			"cpu7 1 2 3 4 bad 6 7 8\n" +
			"cpu9 9 8 7 6 5 4 3 2\n" +
			"intr 0\n",
		"proc/cpuinfo": "processor\t: 0\nmodel\t: 23\nmodel name\t: Test 8-Core Processor\n",
		"proc/loadavg": "0.00 1.23 4.56 1/2 34\n",
		"sys/devices/system/cpu/cpu0/topology/physical_package_id": "0\n",
		"sys/devices/system/cpu/cpu0/topology/core_id":             "7\n",
		"sys/devices/system/cpu/cpu2/topology/physical_package_id": "0\n",
		"sys/devices/system/cpu/cpu2/topology/core_id":             "7\n",
		"sys/devices/system/cpu/cpu9/topology/physical_package_id": "1\n",
		"sys/devices/system/cpu/cpu9/topology/core_id":             "7\n",
		"sys/devices/system/cpu/cpu0/cpufreq/base_frequency":       "2500000\n",
		"sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_cur_freq":     "1800000\n",
		"sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq":     "800000\n",
		"sys/devices/system/cpu/cpu2/cpufreq/cpuinfo_cur_freq":     "bad\n",
		"sys/devices/system/cpu/cpu2/cpufreq/scaling_cur_freq":     "2700000\n",
		"sys/devices/system/cpu/cpu9/cpufreq/base_frequency":       "2500000\n",
		"sys/devices/system/cpu/cpu9/cpufreq/cpuinfo_max_freq":     "5000000\n",
		"sys/devices/system/cpu/cpu5/cpufreq/base_frequency":       "4500000\n",
		"sys/devices/system/cpu/cpu5/cpufreq/scaling_cur_freq":     "3000000\n",
	})
	reader := NewReader(root)
	reading, err := reader.Read()
	if err != nil {
		t.Fatal(err)
	}
	counters := [8]uint64{1, 2, 3, 4, 5, 6, 7, 8}
	if reading.Total != counters || !reflect.DeepEqual(reading.CPUs, map[int][8]uint64{
		0: counters, 2: {}, 9: {9, 8, 7, 6, 5, 4, 3, 2},
	}) {
		t.Fatalf("unexpected counters: %+v", reading)
	}
	if reading.Model != "Test 8-Core Processor" || reading.PhysicalCores == nil || *reading.PhysicalCores != 2 {
		t.Fatalf("unexpected CPU metadata: %+v", reading)
	}
	if reading.BaseMHz == nil || *reading.BaseMHz != 2500 || reading.CurrentMHz == nil || *reading.CurrentMHz != 2250 {
		t.Fatalf("unexpected CPU frequency: %+v", reading)
	}
	for i, value := range []float64{0, 1.23, 4.56} {
		if reading.Load[i] == nil || *reading.Load[i] != value {
			t.Fatalf("expected load %v at index %d, got %+v", value, i, reading.Load)
		}
	}

	writeCPUFixture(t, root, map[string]string{
		"proc/stat": "cpu 2 3 4 5 6 7 8 9\ncpu0 1 2 3 4 5 6 7 8\ncpu5 1 2 3 4 5 6 7 8\n",
	})
	reading, err = reader.Read()
	if err != nil {
		t.Fatal(err)
	}
	if len(reading.CPUs) != 2 || reading.CPUs[5] != counters || reading.PhysicalCores != nil || reading.BaseMHz != nil ||
		reading.CurrentMHz == nil || *reading.CurrentMHz != 2400 {
		t.Fatalf("unexpected reading after CPU hotplug: %+v", reading)
	}
}

func TestReaderLinuxOptionalFieldsAndARM(t *testing.T) {
	root := t.TempDir()
	reader := NewReader(root)
	if _, err := reader.Read(); err == nil {
		t.Fatal("expected missing proc stat to fail")
	}
	writeCPUFixture(t, root, map[string]string{
		"proc/stat": "cpu 1 2 3\ncpu0 1 2 3 4 5 6 7 8\n",
	})
	if _, err := reader.Read(); err == nil {
		t.Fatal("expected truncated aggregate counters to fail")
	}
	writeCPUFixture(t, root, map[string]string{
		"proc/stat":    "cpu 1 2 3 4 5 6 7 8\ncpu0 1 2 3 4 5 6 7 8\n",
		"proc/cpuinfo": "processor : 0\nCPU implementer : 0x41\nCPU part : 0xd03\n",
		"proc/loadavg": "NaN +Inf 0.00\n",
		"sys/devices/system/cpu/cpu0/topology/physical_package_id": "-1\n",
		"sys/devices/system/cpu/cpu0/topology/core_id":             "0\n",
		"sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq":     "2000000\n",
		"sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq":     "18446744073709551616\n",
	})
	reading, err := reader.Read()
	if err != nil {
		t.Fatal(err)
	}
	if reading.Model != "ARM CPU (implementer 0x41, part 0xd03)" || reading.BaseMHz != nil || reading.CurrentMHz != nil ||
		reading.PhysicalCores != nil || len(reading.Temperatures) != 0 {
		t.Fatalf("unexpected optional CPU fields: %+v", reading)
	}
	if reading.Load[0] != nil || reading.Load[1] != nil || reading.Load[2] == nil || *reading.Load[2] != 0 {
		t.Fatalf("unexpected partial load averages: %+v", reading.Load)
	}
	if model := cpuModel("Processor\t: ARMv7 Processor rev 3 (v7l)\nprocessor : 0\n"); model != "ARMv7 Processor rev 3 (v7l)" {
		t.Fatalf("unexpected legacy ARM model %q", model)
	}
}

func TestReaderLinuxPackageTemperatureSelection(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/hwmon/hwmon0/name":          "coretemp\n",
		"sys/class/hwmon/hwmon0/temp1_label":   "Package id 0\n",
		"sys/class/hwmon/hwmon0/temp1_input":   "50375\n",
		"sys/class/hwmon/hwmon0/temp2_label":   "Core 0\n",
		"sys/class/hwmon/hwmon0/temp2_input":   "99000\n",
		"sys/class/hwmon/hwmon1/name":          "coretemp\n",
		"sys/class/hwmon/hwmon1/temp1_label":   "Package id 1\n",
		"sys/class/hwmon/hwmon1/temp1_input":   "61000\n",
		"sys/class/hwmon/hwmon2/name":          "k10temp\n",
		"sys/class/hwmon/hwmon2/temp1_label":   "Tctl\n",
		"sys/class/hwmon/hwmon2/temp1_input":   "72000\n",
		"sys/class/hwmon/hwmon2/temp2_label":   "Tdie\n",
		"sys/class/hwmon/hwmon2/temp2_input":   "58000\n",
		"sys/class/hwmon/hwmon2/temp3_label":   "Tccd1\n",
		"sys/class/hwmon/hwmon2/temp3_input":   "110000\n",
		"sys/class/hwmon/hwmon3/name":          "k10temp\n",
		"sys/class/hwmon/hwmon3/temp1_input":   "52000\n",
		"sys/class/hwmon/hwmon3/temp2_input":   "0\n",
		"sys/class/hwmon/hwmon4/name":          "nvme\n",
		"sys/class/hwmon/hwmon4/temp1_label":   "Package id 2\n",
		"sys/class/hwmon/hwmon4/temp1_input":   "82000\n",
		"sys/class/thermal/thermal_zone0/type": "x86_pkg_temp\n",
		"sys/class/thermal/thermal_zone0/temp": "76000\n",
	})
	got := NewReader(root).readCPUTemperatures()
	want := map[string]float64{"Package id 0": 50.375, "Core 0": 99, "Package id 1": 61, "Tdie": 58, "Tctl": 52}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got temperatures %v, want %v", got, want)
	}
}

func TestReaderLinuxCPUOnlyThermalFallback(t *testing.T) {
	root := t.TempDir()
	writeCPUFixture(t, root, map[string]string{
		"sys/class/hwmon/hwmon0/name":          "coretemp\n",
		"sys/class/hwmon/hwmon0/temp1_label":   "Package id 0\n",
		"sys/class/hwmon/hwmon0/temp1_input":   "-273000\n",
		"sys/class/thermal/thermal_zone0/type": "acpitz\n",
		"sys/class/thermal/thermal_zone0/temp": "75000\n",
		"sys/class/thermal/thermal_zone1/type": "cpu_thermal\n",
		"sys/class/thermal/thermal_zone1/temp": "45500\n",
		"sys/class/thermal/thermal_zone2/type": "cpu_thermal\n",
		"sys/class/thermal/thermal_zone2/temp": "47250\n",
		"sys/class/thermal/thermal_zone3/type": "cpu-vrm\n",
		"sys/class/thermal/thermal_zone3/temp": "95000\n",
	})
	got := NewReader(root).readCPUTemperatures()
	want := map[string]float64{"cpu_thermal (thermal_zone1)": 45.5, "cpu_thermal (thermal_zone2)": 47.25}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got temperatures %v, want %v", got, want)
	}
}
