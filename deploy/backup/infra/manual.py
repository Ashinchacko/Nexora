"""Authorize registered backup selections and update their existing timers."""

import os
import sys

import policy
from scope import is_root_job


def retention_settings(value):
    keys = {"hourly", "daily", "weekly", "monthly", "yearly"}
    if not isinstance(value, dict) or not value or not set(value) <= keys or any(
        type(count) is not int or not 0 <= count <= 200 for count in value.values()
    ) or not any(value.values()):
        raise ValueError("Choose valid retention counts and keep at least one group of restore points.")
    return value


def units_for(jobs, ids, action):
    if len(ids) != 1 or ids[0] not in jobs or not is_root_job(jobs[ids[0]]):
        raise ValueError("Select one configured system root backup.")
    if action == "verify":
        if jobs[ids[0]]["kind"] != "btrfs":
            raise ValueError("Verification is available for independent system backups.")
        prefix = "nexora-backup-verify@"
    elif action == "run":
        prefix = "nexora-backup-manual@"
    else:
        raise ValueError("Unsupported registered backup operation.")
    return [prefix + name + ".service" for name in ids]


def launch(jobs, ids, action, active):
    units = units_for(jobs, ids, action)
    if any(any(f"nexora-backup-{kind}@{name}.service" in active for kind in ("job", "manual", "verify"))
           for name in ids):
        raise ValueError("One or more selected backup sources already have an active or queued operation.")
    policy.checked_call("/usr/bin/systemctl", "start", "--no-block", *units)
    print(f"Accepted {len(units)} registered backup request(s).", flush=True)


policy_lock = policy.policy_lock


def set_schedule(engine, identifier, calendar, retention=None):
    calendar = policy.calendar_value(calendar) if calendar is not None else None
    with policy_lock(), engine.locked("operation.lock") as idle:
        if not idle:
            raise ValueError("Wait for the active backup before changing its schedule.")
        original = policy.read_policy()
        if original is None:
            raise ValueError("No administrator-approved backup policy is installed.")
        jobs = engine.load_jobs()
        if identifier not in jobs:
            raise ValueError("This backup source cannot be edited here.")
        if retention is not None and jobs[identifier]["kind"] != "snapshot":
            raise ValueError("Only managed local snapshots support retention changes here.")
        old_calendar = jobs[identifier].get("calendar")
        if old_calendar == calendar and retention is None:
            return
        fields = {"calendar": calendar}
        if retention is not None:
            fields["retention"] = retention
        changed = {**original, "jobs": [
            {**job, **fields} if job["id"] == identifier else job for job in original["jobs"]
        ]}
        if old_calendar == calendar:
            engine.atomic(policy.POLICY, changed)
            engine.publish_if_available(engine.jobs_for_running())
            return
        unit = f"nexora-backup-job-{identifier}.timer"
        path = policy.UNITS / unit
        try:
            metadata = policy.protected_file(path)
            if metadata.st_size > 4096:
                raise ValueError("The scheduled backup unit could not be verified.")
            old_unit = path.read_bytes()
        except FileNotFoundError:
            old_unit = None
        if old_unit is not None and (old_calendar is None or old_unit != policy.timer_text(identifier, old_calendar)):
            raise ValueError("The existing timer has local modifications. Its configuration was preserved.")
        enabled = engine.systemd_property(unit, "UnitFileState") == "enabled"
        running = engine.systemd_property(unit, "ActiveState") == "active"
        def replace_unit(content):
            if content is None:
                path.unlink(missing_ok=True)
                return
            # Policy writes use JSON. A unit is literal checked text without user-controlled paths.
            import tempfile
            fd, source = tempfile.mkstemp(prefix=".nexora-timer-", dir=path.parent)
            try:
                with os.fdopen(fd, "wb") as handle:
                    os.fchmod(handle.fileno(), 0o644)
                    handle.write(content)
                    handle.flush()
                    os.fsync(handle.fileno())
                os.replace(source, path)
            finally:
                if os.path.exists(source):
                    os.unlink(source)

        try:
            if old_unit is not None:
                policy.checked_call("/usr/bin/systemctl", "disable", "--now", unit)
            if policy.read_policy() != original:
                raise ValueError("The backup policy changed concurrently. Review it before retrying.")
            engine.atomic(policy.POLICY, changed)
            replace_unit(policy.timer_text(identifier, calendar) if calendar is not None else None)
            policy.checked_call("/usr/bin/systemctl", "daemon-reload")
            if calendar is not None:
                policy.checked_call("/usr/bin/systemctl", "enable", "--now", unit)
        except (OSError, ValueError, policy.PolicyError):
            try:
                if path.exists():
                    policy.checked_call("/usr/bin/systemctl", "disable", "--now", unit)
            except policy.PolicyError:
                pass
            current = policy.read_policy()
            if current == changed:
                engine.atomic(policy.POLICY, original)
            replace_unit(old_unit)
            policy.checked_call("/usr/bin/systemctl", "daemon-reload")
            if enabled:
                policy.checked_call("/usr/bin/systemctl", "enable", unit)
            if running:
                policy.checked_call("/usr/bin/systemctl", "start", unit)
            raise
        try:
            engine.publish(engine.jobs_for_running())
        except (OSError, ValueError):
            print("Schedule saved. The status report will refresh separately.", file=sys.stderr)
