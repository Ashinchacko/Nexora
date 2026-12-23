package nexora

import (
	"context"
	"encoding/json"
	"fmt"
	"strconv"
	"time"

	"nexora/server/internal/cpu"
)

type notificationThreshold struct {
	bad, good int
}

type notificationObserver struct {
	store *Store
	latch map[string]notificationThreshold
}

func (s *Store) ObserveNotifications(ctx context.Context, sampler *cpu.Sampler, expiry time.Time, report func(error)) {
	observer := notificationObserver{store: s, latch: map[string]notificationThreshold{}}
	ticker := time.NewTicker(20 * time.Second)
	defer ticker.Stop()
	round := 0
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			err := observer.observe(ctx, sampler, expiry, now, round%3 == 0)
			if err != nil && ctx.Err() == nil && report != nil && round%3 == 0 {
				report(err)
			}
			round++
		}
	}
}

// ObserveConnectivity is called by the existing NetBird interface watchdog.
// Starts without a recorded outage do not create a reconnect notification.
func (s *Store) ObserveConnectivity(ctx context.Context, online bool) error {
	input := NotificationInput{Category: "system", Severity: "warning", Title: "Server connection interrupted",
		Description: "Nexora lost its verified NetBird interface.", Route: "Account & server connection"}
	if online {
		input.Severity = "info"
		input.Title = "Server connection restored"
		input.Description = "Nexora is reachable through the verified NetBird interface again."
	}
	return s.incident(ctx, "netbird-interface", "", input, !online, time.Now())
}

func freshNotificationSample(at int64, now time.Time) bool {
	age := now.Sub(time.UnixMilli(at))
	return at > 0 && age >= -5*time.Second && age <= 15*time.Second
}

func (o *notificationObserver) threshold(ctx context.Context, key string, bad, good bool,
	input NotificationInput, now time.Time) error {
	latch := o.latch[key]
	if bad {
		latch.bad = min(latch.bad+1, 3)
		latch.good = 0
	} else if good {
		latch.bad = 0
		latch.good = min(latch.good+1, 3)
	} else {
		delete(o.latch, key)
		return nil
	}
	// Continue retrying an observed transition until it is persisted.
	o.latch[key] = latch
	if latch.bad == 3 {
		return o.store.incident(ctx, key, "", input, true, now)
	}
	if latch.good == 3 {
		input.Title += " resolved"
		input.Description = "The reading has returned to its normal range."
		input.Severity = "info"
		return o.store.incident(ctx, key, "", input, false, now)
	}
	return nil
}

func (o *notificationObserver) observe(ctx context.Context, sampler *cpu.Sampler, expiry, now time.Time, periodic bool) error {
	cpuSample := sampler.Current()
	memory := sampler.CurrentMemory()
	current := freshNotificationSample(cpuSample.TimestampMS, now)
	monitoring := NotificationInput{Category: "health", Severity: "warning", Title: "Monitoring interruption",
		Description: "Nexora is no longer receiving fresh CPU readings.", Route: "Hardware"}
	if err := o.threshold(ctx, "monitoring", !current, current, monitoring, now); err != nil {
		return err
	}
	if value := cpuSample.UtilizationPercent; current && value != nil {
		alert := NotificationInput{Category: "health", Severity: "warning", Title: "Sustained high CPU usage",
			Description: "CPU utilization remained at or above 95%. Check active workloads.", Route: "Hardware"}
		if err := o.threshold(ctx, "cpu-usage", *value >= 95, *value <= 85, alert, now); err != nil {
			return err
		}
	} else {
		delete(o.latch, "cpu-usage")
	}
	if value := cpuSample.TemperatureCelsius; current && value != nil {
		alert := NotificationInput{Category: "health", Severity: "critical", Title: "CPU temperature warning",
			Description: "The highest observed CPU reading stayed at or above 95 °C. Check cooling and active workloads.", Route: "Hardware"}
		if err := o.threshold(ctx, "cpu-temperature", *value >= 95, *value <= 85, alert, now); err != nil {
			return err
		}
	} else {
		delete(o.latch, "cpu-temperature")
	}
	if value := memory.UsagePercent; freshNotificationSample(memory.TimestampMS, now) && value != nil {
		alert := NotificationInput{Category: "health", Severity: "critical", Title: "Critically low available memory",
			Description: "Memory usage remained at or above 97%. Check memory-intensive services.", Route: "Hardware"}
		if err := o.threshold(ctx, "memory", *value >= 97, *value <= 90, alert, now); err != nil {
			return err
		}
	} else {
		delete(o.latch, "memory")
	}
	if err := o.storage(ctx, sampler.CurrentStorage(), now); err != nil {
		return err
	}
	if err := o.protection(ctx, now); err != nil {
		return err
	}
	if !periodic {
		return nil
	}
	if err := o.services(ctx, now); err != nil {
		return err
	}
	if err := o.updates(ctx, now); err != nil {
		return err
	}
	if err := o.backups(ctx, now); err != nil {
		return err
	}
	if !expiry.IsZero() {
		days := expiry.Sub(now)
		cert := NotificationInput{Category: "security", Severity: "warning", Title: "Server certificate expires soon",
			Description: "Review or renew the HTTPS certificate before " + expiry.UTC().Format("2 January 2006") + ".", Route: "Certificates"}
		if days <= 48*time.Hour {
			cert.Severity = "critical"
		}
		if days > 14*24*time.Hour {
			cert.Severity = "info"
			cert.Title = "Server certificate renewed"
			cert.Description = "The active HTTPS certificate is valid beyond the warning window."
		}
		if err := o.store.incident(ctx, "server-cert-expiry", "", cert, days <= 14*24*time.Hour, now); err != nil {
			return err
		}
	}
	if now.Hour() == 3 && now.Minute() < 1 {
		_, err := o.store.db.ExecContext(ctx, "DELETE FROM notifications WHERE active=0 AND timestamp_ms<?", now.AddDate(0, 0, -90).UnixMilli())
		return err
	}
	return nil
}

