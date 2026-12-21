package main

import (
	"testing"
	"time"

	"nexora/server/internal/cpu"
)

func TestDriveEvidenceTrustAndCounters(t *testing.T) {
	data := []byte(`{
		"model_name":"fixture", "serial_number":"serial-a",
		"ata_smart_attributes":{"table":[
			{"id":197,"name":"Current_Pending_Sector","raw":{"value":2}},
			{"id":199,"name":"UDMA_CRC_Error_Count","raw":{"value":25}},
			{"id":198,"name":"Vendor_Packed","raw":{"value":65536}},
			{"id":5,"name":"Reallocated_Sector_Ct","raw":{"value":0}}
		]},
		"ata_smart_self_test_log":{"standard":{"table":[{"status":{"value":112}}]}},
		"nvme_smart_health_information_log":{"critical_warning":4,"available_spare":3,
			"available_spare_threshold":10,"media_errors":5}
	}`)
	now := time.Unix(1234, 0)
	props := map[string]string{"ID_MODEL": "fixture", "ID_WWN": "0x1001"}
	got := makeEvidence("sda", "11", &cpu.StorageHealth{Status: "Failing"}, data, props, now)
	if got.Identity == "" || got.Model != "fixture" || got.Name != "sda" || got.DiskSeq != "11" || got.SampledAt != 1234 ||
		got.Counters["pending"] != 2 || got.Counters["crc"] != 25 || got.Counters["media_errors"] != 5 ||
		got.FailingSelfTest == nil || !*got.FailingSelfTest || got.NVMeCritical == nil || *got.NVMeCritical != 4 ||
		got.Spare == nil || *got.Spare != 3 || got.SpareThreshold == nil || *got.SpareThreshold != 10 {
		t.Fatalf("unexpected evidence: %+v", got)
	}
	if _, present := got.Counters["uncorrectable"]; present {
		t.Fatal("vendor-specific ATA raw value was accepted")
	}
	if count, present := got.Counters["reallocated"]; !present || count != 0 {
		t.Fatal("verified zero was not retained")
	}
	sleeping := makeEvidence("sdb", "22", &cpu.StorageHealth{Status: "Unavailable", Reason: "sleeping"}, data, props, now)
	if sleeping.Identity != got.Identity || sleeping.Reason != "sleeping" || len(sleeping.Counters) != 0 ||
		sleeping.NVMeCritical != nil || sleeping.FailingSelfTest != nil {
		t.Fatalf("standby response borrowed unverified readings: %+v", sleeping)
	}
	props["ID_WWN"] = "0x1002"
	replacement := makeEvidence("sda", "22", &cpu.StorageHealth{Status: "Unavailable", Reason: "sleeping"}, nil, props, now)
	if replacement.Identity == "" || replacement.Identity == got.Identity {
		t.Fatal("new physical device reused old identity")
	}
}

func TestDriveEvidenceNeverUsesTemporaryNameAsIdentity(t *testing.T) {
	for _, value := range []string{"", "unknown", "0x0000"} {
		if got := stableIdentity("fixture", value, value); got != "" {
			t.Fatalf("unexpected identity %q for %q", got, value)
		}
	}
	got := makeEvidence("sda", "1", &cpu.StorageHealth{Status: "Unavailable"}, nil, nil, time.Unix(1, 0))
	if got.Identity != "" || got.Temperature != nil {
		t.Fatalf("missing evidence fabricated: %+v", got)
	}
}
