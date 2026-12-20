"""One reviewed rootless Compose project per enrolled Linux account."""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import socket
import stat
import sys
import time
import uuid
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import app_backup
from app_common import Blocked, lock, private_dir, read_file, require, run, save
import app_runtime as runtime
import app_storage as storage
import immich

POLICY = Path("/etc/nexora-apps.json")
CATALOG = Path("/usr/local/lib/nexora/apps/catalog/immich")
DEPLOY_LOCK = Path("/run/nexora-deploy.lock")
ACTIVE = {"queued", "running"}
AVAILABLE = {"ready", "access_required"}
DEFAULTS = dict(media="", database="", backup="", mediaPath="", databasePath="", backupPath="",
                timezone="Etc/UTC", ml=False, port=2283, backupEnabled=True,
                backupFrequency="daily", retention=7, weeklyRetention=4, monthlyRetention=3)
ACCESS_REQUIRED = ("Immich is running locally. Configure a trusted, restricted NetBird HTTPS proxy "
                   "and verify first-run access before opening it.")


def options(payload):
    require(set(payload) <= set(DEFAULTS) and {"media", "database", "timezone", "ml"} <= set(payload),
            "Unknown or missing setup option.")
    config = DEFAULTS | payload
    require(all(type(config[k]) is type(v) for k, v in DEFAULTS.items())
            and config["backupFrequency"] in ("daily", "weekly")
            and 1024 <= config["port"] <= 65535 and 1 <= config["retention"] <= 30
            and 0 <= config["weeklyRetention"] <= 52 and 0 <= config["monthlyRetention"] <= 24,
            "Check the local port and backup settings.")
    require(re.fullmatch(r"[A-Za-z0-9_+/-]{1,96}", config["timezone"]), "Choose an IANA time zone.")
    try:
        ZoneInfo(config["timezone"])
    except (ValueError, ZoneInfoNotFoundError):
        raise Blocked("Choose an IANA time zone available on the server.") from None
    for role in ("media", "database", "backup"):
        if role == "backup" and not config["backupEnabled"]:
            require(not config[role] and not config["backupPath"], "Backup is disabled.")
        else:
            require(re.fullmatch("[a-f0-9]{64}", config[role]), "Choose a verified mount.")
    return config


def maintenance():
    require(not Path("/var/lib/pacman/db.lck").exists(), "A package operation is active.")
    held = Path("/proc/locks").read_text()
    for name in ("nexora-update", "nexora-update-admission", "nexora-storage"):
        try:
            info = Path(f"/run/{name}.lock").lstat()
        except FileNotFoundError:
            continue
        require(info.st_uid == 0 and stat.S_ISREG(info.st_mode), "Review the maintenance coordination locks.")
        for item in re.finditer(r"\b([0-9a-f]+):([0-9a-f]+):(\d+)\b", held):
            require((int(item[1], 16), int(item[2], 16), int(item[3])) !=
                    (os.major(info.st_dev), os.minor(info.st_dev), info.st_ino),
                    "A storage or package operation is active.")


def failure(exc):
    if isinstance(exc, Blocked):
        return str(exc)
    if isinstance(exc, (FileNotFoundError, PermissionError, NotADirectoryError)):
        return "A required path is missing or inaccessible. Check mounts, ownership and permissions."
    return "The operation could not be verified. Review the failed stage on the server."


def default_timezone():
    try:
        return str(Path("/etc/localtime").resolve().relative_to("/usr/share/zoneinfo"))
    except (OSError, ValueError):
        return "Etc/UTC"


def storage_checks(checks, config, roots):
    targets = storage.selected(config, roots)
    for role, (_, root) in targets.items():
        reserve = {"media": 1, "database": 3, "backup": 1}
        needed = sum(reserve[k] for k, (_, r) in targets.items() if r["_uuid"] == root["_uuid"])
        runtime.check(checks, f"{role.capitalize()} space", root["availableBytes"] >= needed * 1024**3,
                      f"Allow at least {needed} GiB free on this filesystem for the selected roles.")
    db = targets["database"][1]
    runtime.check(checks, "Database storage", db["_ssd"], "A local SSD is recommended for PostgreSQL.", False)
    if "backup" in targets:
        dest = targets["backup"][1]
        sources = [targets[k][1] for k in ("media", "database")]
        independent = all(dest["_members"] and source["_members"]
                          and not dest["_members"] & source["_members"] for source in sources)
        runtime.check(checks, "Backup separation", independent,
                      "Separate physical storage verified." if independent else
                      "Backup shares a physical disk or independence is unknown. Use a separate disk.", False)


