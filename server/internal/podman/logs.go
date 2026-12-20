package podman

import (
	"bytes"
	"context"
	"encoding/json"
	"math"
	"regexp"
	"strconv"
	"strings"
	"time"
)

type Stats struct {
	CPUPercent         *float64 `json:"cpu_percent,omitempty"`
	MemoryBytes        *uint64  `json:"memory_bytes,omitempty"`
	MemoryLimitBytes   *uint64  `json:"memory_limit_bytes,omitempty"`
	NetworkInputBytes  *uint64  `json:"network_input_bytes,omitempty"`
	NetworkOutputBytes *uint64  `json:"network_output_bytes,omitempty"`
	BlockInputBytes    *uint64  `json:"block_input_bytes,omitempty"`
	BlockOutputBytes   *uint64  `json:"block_output_bytes,omitempty"`
}

func (r *Runtime) containerStats(ctx context.Context, owner Context, id string) (Stats, error) {
	var stats Stats
	row, err := r.inspectContainer(ctx, owner, id)
	if err != nil {
		return stats, err
	}
	if row.HostConfig.Memory > 0 {
		limit := uint64(row.HostConfig.Memory)
		stats.MemoryLimitBytes = &limit
	}
	if !row.State.Running {
		return stats, nil
	}
	out, err := r.command(ctx, owner, "podman", "container", "stats", "--no-stream", "--no-trunc", "--format", "json", "--", id)
	if err != nil {
		return stats, err
	}
	rows, err := decodeRows[struct {
		ID              string `json:"id"`
		CPU             string `json:"cpu_percent"`
		Memory          string `json:"mem_usage"`
		NetworkIO       string `json:"net_io"`
		LegacyNetworkIO string `json:"netio"`
		BlockIO         string `json:"block_io"`
		LegacyBlockIO   string `json:"blocki"`
	}](out)
	if err != nil {
		return stats, err
	}
	if len(rows) != 1 || rows[0].ID != id {
		return stats, unavailable()
	}
	values := rows[0]
	if p, err := strconv.ParseFloat(strings.TrimSuffix(values.CPU, "%"), 64); err == nil && !math.IsNaN(p) && !math.IsInf(p, 0) && p >= 0 && strings.HasSuffix(values.CPU, "%") {
		stats.CPUPercent = &p
	}
	stats.MemoryBytes, _ = bytePair(values.Memory)
	if owner.UID == 0 {
		network := values.NetworkIO
		if network == "" {
			network = values.LegacyNetworkIO
		}
		stats.NetworkInputBytes, stats.NetworkOutputBytes = bytePair(network)
	}
	block := values.BlockIO
	if block == "" {
		block = values.LegacyBlockIO
	}
	stats.BlockInputBytes, stats.BlockOutputBytes = bytePair(block)
	return stats, nil
}

func bytePair(value string) (*uint64, *uint64) {
	first, second, ok := strings.Cut(value, "/")
	if !ok {
		return nil, nil
	}
	return humanBytes(first), humanBytes(second)
}

var quantity = regexp.MustCompile(`^([0-9]+(?:\.[0-9]+)?)\s*(B|[kKMGTPE](?:i)?B)$`)

func humanBytes(value string) *uint64 {
	parts := quantity.FindStringSubmatch(strings.TrimSpace(value))
	if parts == nil {
		return nil
	}
	num, err := strconv.ParseFloat(parts[1], 64)
	if err != nil {
		return nil
	}
	if parts[2] != "B" {
		suffix := strings.ToUpper(parts[2])
		radix := 1000.0
		if strings.Contains(suffix, "I") {
			radix = 1024
		}
		num *= math.Pow(radix, float64(strings.IndexByte("KMGTPE", suffix[0])+1))
	}
	if math.IsInf(num, 0) || num >= math.Exp2(64) {
		return nil
	}
	valueBytes := uint64(math.Round(num))
	return &valueBytes
}

const logCount = 200
const logBytes = 128 << 10

type LogLine struct {
	Timestamp string `json:"timestamp,omitempty"`
	Message   string `json:"message"`
}

type Logs struct {
	Lines     []LogLine `json:"lines"`
	Truncated bool      `json:"truncated"`
}

// Applications can log sensitive material without labeling it. These checks
// remove common structured credential and environment disclosures.
var sensitiveLog = regexp.MustCompile(`(?i)(password|passwd|credential|authorization|bearer|(?:api|access|refresh)[._ -]?(?:key|token)|(?:registry|docker|podman)[._ -]?auth|client[._ -]?secret|secret[._ -]?key|-----BEGIN [A-Z ]*PRIVATE KEY|://[^\s@]+:[^\s@]+@|(?:^|\s)[A-Z][A-Z0-9_]{2,}=)`)

func logMessage(value string) string {
	if sensitiveLog.MatchString(value) {
		return "[Sensitive log line omitted]"
	}
	return textField(value, 2048)
}

func (r *Runtime) logs(ctx context.Context, owner Context, kind, id string) (Logs, error) {
	result := Logs{Lines: []LogLine{}}
	var (
		out []byte
		err error
	)
	tail := strconv.Itoa(logCount)
	if kind == "services" {
		units, lookupErr := r.showUnits(ctx, owner, id)
		if lookupErr != nil {
			return result, lookupErr
		}
		if len(units) != 1 || !safeService(id) || !units[0].podmanRelated() {
			return result, absent()
		}
		scope := "--system"
		if owner.UID != 0 {
			scope = "--user"
		}
		out, err = r.command(ctx, owner, "journalctl", scope, "--no-pager", "--quiet", "--output=json", "--output-fields=MESSAGE,__REALTIME_TIMESTAMP", "--lines="+tail, "--unit="+id)
	} else {
		if _, err := r.inspectContainer(ctx, owner, id); err != nil {
			return result, err
		}
		out, err = r.command(ctx, owner, "podman", "container", "logs", "--timestamps", "--tail", tail, "--", id)
	}
	if err != nil {
		return result, err
	}

	if len(out) > logBytes {
		result.Truncated = true
		out = out[len(out)-logBytes:]
		if next := bytes.IndexByte(out, '\n'); next >= 0 {
			out = out[next+1:]
		}
	}
	lines := bytes.Split(bytes.TrimSuffix(out, []byte{'\n'}), []byte{'\n'})
	if len(lines) >= logCount {
		result.Truncated = true
		lines = lines[len(lines)-logCount:]
	}
	for _, raw := range lines {
		if len(raw) == 0 {
			continue
		}
		var line LogLine
		if kind == "services" {
			var event struct {
				Timestamp string `json:"__REALTIME_TIMESTAMP"`
				Message   string `json:"MESSAGE"`
			}
			if json.Unmarshal(raw, &event) != nil {
				continue
			}
			if micros, err := strconv.ParseInt(event.Timestamp, 10, 64); err == nil && micros > 0 {
				line.Timestamp = time.UnixMicro(micros).UTC().Format(time.RFC3339Nano)
			}
			line.Message = logMessage(event.Message)
		} else {
			timestamp, message, found := strings.Cut(string(raw), " ")
			line.Message = logMessage(string(raw))
			if t, err := time.Parse(time.RFC3339Nano, timestamp); found && err == nil {
				line.Timestamp = t.UTC().Format(time.RFC3339Nano)
				line.Message = logMessage(message)
			}
		}
		if len(raw) > 2048 {
			result.Truncated = true
		}
		result.Lines = append(result.Lines, line)
	}
	return result, nil
}