func (o *notificationObserver) protection(ctx context.Context, now time.Time) error {
	body, err := readProtectionReport("/run/nexora-drive-protection", now)
	if err != nil {
		return nil
	}
	var report struct {
		Incidents []struct {
			ID, Drive, Risk, Condition, Detail string
			Active                             bool
			Revision                           int
			FirstSeen                          int64  `json:"first_seen"`
			ShutdownAt                         *int64 `json:"shutdown_at"`
		}
	}
	if json.Unmarshal(body, &report) != nil || len(report.Incidents) > 128 {
		return nil
	}
	for _, row := range report.Incidents {
		if len(row.ID) != 32 || row.FirstSeen <= 0 || row.Revision < 1 {
			continue
		}
		level := ""
		switch row.Risk {
		case "low", "medium":
			level = "warning"
		case "high":
			level = "critical"
		}
		if level == "" {
			continue
		}
		input := NotificationInput{Category: "storage", Severity: level, Title: "Drive warning",
			Description: "Review the observed drive health evidence.", Resource: row.ID, Route: "Drive Protection"}
		if row.Drive != "" {
			input.Title = row.Drive + " · " + row.Risk + " risk"
		}
		if row.Detail != "" {
			input.Description = row.Detail
		}
		revision := fmt.Sprintf("%d:%d", row.FirstSeen, row.Revision)
		if row.ShutdownAt != nil {
			input.Description += " Protective shutdown is scheduled. Open Drive Protection to review the warning."
			revision += ":shutdown"
		}
		if !row.Active {
			input.Severity = "info"
			input.Title = "Drive warning resolved"
			input.Description = "Drive Protection no longer reports the condition on " + notificationText(row.Drive, 80) + "."
		}
		if err := o.store.incident(ctx, "drive:"+row.ID, revision, input, row.Active, now); err != nil {
			return err
		}
	}
	return nil
}

func (o *notificationObserver) storage(ctx context.Context, snapshot cpu.StorageSnapshot, now time.Time) error {
	if !freshNotificationSample(snapshot.TimestampMS, now) {
		return nil
	}
	seen := map[string]bool{}
	for _, device := range snapshot.Devices {
		if array := device.RAID; array != nil && device.ID != "" {
			input := NotificationInput{Category: "storage", Severity: "warning", Title: "RAID array degraded",
				Description: "The array reported a failed or missing member.", Resource: device.ID, Route: "Storage"}
			active := true
			switch array.Health {
			case "failed":
				input.Severity, input.Title, input.Description = "critical", "RAID array failed", "The array reported a failed state."
			case "healthy":
				active = false
				input.Severity, input.Title, input.Description = "info", "RAID array recovered", "The array reported a healthy state."
			case "degraded":
			default:
				continue
			}
			if err := o.store.incident(ctx, "raid:"+device.ID, "", input, active, now); err != nil {
				return err
			}
		}
		for _, filesystem := range device.Filesystems {
			if filesystem.UUID == "" || seen[filesystem.UUID] || len(filesystem.Mounts) == 0 ||
				filesystem.TotalBytes == nil || filesystem.AvailableBytes == nil || *filesystem.TotalBytes <= 0 ||
				*filesystem.AvailableBytes < 0 || *filesystem.AvailableBytes > *filesystem.TotalBytes {
				continue
			}
			seen[filesystem.UUID] = true
			free := float64(*filesystem.AvailableBytes) / float64(*filesystem.TotalBytes)
			input := NotificationInput{Category: "storage", Severity: "warning", Title: "Storage nearly full",
				Description: "A mounted filesystem has 10% or less available space.", Resource: filesystem.UUID, Route: "Storage"}
			if free <= 0.03 {
				input.Severity, input.Description = "critical", "A mounted filesystem has 3% or less available space."
			}
			if err := o.threshold(ctx, "capacity:"+filesystem.UUID, free <= 0.10, free >= 0.15, input, now); err != nil {
				return err
			}
		}
	}
	return nil
}