class Worker:
    def __init__(self, home, policy):
        self.home = home
        self.policy = policy
        self.folder = home / ".local/state/nexora-apps/immich"
        self.project = self.folder / "project"
        private_dir(self.folder)
        self.job_file = self.folder / "job.json"

    def load(self):
        try:
            job = json.loads(read_file(self.job_file))
        except FileNotFoundError:
            return None
        require(re.fullmatch(r"[a-f0-9]{32}", job["jobId"]) and options(job["config"]) == job["config"],
                "Review the saved deployment record.")
        return job

    def record(self, job, state, stage, message):
        now = int(time.time())
        job.update(state=state, stage=stage, message=message, updatedAt=now)
        if state == "queued":
            job["operationStartedAt"] = now
            job.pop("operationFinishedAt", None)
        elif state in AVAILABLE | {"stopped", "failed"}:
            job["operationFinishedAt"] = now
            if state in AVAILABLE:
                job.setdefault("completedAt", now)
        job["logs"] = (job.get("logs", []) + [dict(stage=stage, message=message,
                                                  updatedAt=job["updatedAt"])])[-24:]
        save(self.job_file, job)

    def roots(self):
        return storage.inventory(self.home, self.policy.get("mounts", []))

    def checks(self, config, roots, job=None):
        checks = []
        ml = runtime.hardware(checks)
        if config:
            runtime.check(checks, "Machine learning", not config["ml"] or ml,
                          "Machine learning on AMD64 needs x86-64-v2.")
        try:
            runtime.prerequisites(self.policy["owner"])
            immich.load_catalog(CATALOG)
            maintenance()
            runtime.check(checks, "Rootless Podman Compose", True, "Provider, catalog and login persistence verified.")
            current = runtime.containers(job["jobId"] if job else "")
            if config:
                if not current or immich.CONTAINERS["immich-server"] not in current:
                    with socket.socket() as probe:
                        try:
                            probe.bind(("127.0.0.1", config["port"]))
                        except OSError:
                            raise Blocked("The loopback port is busy or unavailable. Choose another port.") from None
                storage_checks(checks, config, roots)
                graph_root = Path(run(runtime.PODMAN, "info", "--format", "{{.Store.GraphRoot}}"))
                require(graph_root.is_absolute(), "Podman image storage is unavailable.")
                space = os.statvfs(graph_root)
                runtime.check(checks, "Image space", space.f_bavail * space.f_frsize >= 4 * 1024**3,
                              "Allow at least 4 GiB free for Podman images.")
                if not job:
                    with storage.locations(config, roots):
                        require(not os.path.lexists(self.project), "A project exists without a deployment record.")
                runtime.check(checks, "Private access", bool(self.policy.get("url")) and
                              self.policy.get("first_run_restricted") is True,
                              "Opening Immich requires a verified, restricted NetBird HTTPS proxy.", False)
        except (OSError, ValueError, Blocked) as exc:
            runtime.check(checks, "Existing installation" if isinstance(exc, runtime.Unmanaged)
                          else "Host configuration", False, failure(exc))
        return checks, ml

    def response(self, job=None, *, roots=(), checks=(), ml=None, url="", ok=True):
        public = {key: job[key] for key in ("state", "jobId", "stage", "message", "version", "updatedAt",
                                             "startedAt", "completedAt", "operationFinishedAt", "service",
                                             "config", "logs", "backupMessage", "backupAt")
                  if job and key in job}
        mounts = [{k: v for k, v in r.items() if not k.startswith("_")} for r in roots]
        ids = job.get("ids", {}) if job else {}
        return dict(ok=ok, state="idle", message="", version=immich.VERSION, mounts=mounts,
                    containers=[dict(name=name, id=value) for name, value in ids.items()],
                    checks=checks, defaultTimezone=default_timezone(), mlSupported=ml, url=url,
                    manualUpdate=bool(job and job["version"] != immich.VERSION)) | public

    def status(self, job):
        if not job:
            roots = self.roots()
            checks, ml = self.checks(None, roots)
            result = self.response(roots=roots, checks=checks, ml=ml)
            for check in checks:
                if check["name"] == "Existing installation":
                    result.update(state="unmanaged", message=check["message"])
            return result
        url = ""
        if job["state"] in ACTIVE and time.time() - job["updatedAt"] > 15:
            unit = job.get("unit", runtime.INSTALL)
            state = run(*runtime.SYSTEMCTL, "show", "--property=ActiveState", "--value", unit)
            if state in ("failed", "inactive"):
                job = job | dict(state="failed", message="The worker was interrupted. Check the server before retrying.")
        if job["state"] in AVAILABLE | {"stopped"}:
            current = runtime.containers(job["jobId"])
            if current != job.get("ids"):
                job = job | dict(state="failed", message="Recorded container identities changed. Review the stack.")
            elif runtime.stopped(current):
                job = job | dict(state="stopped", message="Immich is stopped. Guarded startup remains enabled.")
            elif not runtime.healthy(job, current):
                job = job | dict(state="failed", message="The recorded Immich stack is unhealthy.")
            else:
                url = runtime.access(self.policy)
                job = job | dict(state="ready" if url else "access_required",
                                 message="Immich is ready." if url else ACCESS_REQUIRED)
        return self.response(job, url=url)

    def request(self, payload):
        require(type(payload) is dict, "Invalid request.")
        action = payload.pop("action", None)
        if action == "status" and not payload:
            return self.status(self.load())
        with lock(self.folder / "admission.lock"):
            job = self.load()
            if action in {"install", "preflight"}:
                require(not job, "An Immich deployment already exists. Refresh its status.")
                config = options(payload)
                roots = self.roots()
                checks, ml = self.checks(config, roots)
                failed = next((c for c in checks if c["required"] and not c["ok"]), None)
                if failed or action == "preflight":
                    result = self.response(roots=roots, checks=checks, ml=ml, ok=not failed)
                    result["message"] = failed["message"] if failed else "Required checks passed."
                    return result
                job = dict(jobId=uuid.uuid4().hex, config=config, version=immich.VERSION, registered=False,
                           owner=self.policy["owner"], application="immich", startedAt=int(time.time()),
                           deploymentDirectory=str(self.project), service=runtime.SERVICE)
            else:
                require(action in {"start", "stop", "restart", "retry"} and job
                        and payload == {"jobId": job["jobId"]}, "Unknown action or deployment.")
                state = self.status(job)["state"]
                if action == "retry":
                    require(state in {"failed", "access_required"}, "This deployment cannot be retried.")
                    if state == "access_required":
                        action = "verify"
                    elif job.get("registered") and job["state"] != "failed":
                        action = "start"
                    else:
                        action = job["action"]
                else:
                    require(job.get("registered") and
                            (state == "stopped" if action == "start" else state in AVAILABLE),
                            "Refresh the running state before changing this installation.")
            job.update(action=action, unit=runtime.INSTALL)
            self.record(job, "queued", "queued", "Waiting for the persistent user worker.")
            try:
                run("/usr/bin/systemd-run", "--user", "--quiet", "--collect",
                    "--unit=" + runtime.INSTALL, "--property=UMask=0077",
                    runtime.ENTRY, "work", job["jobId"])
            except Blocked as exc:
                self.record(job, "failed", "queued", failure(exc))
            return self.response(job)

    def signatures(self):
        return {name: hashlib.sha256(read_file(self.project / name)).hexdigest()
                for name in immich.PROJECT_FILES}

    @contextmanager
    def guarded(self, job, create=False):
        config = job["config"]
        with storage.locations(config, self.roots(), job["jobId"], create=create) as paths:
            inodes = {k: p.lstat().st_ino for k, p in paths.items()}
            if "inodes" in job:
                require(inodes == job["inodes"], "A data directory changed. Review the storage configuration.")
            else:
                require(create, "The original data directory identities are unavailable.")
                job["inodes"] = inodes
                save(self.job_file, job)
            if "files" in job:
                require(self.project.resolve(strict=True) == self.project
                        and (self.project / "cache").resolve(strict=True) == self.project / "cache",
                        "Review the Compose project directory.")
                require(self.signatures() == job["files"], "The reviewed Immich project files changed.")
            yield paths

    def deploy(self, job):
        def stage(key, message):
            self.record(job, "running", key, message)
        config, action = job["config"], job["action"]
        stage("requirements", "Checking the Linux account, hardware and rootless provider.")
        runtime.prerequisites(self.policy["owner"])
        current = runtime.containers(job["jobId"])
        if job.get("registered"):
            require(job["ids"] == current, "Recorded container identities changed. Review the stack.")
        if action == "install" and not job.get("registered"):
            require(job["version"] == immich.VERSION, "Review the changed catalog version before retrying.")
            checks, _ = self.checks(config, self.roots(), job)
            for check in checks:
                if check["required"]:
                    require(check["ok"], check["message"])
            stage("storage", "Verifying the selected mounted filesystems.")
            stage("directories", "Claiming dedicated media, database and backup directories.")
            with self.guarded(job, create="inodes" not in job) as paths:
                private_dir(self.project)
                private_dir(self.project / "cache")
                stage("release", "Checking pinned release files and protected settings.")
                if "files" not in job:
                    immich.prepare_release(CATALOG, self.project, paths["media"], paths["database"],
                                           config["port"], config["ml"], config["timezone"], job["jobId"], progress=stage)
                    job["files"] = self.signatures()
                stage("validate", "Validating the generated project with Podman Compose.")
                runtime.compose(self.project, "config")
                stage("pull", "Pulling the reviewed image digests with Podman Compose.")
                runtime.compose(self.project, "pull")
        stage("storage", "Rechecking mounted storage and the reviewed project.")
        with self.guarded(job):
            require("files" in job and self.project.resolve(strict=True) == self.project,
                    "Missing or unsafe Compose project.")
            require(runtime.containers(job["jobId"]) == current, "Container inventory changed. Refresh the stack.")
            if action in ("stop", "restart"):
                stage("stop", "Stopping the registered Immich project.")
                runtime.compose(self.project, "stop")
                require(runtime.stopped(current), "The stack did not stop completely.")
                if action == "stop":
                    self.record(job, "stopped", "stop", "Immich is stopped. Guarded startup remains enabled.")
                    return
            if action != "verify":
                stage("start", "Starting the reviewed rootless Compose project.")
                runtime.compose(self.project, "up", "-d", "--no-recreate")
            stage("health", "Checking every container, the loopback binding and the Immich ping.")
            job["ids"] = runtime.wait_healthy(job)
            if not job.get("registered"):
                stage("autostart", "Enabling mount-guarded startup in the user manager.")
                runtime.enable(self.home, config)
                job["registered"] = True
            if config["backupEnabled"] and not job.get("backupAt"):
                stage("backup", "Creating the first private PostgreSQL dump.")
                self.backup(job)
            stage("access", "Verifying restricted HTTPS access over NetBird.")
            url = runtime.access(self.policy)
            if action == "install":
                stage("cleanup", "Removing any temporary preparation files for this job.")
                immich.cleanup_preparation(self.project, job["jobId"])
            self.record(job, "ready" if url else "access_required", "ready" if url else "access",
                        "Immich is ready." if url else ACCESS_REQUIRED)

    def backup(self, job):
        require(job.get("registered") and job["config"]["backupEnabled"], "Backup is disabled.")
        with self.guarded(job) as paths:
            current = runtime.containers(job["jobId"])
            require(current == job["ids"] and runtime.healthy(job, current),
                    "Backup requires the verified running database.")
            app_backup.dump(paths["backup"], job, current[immich.CONTAINERS["database"]])
            job.update(backupAt=int(time.time()), backupMessage="PostgreSQL dump completed.")
            save(self.job_file, job)

    def execute(self, args):
        # systemd-run may start us while its SSH parent still holds the admission lock.
        with lock(self.folder / "admission.lock", wait=True):
            job = self.load()
            require(job, "No Immich deployment is registered.")
            if args == ["backup"]:
                try:
                    with lock(DEPLOY_LOCK, system=True):
                        maintenance()
                        self.backup(job)
                except Exception as exc:
                    job["backupMessage"] = failure(exc)
                    save(self.job_file, job)
                    raise
                return
            if args == ["autostart"]:
                require(job.get("registered") and job["state"] not in ACTIVE,
                        "Review the unfinished deployment before automatic startup.")
                job.update(action="autostart", unit=runtime.SERVICE)
            else:
                require(args == ["work", job["jobId"]] and job["state"] == "queued", "Unexpected job.")
            try:
                with lock(DEPLOY_LOCK, system=True):
                    maintenance()
                    self.deploy(job)
            except Exception as exc:
                self.record(job, "failed", job["stage"], failure(exc))
                raise


