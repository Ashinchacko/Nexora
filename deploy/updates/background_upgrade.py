"""Authorize one fixed pacman upgrade and bridge its prompts without a shell."""

import base64
import contextlib
import errno
import grp
import json
import os
from pathlib import Path
import pty
import pwd
import re
import selectors
import signal
import socket
import stat
import subprocess
import tempfile
import time
import uuid


STATE = Path("/var/lib/nexora-update-jobs")
PUBLIC = Path("/var/lib/nexora-update-progress")
ACTIVE = {"starting", "running"}
ID = re.compile(r"[a-f0-9]{32}")
ESCAPES = re.compile(rb"\x1b\[[0-?]*[ -/]*[@-~]")
PROMPT = re.compile(r"(?:\[(?:Y/n|y/N|Y/n/a|y/N/a)\]|\(default=(?:all|\d+)\):?)\s*$", re.I)
YES_NO = re.compile(r"[yYnaNA]?")
SELECTION = re.compile(r"(?:\^?\d{1,4}(?:-\d{1,4})?(?:[ ,]+\^?\d{1,4}(?:-\d{1,4})?)*)?")
ENV = {"PATH": "/usr/bin", "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8", "TERM": "dumb"}


class Rejected(Exception):
    pass


def check(condition, reason):
    if not condition:
        raise Rejected(reason)


def unit(identifier):
    return f"nexora-upgrade@{identifier}.service"


def account(uid, login=None):
    user = pwd.getpwuid(uid)
    group = grp.getgrnam("nexora-update").gr_gid
    check(1000 <= uid < 65534 and (login is None or login == user.pw_name)
          and group in os.getgrouplist(user.pw_name, user.pw_gid), "upgrade_account_not_authorized")
    return user, group


def authorized():
    uid = os.environ.get("SUDO_UID", "")
    name = os.environ.get("SUDO_USER", "")
    check(os.geteuid() == 0 and uid.isdecimal() and name, "upgrade_account_not_authorized")
    return account(int(uid), name)


def trusted_directory(path):
    info = path.lstat()
    check(stat.S_ISDIR(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o027,
          "coordination_unavailable")


def read(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(fd)
        check(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o027
              and info.st_size <= 32_768, "unsafe_job_history")
        raw = stream.read(32_769)
    check(len(raw) <= 32_768, "invalid_job_history")
    return json.loads(raw)


def write(path, data, group=None):
    fd, temporary = tempfile.mkstemp(dir=path.parent, prefix=".upgrade-")
    try:
        with os.fdopen(fd, "w", encoding="utf8") as stream:
            if group is not None:
                os.fchown(stream.fileno(), 0, group)
                os.fchmod(stream.fileno(), 0o640)
            json.dump(data, stream, separators=(",", ":"))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(temporary).unlink(missing_ok=True)


def persist(job, group, *, latest=False):
    write(STATE / f"{job['id']}.json", job)
    public = {key: value for key, value in job.items() if key not in {"uid", "mode"}}
    write(PUBLIC / f"{job['uid']}-{job['id']}.json", public, group)
    if latest:
        write(PUBLIC / f"{job['uid']}-latest.json", {"id": job["id"]}, group)


def reconcile(job, helper):
    if not job or job["state"] not in ACTIVE:
        return job
    error = None
    if job["boot_id"] != helper.BOOT_ID.read_text().strip():
        error = "server_rebooted"
    elif helper.timestamp() - job["started_at_ms"] > 20_000:
        status = helper.command(["/usr/bin/systemctl", "is-active", unit(job["id"])])
        if status.stdout.strip() in {"failed", "inactive", "unknown"}:
            error = "result_not_recorded"
    if error:
        return {**job, "state": "interrupted", "prompt": None, "error": error,
                "completed_at_ms": helper.timestamp()}
    return job


def reply(job=None, error=None, busy=False):
    live = job is not None and job["state"] in ACTIVE
    print(json.dumps({"protocol": 1, "active": job if live else None, "busy": busy or live,
                      "history": [job] if job is not None and not live else [], "error": error},
                     separators=(",", ":")), flush=True)


def lookup(uid, identifier, helper):
    if identifier is None:
        pointer = read(PUBLIC / f"{uid}-latest.json")
        identifier = pointer["id"] if pointer is not None else None
    check(identifier is None or ID.fullmatch(identifier), "invalid_operation")
    return reconcile(read(PUBLIC / f"{uid}-{identifier}.json"), helper) if identifier else None


def submit(identifier, mode, helper):
    user, group = authorized()
    trusted_directory(STATE)
    trusted_directory(PUBLIC)
    check(mode in {"plain", "snapshot"}, "invalid_operation")
    signal.signal(signal.SIGHUP, signal.SIG_IGN)
    known = read(STATE / f"{identifier}.json")
    if known is not None:
        check(known["uid"] == user.pw_uid and known["mode"] == mode, "invalid_operation")
        return lookup(user.pw_uid, identifier, helper)
    with helper.locked(helper.ADMISSION_LOCK) as admitted, helper.locked(helper.JOB_LOCK) as idle:
        check(admitted and idle, "upgrade_busy")
        known = read(STATE / f"{identifier}.json")
        if known is not None:
            check(known["uid"] == user.pw_uid and known["mode"] == mode, "invalid_operation")
            return lookup(user.pw_uid, identifier, helper)
        pointer = read(STATE / "latest.json")
        if pointer is not None:
            previous = reconcile(read(STATE / f"{pointer['id']}.json"), helper)
            check(previous is None or previous["state"] not in ACTIVE, "upgrade_busy")
        helper.check_machine()
        job = {"id": identifier, "uid": user.pw_uid, "user": user.pw_name,
               "server": socket.gethostname(), "session": f"nexora-update-{identifier}", "mode": mode,
               "boot_id": helper.BOOT_ID.read_text().strip(), "started_at_ms": helper.timestamp(),
               "state": "starting", "stage": "preparing", "logs": [], "prompt": None}
        persist(job, group, latest=True)
        write(STATE / "latest.json", {"id": identifier})
        result = helper.command(["/usr/bin/systemctl", "start", "--no-block", unit(identifier)], timeout=15)
        if result.returncode:
            job.update(state="failed", error="upgrade_worker_unavailable", completed_at_ms=helper.timestamp())
            persist(job, group)
        return lookup(user.pw_uid, identifier, helper)


def cleaned(raw):
    return "".join(char for char in ESCAPES.sub(b"", raw).decode("utf8", errors="replace").strip()
                   if char.isprintable())[:240]


def decoded_answer(encoded, prompt):
    check(re.fullmatch(r"[A-Za-z0-9_-]{1,180}", encoded), "invalid_prompt_response")
    value = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)).decode("ascii").strip()
    pattern = YES_NO if prompt.get("kind") == "choice" else SELECTION
    check(len(value) <= 120 and pattern.fullmatch(value), "invalid_prompt_response")
    return value


