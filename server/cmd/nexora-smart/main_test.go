package main

import (
	"errors"
	"testing"
)

func TestSummary(t *testing.T) {
	for _, tc := range []struct{ raw, want string }{
		{`{"smart_status":{"passed":true},"temperature":{"current":32}}`, "Healthy"},
		{`{"smart_status":{"passed":false},"nvme_smart_health_information_log":{"critical_warning":2}}`, "Failing"},
		{`{"nvme_smart_health_information_log":{"percentage_used":101}}`, "Warning"},
		{`{"temperature":{"current":24}}`, "Unavailable"},
	} {
		if h := summary([]byte(tc.raw)); h == nil || h.Status != tc.want {
			t.Fatal(tc, h)
		}
	}
	if summary([]byte("{}")) != nil || summary([]byte("bad")) != nil {
		t.Fatal("invented reading")
	}
}

func TestClassifyUnavailableSMART(t *testing.T) {
	for _, test := range []struct {
		exit int
		data string
		want string
	}{
		{standbyExitCode, `{}`, "sleeping"},
		{unsupportedPowerCheckExitCode, `{}`, "unsupported"},
		{2, `{"smartctl":{"messages":[{"string":"open device: Permission denied"}]}}`, "permission_denied"},
		{-1, "", "collection_failed"},
	} {
		if got := classifyHealth([]byte(test.data), test.exit, errors.New("fixture exit")); got.Reason != test.want || got.TemperatureC != nil {
			t.Fatalf("exit %d: %+v", test.exit, got)
		}
	}
}
