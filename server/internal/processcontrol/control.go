// Package processcontrol implements a one-shot, unprivileged SSH command.
package processcontrol

import (
	"bytes"
	"encoding/json"
	"io"
	"log/syslog"
	"os"
	"regexp"
	"strings"
	"time"
	"unicode"
)

type Request struct {
	PID           int    `json:"pid"`
	Start         uint64 `json:"start_ticks"`
	Boot          string `json:"boot_id"`
	Action        string `json:"action"`
	ID            string `json:"request_id"`
	Administrator string `json:"administrator"`
}

var requestID = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,80}$`)

func decode(in io.Reader) (Request, bool) {
	data, err := io.ReadAll(io.LimitReader(in, 2049))
	if err != nil || len(data) > 2048 {
		return Request{}, false
	}
	d := json.NewDecoder(bytes.NewReader(data))
	d.DisallowUnknownFields()
	var r Request
	if d.Decode(&r) != nil || d.Decode(new(any)) != io.EOF || !requestID.MatchString(r.ID) ||
		strings.TrimSpace(r.Administrator) == "" || len(r.Administrator) > 128 || strings.IndexFunc(r.Administrator, unicode.IsControl) >= 0 ||
		r.PID <= 0 || r.PID > 1<<22 || r.Start == 0 || len(r.Boot) != 36 {
		return Request{}, false
	}
	_, ok := signals[r.Action]
	return r, ok || r.Action == "check"
}

func Run(in io.Reader) string {
	r, ok := decode(in)
	if !ok {
		return "invalid_request"
	}
	result := "permission_denied"
	p, err := loadPolicy()
	if r.Action == "check" && err != nil {
		return result
	}
	audit, logErr := syslog.New(syslog.LOG_AUTH|syslog.LOG_NOTICE, "nexora-process")
	if logErr != nil {
		return "unavailable"
	}
	defer audit.Close()
	if r.Action == "check" {
		return p.act(r)
	}
	record := func(outcome string) error {
		data, _ := json.Marshal(struct {
			Request
			UID    int    `json:"ssh_uid"`
			Time   string `json:"timestamp"`
			Result string `json:"result"`
		}{r, os.Getuid(), time.Now().UTC().Format(time.RFC3339Nano), outcome})
		return audit.Notice(string(data))
	}
	if record("requested") != nil {
		return "unavailable"
	}
	if err == nil {
		result = p.act(r)
	}
	// If the log disappears after delivery, never retry or imply failure to send.
	_ = record(result)
	return result
}