def respond(identifier, nonce, encoded, helper):
    user, _ = authorized()
    check(ID.fullmatch(nonce), "invalid_prompt_response")
    trusted_directory(STATE)
    job = read(STATE / f"{identifier}.json")
    check(job is not None and job["uid"] == user.pw_uid and job["state"] == "running"
          and (job.get("prompt") or {}).get("id") == nonce, "update_prompt_changed")
    answer = decoded_answer(encoded, job["prompt"])
    path = STATE / f"{identifier}-{nonce}.answer"
    fd = os.open(path, os.O_WRONLY | os.O_EXCL | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as stream:
        stream.write(answer + "\n")
        stream.flush()
        os.fsync(stream.fileno())
    return lookup(user.pw_uid, identifier, helper)


def invoke(args, job, group, helper):
    descriptor, slave = pty.openpty()
    try:
        child = subprocess.Popen(args, stdin=slave, stdout=slave, stderr=slave,
                                 start_new_session=True, env=ENV, close_fds=True)
    finally:
        os.close(slave)
    pending = b""
    last_saved = 0.0
    try:
        with selectors.DefaultSelector() as selector:
            selector.register(descriptor, selectors.EVENT_READ)
            while True:
                if selector.select(.2):
                    try:
                        chunk = os.read(descriptor, 4096)
                    except OSError as exc:
                        if exc.errno != errno.EIO:
                            raise
                        chunk = b""
                    if not chunk:
                        break
                    lines = re.split(rb"[\r\n]+", pending + chunk)
                    pending = lines.pop()[-4096:]
                    for data in lines:
                        line = cleaned(data)
                        if line:
                            job["logs"] = (job["logs"] + [line])[-40:]
                            stage = helper.observed_stage([line])
                            if stage and stage != "awaiting_confirmation":
                                job["stage"] = stage
                tail = cleaned(pending)
                if job["prompt"] is None and PROMPT.search(tail):
                    job["prompt"] = {"id": uuid.uuid4().hex, "text": tail,
                                     "kind": "choice" if tail.endswith("]") else "selection"}
                    job["stage"] = "awaiting_confirmation"
                    persist(job, group)
                if job["prompt"] is not None:
                    path = STATE / f"{job['id']}-{job['prompt']['id']}.answer"
                    if path.is_file():
                        flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
                        with os.fdopen(os.open(path, flags), "rb") as source:
                            response = source.read(122)
                        if response.endswith(b"\n"):
                            path.unlink()
                            os.write(descriptor, response)
                            pending = b""
                            job["prompt"] = None
                            job["stage"] = "preparing"
                            persist(job, group)
                if time.monotonic() - last_saved >= 2:
                    persist(job, group)
                    last_saved = time.monotonic()
        if pending and (tail := cleaned(pending)):
            job["logs"] = (job["logs"] + [tail])[-40:]
        return child.wait()
    finally:
        os.close(descriptor)
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=5)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


