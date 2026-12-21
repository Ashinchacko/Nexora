"""Classification and incident transitions for Drive Protection.

This module has no I/O. The privileged caller owns evidence collection, locking,
durable commits, and shutdown inhibitor checks.
"""

import hashlib

COUNTDOWN = 120
BOOT_GRACE = 300
MAX_SAMPLE_AGE = 900
DISAPPEARANCE_DELAY = 120
RISK = {"unknown": 0, "healthy": 1, "low": 2, "medium": 3, "high": 4}

COUNTERS = {
    "reallocated": "Reallocated sectors were reported.",
    "pending": "Sectors are waiting to be remapped.",
    "uncorrectable": "The drive reported uncorrectable sectors.",
    "media_errors": "The drive reported media or data integrity errors.",
    "crc": "The drive reported interface errors. Check the connection and cabling.",
    "btrfs_io": "Btrfs reported read, write, or flush errors. Check the drive and its connection.",
    "btrfs_data": "Btrfs reported data integrity errors. Check the drive and filesystem.",
}
MEDIA = {"uncorrectable", "media_errors"}


def initial_state():
    return {"enabled": False, "devices": {}, "incidents": {}}


def _positive(value):
    return type(value) is int and value > 0


def _measure_counters(device, sample, now, at):
    counters = {name: value for name, value in (sample.get("counters") or {}).items()
                if name in COUNTERS and type(value) is int and value >= 0}
    evidence_times = dict.fromkeys(counters, at)
    btrfs = sample.get("btrfs_errors") or {}
    btrfs_at = sample.get("btrfs_sampled_at", at)
    if type(btrfs_at) is not int or not 0 <= now - btrfs_at <= MAX_SAMPLE_AGE:
        btrfs = {}
    for kind, keys in {
        "btrfs_io": ("read_io_errs", "write_io_errs", "flush_io_errs"),
        "btrfs_data": ("corruption_errs", "generation_errs"),
    }.items():
        if any(type(btrfs.get(key)) is int for key in keys):
            counters[kind] = sum(btrfs[key] for key in keys if _positive(btrfs.get(key)))
            evidence_times[kind] = btrfs_at
    conditions = device.setdefault("counters", {})
    signals = {}
    for key, value in counters.items():
        observed_at = evidence_times[key]
        previous = conditions.get(key)
        if previous is None:
            previous = {"value": value, "at": observed_at, "increases": 0}
        elif observed_at > previous["at"]:
            increases = previous["increases"]
            if value > previous["value"]:
                increases = min(increases + 1, 3)
            elif value < previous["value"]:
                increases = 0
            previous = {"value": value, "at": observed_at, "increases": increases}
        conditions[key] = previous
        if previous["value"] > 0:
            if key in MEDIA and previous["increases"] >= 2:
                level = "high"
            elif previous["increases"] >= 2 or key in MEDIA:
                level = "medium"
            else:
                level = "low"
            signals[key] = level, COUNTERS[key]
    return signals, counters.keys()


def _hardware_signals(sample):
    known = set()
    signals = {}
    status = sample.get("status", "").casefold()
    warning = sample.get("nvme_critical")
    nvme = type(warning) is int and 0 <= warning <= 255
    if nvme:
        known.update(("nvme_media", "nvme_warning"))
        if warning & 0x0C:
            signals["nvme_media"] = ("high", "The NVMe controller reports degraded reliability or read-only media.")
        if warning & ~0x0C:
            signals["nvme_warning"] = ("medium", "The NVMe controller reported a device warning.")
    if status in {"healthy", "failing"} and not nvme:
        known.add("smart_failure")
        if status == "failing":
            signals["smart_failure"] = ("high", "The drive reports overall SMART health failure.")
    if type(sample.get("failing_self_test")) is bool:
        known.add("self_test")
        if sample["failing_self_test"]:
            signals["self_test"] = ("medium", "The drive records a failed self-test.")
    spare, threshold = sample.get("spare"), sample.get("spare_threshold")
    if type(spare) is int and type(threshold) is int and 0 <= spare <= 100 and 0 < threshold <= 100:
        known.add("spare")
        if spare < threshold:
            signals["spare"] = ("medium", "Available NVMe spare capacity is below the device threshold.")
    wear = sample.get("wear")
    if type(wear) is int and 0 <= wear <= 255:
        known.add("endurance")
        if wear >= 100:
            signals["endurance"] = ("medium", "The drive reports that its rated endurance has been reached.")
    return signals, known


def _set_incident(state, device, condition, risk, detail, now):
    key = hashlib.sha256((device["id"] + ":" + condition).encode()).hexdigest()[:32]
    incidents = state["incidents"]
    entry = incidents.setdefault(key, {
        "id": key, "device_id": device["id"], "condition": condition, "risk": risk,
        "first_seen": now, "acknowledged": False, "shutdown_at": None,
        "shutdown_state": "none", "shutdown_history": [], "revision": 1,
    })
    if RISK[risk] > RISK[entry["risk"]]:
        entry["acknowledged"] = False
        entry["revision"] += 1
    entry.update(drive=device["drive"], storage=device["storage"], risk=risk, detail=detail, active=True)
    return entry


def _clear_pending(incident, status):
    incident.update(shutdown_state=status, shutdown_at=None)
    for key in ("due_uptime", "scheduled_boot"):
        incident.pop(key, None)