func (o *notificationObserver) services(ctx context.Context, now time.Time) error {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	raw, err := systemctl(ctx, "list-units", "--all", "--type=service", "--output=json")
	if err != nil || len(raw) > 2<<20 {
		return nil
	}
	var units []struct{ Unit, Active string }
	if json.Unmarshal(raw, &units) != nil || len(units) > 5000 {
		return nil
	}
	rows, err := o.store.db.QueryContext(ctx, `SELECT resource FROM notifications WHERE active=1 AND incident_key LIKE 'service:%'`)
	if err != nil {
		return err
	}
	recovering := map[string]bool{}
	for rows.Next() {
		var unit string
		if err := rows.Scan(&unit); err != nil {
			rows.Close()
			return err
		}
		recovering[unit] = true
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, row := range units {
		if !validConcrete(row.Unit) || (row.Active != "failed" && !recovering[row.Unit]) {
			continue
		}
		active := row.Active == "failed"
		if !active && row.Active != "active" {
			continue
		}
		input := NotificationInput{Category: "health", Severity: "warning", Title: "Service failure",
			Description: notificationText(row.Unit, 140) + " entered the failed state.", Resource: row.Unit, Route: "Services"}
		if !active {
			input.Title, input.Severity = "Service recovered", "info"
			input.Description = notificationText(row.Unit, 140) + " is active again."
		}
		if err := o.store.incident(ctx, "service:"+row.Unit, "", input, active, now); err != nil {
			return err
		}
	}
	return nil
}

func (o *notificationObserver) updates(ctx context.Context, now time.Time) error {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	report, err := checkerSnapshot(ctx, checkerSocket, false)
	if err != nil || report.CheckedAt == nil || report.Available == nil ||
		(report.Status != "available" && report.Status != "current") || now.Sub(*report.CheckedAt) > 12*time.Hour {
		return nil
	}
	input := NotificationInput{Category: "system_updates", Severity: "info", Title: "System updates available",
		Description: fmt.Sprintf("%d Arch package updates are available.", *report.Available), Route: "Updates"}
	if *report.Available == 0 {
		input.Title = "System packages are up to date"
		input.Description = "The Arch package check found no pending updates."
	}
	return o.store.incident(ctx, "arch-updates", "", input, *report.Available > 0, now)
}

func (o *notificationObserver) backups(ctx context.Context, now time.Time) error {
	local := readBackupReport(backupReportPath, now)
	var status struct {
		Status, Config string
		Verified       bool `json:"root_config_verified"`
	}
	if json.Unmarshal(local, &status) == nil && status.Verified {
		input := NotificationInput{Category: "backup", Severity: "warning", Title: "System Backup needs attention",
			Description: "The Snapper status collector reported a failure.", Route: "Backup"}
		if status.Status != "failed" {
			input.Severity = "info"
			input.Title = "System Backup monitoring recovered"
			input.Description = "The Snapper status collector is reporting normally."
		}
		if err := o.store.incident(ctx, "root-backup-status", "", input, status.Status == "failed", now); err != nil {
			return err
		}
	}
	var independent struct {
		Jobs []struct {
			ID, Kind string
			History  []struct {
				Status, Action string
				Finished       int64 `json:"finished_at_ms"`
			}
		}
	}
	if json.Unmarshal(rootBackupReport(readBackupReport(independentBackupReportPath, now)), &independent) != nil {
		return nil
	}
	for _, job := range independent.Jobs {
		for _, receipt := range job.History {
			if receipt.Status != "failed" && receipt.Status != "succeeded" {
				continue
			}
			age := now.Sub(time.UnixMilli(receipt.Finished))
			if job.ID == "" || receipt.Finished <= 0 || age < 0 || age > 24*time.Hour {
				continue
			}
			input := NotificationInput{Category: "backup", Severity: "info", Title: "System backup completed",
				Description: "The server recorded a successful backup operation.", Resource: job.ID, Route: "Backup",
				Key: "backup:" + job.ID + ":" + strconv.FormatInt(receipt.Finished, 10)}
			if receipt.Status == "failed" {
				input.Severity, input.Title, input.Description = "warning", "System backup failed", "Review the recorded result in System Backup."
			}
			if err := o.store.AddNotification(ctx, input); err != nil {
				return err
			}
		}
	}
	return nil
}