def work(identifier, helper):
    check(os.geteuid() == 0, "upgrade_account_not_authorized")
    deadline = time.monotonic() + 20
    while True:
        with helper.locked(helper.JOB_LOCK) as idle:
            if idle:
                return execute(identifier, helper)
        check(time.monotonic() < deadline, "upgrade_busy")
        time.sleep(.15)


def execute(identifier, helper):
    job = read(STATE / f"{identifier}.json")
    check(job is not None and job["state"] == "starting"
          and job["boot_id"] == helper.BOOT_ID.read_text().strip(), "invalid_operation")
    _, group = account(job["uid"], job["user"])
    job["state"] = "running"
    persist(job, group)
    try:
        helper.check_machine()
        modules = Path("/usr/lib/modules") / os.uname().release
        old_kernel = modules.is_dir()
        snapshots = Path("/usr/local/libexec/nexora-system-backup")
        if snapshots.is_file():
            info = snapshots.lstat()
            check(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022,
                  "backup_helper_unavailable")
            mode = "_update-required" if job["mode"] == "snapshot" else "_update-if-configured"
            args = [str(snapshots), mode, identifier]
        else:
            check(job["mode"] == "plain" and not os.path.lexists("/.snapshots"), "backup_helper_unavailable")
            args = ["/usr/bin/pacman", "-Syu"]
        status = invoke(args, job, group, helper)
        job["exit_status"] = status if status >= 0 else 128 - status
        if status == 0 or (args[0] == str(snapshots) and status == 91):
            job["exit_status"] = 0
            job.update(state="succeeded", stage="verifying", reboot_recommended=old_kernel and not modules.is_dir())
            if status == 91:
                job["error"] = "post_snapshot_unverified"
        else:
            error = "pre_snapshot_unverified" if args[0] == str(snapshots) and status == 90 else "upgrade_command_failed"
            job.update(state="interrupted" if status < 0 else "failed", error=error)
    except helper.Blocked as exc:
        job.update(state="failed", error=str(exc))
    except Rejected as exc:
        job.update(state="failed", error=str(exc))
    except (OSError, ValueError):
        job.update(state="failed", error="upgrade_result_unavailable")
    finally:
        job.update(prompt=None, completed_at_ms=helper.timestamp())
        persist(job, group)
    return 0 if job["state"] == "succeeded" else 1


def main(args, helper):
    command, *values = args
    try:
        os.umask(0o077)
        if command == "background-status" and len(values) <= 1:
            user, group = account(os.getuid())
            check(group in os.getgroups() + [os.getgid()], "upgrade_account_not_authorized")
            trusted_directory(PUBLIC)
            identifier = values[0] if values else None
            job = lookup(user.pw_uid, identifier, helper)
            if job is None and identifier:
                with helper.locked(helper.ADMISSION_LOCK) as admitted:
                    check(admitted, "upgrade_busy")
                    job = lookup(user.pw_uid, identifier, helper)
            reply(job, busy=helper.lock_held(helper.JOB_LOCK))
        elif values and ID.fullmatch(values[0]):
            if command == "background-submit" and len(values) == 2:
                reply(submit(*values, helper))
            elif command == "background-respond" and len(values) == 3:
                reply(respond(*values, helper))
            elif command == "background-work" and len(values) == 1:
                return work(values[0], helper)
            else:
                raise Rejected("invalid_operation")
        else:
            raise Rejected("invalid_operation")
        return 0
    except (Rejected, helper.Blocked, OSError, KeyError, ValueError, subprocess.SubprocessError) as exc:
        if command == "background-work":
            return 1
        reply(error=str(exc) if isinstance(exc, (Rejected, helper.Blocked)) else "coordination_unavailable")
        return 0