def _eligible_evidence(state, incident, now, boot):
    dev = state["devices"].get(incident["device_id"], {})
    return (state["enabled"] and incident["active"] and incident["risk"] == "high"
            and not incident["acknowledged"] and not incident.get("shutdown_history")
            and dev.get("present") and dev.get("evidence_boot") == boot
            and 0 <= now - dev.get("sampled_at", 0) <= MAX_SAMPLE_AGE
            and incident["condition"] in dev.get("confirmed", ()))


def _schedule(state, now, boot, uptime):
    for entry in state["incidents"].values():
        if uptime < BOOT_GRACE or not _eligible_evidence(state, entry, now, boot):
            if entry["shutdown_state"] in {"pending", "deferred"}:
                _clear_pending(entry, "acknowledged" if entry["acknowledged"] else "none")
            continue
        if entry.get("scheduled_boot") != boot or entry["shutdown_state"] not in {"pending", "deferred"}:
            entry.update(shutdown_state="pending", shutdown_at=now + COUNTDOWN,
                         due_uptime=uptime + COUNTDOWN, scheduled_boot=boot)


def _evaluate_drive(state, sample, now, boot):
    identity = sample["identity"]
    device = state["devices"].setdefault(identity, {"id": identity, "counters": {}})
    device.update(name=sample.get("name", ""), drive=sample.get("model") or sample.get("name", "Drive"),
                  storage=sample.get("storage") or [], present=True, missing_since=None,
                  inventory_serial=sample.get("inventory_serial", ""))
    at = sample.get("sampled_at")
    reason = sample.get("reason")
    fresh = type(at) is int and 0 <= now - at <= MAX_SAMPLE_AGE
    device.update(sampled_at=at if type(at) is int else 0, evidence_boot=boot,
                  reason=reason if fresh else "stale", confirmed=[],
                  temperature_celsius=sample.get("temperature_celsius") if fresh else None)
    signals, known = {}, set()
    if fresh and not reason and (sample.get("status") or "").casefold() in {"healthy", "failing", "warning", "unavailable"}:
        signals, known = _hardware_signals(sample)
        counters_sample = sample
    else:
        counters_sample = {**sample, "counters": {}}
    counts, measured = _measure_counters(device, counters_sample, now, at)
    signals.update(counts)
    known.update(measured)
    device["risk"] = max((risk for risk, _ in signals.values()), key=RISK.__getitem__,
                         default="healthy" if fresh and not reason and sample.get("status", "").casefold() == "healthy"
                         else "unknown")
    device["confirmed"] = [name for name, (risk, _) in signals.items() if risk == "high"]
    known.add("missing")
    for entry in state["incidents"].values():
        if entry["device_id"] == identity and entry["condition"] in known and entry["condition"] not in signals:
            entry["active"] = False
    for condition, (risk, detail) in signals.items():
        _set_incident(state, device, condition, risk, detail, now)


def evaluate(state, observations, now, boot, uptime, *, present_names=None):
    measured = set()
    measured_names = set()
    for sample in observations:
        identity = sample.get("identity")
        if not isinstance(identity, str) or not identity or len(identity) > 128:
            continue
        if present_names is not None and sample.get("name") not in present_names:
            continue
        _evaluate_drive(state, sample, now, boot)
        measured.add(identity)
        measured_names.add(sample.get("name"))
    for identity, device in state["devices"].items():
        if identity in measured:
            continue
        device.update(risk="unknown", confirmed=[], temperature_celsius=None, reason="stale")
        if present_names is None:
            continue
        if device["name"] in present_names and device["name"] not in measured_names:
            device.update(present=True, missing_since=None)
            continue
        device["present"] = False
        if device.get("missing_since") is None or device.get("missing_boot") != boot:
            device.update(missing_since=now, missing_boot=boot)
        if uptime >= BOOT_GRACE and now - device["missing_since"] >= DISAPPEARANCE_DELAY:
            device["risk"] = "medium"
            device["reason"] = "missing"
            _set_incident(state, device, "missing", "medium",
                          "The drive is missing. Check its power and connection.", now)
    _schedule(state, now, boot, uptime)


def eligible_shutdown(state, now, boot, uptime):
    if uptime < BOOT_GRACE:
        return None
    due = [entry for entry in state["incidents"].values()
           if entry["shutdown_state"] in {"pending", "deferred"} and entry.get("scheduled_boot") == boot
           and uptime >= entry["due_uptime"] and _eligible_evidence(state, entry, now, boot)]
    return min(due, key=lambda entry: (entry["due_uptime"], entry["id"]), default=None)


def consume_shutdown(state, incident, now):
    """Persist this transition before requesting orderly shutdown."""
    for entry in state["incidents"].values():
        if entry["active"] and entry["risk"] == "high" and not entry["acknowledged"] and not entry["shutdown_history"]:
            status = "dispatching" if entry is incident else "covered"
            entry["shutdown_history"].append({"at": now, "incident": incident["id"], "status": status})
            _clear_pending(entry, status)


def admin_action(state, action, identity, now):
    if action in {"enable", "disable"}:
        if identity is not None:
            raise ValueError("Settings changes do not select an incident.")
        state["enabled"] = action == "enable"
        if not state["enabled"]:
            for entry in state["incidents"].values():
                if entry["shutdown_state"] in {"pending", "deferred"}:
                    _clear_pending(entry, "none")
        return True
    entry = state["incidents"].get(identity)
    if entry is None or action not in {"acknowledge", "restore"}:
        raise ValueError("Unknown Drive Protection incident or action.")
    entry["acknowledged"] = action == "acknowledge"
    entry["acknowledged_at"] = now if entry["acknowledged"] else None
    if not entry["shutdown_history"]:
        _clear_pending(entry, "acknowledged" if entry["acknowledged"] else "none")
    return True