def enrolled_worker():
    account = pwd.getpwuid(os.getuid())
    policy = json.loads(read_file(POLICY, root=True))
    require(0 < os.getuid() == os.geteuid() and account.pw_name == policy["owner"],
            "Discover requires the enrolled, unprivileged SSH account.")
    home = Path(account.pw_dir)
    runtime_dir = f"/run/user/{os.getuid()}"
    os.environ.clear()
    os.environ.update(PATH="/usr/bin", HOME=str(home), USER=account.pw_name, LOGNAME=account.pw_name,
                      XDG_RUNTIME_DIR=runtime_dir, DBUS_SESSION_BUS_ADDRESS=f"unix:path={runtime_dir}/bus",
                      PODMAN_COMPOSE_PROVIDER="/usr/bin/podman-compose", LANG="C.UTF-8")
    os.umask(0o077)
    os.chdir(home)
    return Worker(home, policy)


def main(args):
    try:
        worker = enrolled_worker()
        if args == ["request"]:
            line = sys.stdin.buffer.readline(8193)
            require(0 < len(line) <= 8192, "Invalid request size.")
            print(json.dumps(worker.request(json.loads(line)), separators=(",", ":")))
        else:
            worker.execute(args)
        return 0
    except Exception as exc:
        if args == ["request"]:
            print(json.dumps(dict(ok=False, state="unknown", message=failure(exc))))
            return 0
        print(failure(exc), file=sys.stderr)
        return 1
