"""One reviewed rootless Compose project per enrolled Linux account."""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import stat
import sys
import time
import uuid
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from app_common import Blocked, lock, private_dir, read_file, require, run, save
import app_runtime as runtime
import app_storage as storage
import app_ports
import immich

POLICY = Path("/etc/nexora-apps.json")
CATALOG = Path("/usr/local/lib/nexora/apps/catalog/immich")
DEPLOY_LOCK = Path("/run/nexora-deploy.lock")
ACTIVE = {"queued", "running"}
AVAILABLE = {"ready", "access_required"}
DEFAULTS = dict(media="", database="", mediaPath="", databasePath="", timezone="Etc/UTC", ml=False, port=2283)
LEGACY_BACKUP_OPTIONS = {"backup", "backupPath", "backupEnabled", "backupFrequency", "retention",
                         "weeklyRetention", "monthlyRetention"}
ACCESS_REQUIRED = ("Immich is running locally. Configure a trusted, restricted NetBird HTTPS proxy "
                   "and verify first-run access before opening it.")


def options(payload):
    require(set(payload) <= set(DEFAULTS) | {"layout"} and {"media", "database", "timezone", "ml"} <= set(payload),
            "Unknown or missing setup option.")
    config = DEFAULTS | payload
    require(all(type(config[k]) is type(v) for k, v in DEFAULTS.items())
            and 1024 <= config["port"] <= 65535, "Check the local port settings.")
    require(re.fullmatch(r"[A-Za-z0-9_+/-]{1,96}", config["timezone"]), "Choose an IANA time zone.")
    try:
        ZoneInfo(config["timezone"])
    except (ValueError, ZoneInfoNotFoundError):
        raise Blocked("Choose an IANA time zone available on the server.") from None
    for role in ("media", "database"):
        require(re.fullmatch("[a-f0-9]{64}", config[role]), "Choose a verified mount.")
    if "layout" in config:
        require(type(config["layout"]) is int and config["layout"] == 2
                and config["media"] == config["database"]
                and not config["mediaPath"] and not config["databasePath"],
                "The installation must use one verified drive.")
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
        reserve = {"media": 1, "database": 3}
        needed = sum(reserve[k] for k, (_, r) in targets.items() if r["_uuid"] == root["_uuid"])
        runtime.check(checks, f"{role.capitalize()} space", root["availableBytes"] >= needed * 1024**3,
                      f"Allow at least {needed} GiB free on this filesystem for the selected roles.")
    db = targets["database"][1]
    runtime.check(checks, "Database storage", db["_ssd"], "A local SSD is recommended for PostgreSQL.", False)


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
        legacy = {key: value for key, value in job["config"].items() if key in LEGACY_BACKUP_OPTIONS}
        current = {key: value for key, value in job["config"].items() if key not in LEGACY_BACKUP_OPTIONS}
        if legacy:
            job["retiredBackup"] = legacy
        require(re.fullmatch(r"[a-f0-9]{32}", job["jobId"]) and options(current) == current,
                "Review the saved deployment record.")
        return job | {"config": current}

    def record(self, job, state, stage, message):
        now = int(time.time())
        job.update(state=state, stage=stage, message=message, updatedAt=now)
        if state == "queued":
            job["operationStartedAt"] = now
            job.pop("operationFinishedAt", None)
        elif state in AVAILABLE | {"stopped", "failed", "deleted"}:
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
                if job and config.get("layout") == 2:
                    app_ports.check(self.home, job["jobId"], config["port"],
                                    own_container=current.get(immich.CONTAINERS["immich-server"], False))
                storage_checks(checks, config, roots)
                graph_root = Path(run(runtime.PODMAN, "info", "--format", "{{.Store.GraphRoot}}"))
                require(graph_root.is_absolute(), "Podman image storage is unavailable.")
                space = os.statvfs(graph_root)
                runtime.check(checks, "Image space", space.f_bavail * space.f_frsize >= 4 * 1024**3,
                              "Allow at least 4 GiB free for Podman images.")
                if not job:
                    with storage.locations(config, roots):
                        require(not os.path.lexists(self.project), "An older Immich project exists without a deployment record.")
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
                                             "logs")
                  if job and key in job}
        mounts = [{k: v for k, v in r.items() if not k.startswith("_")} for r in roots]
        ids = job.get("ids", {}) if job else {}
        if job and "config" in job:
            public["config"] = {key: job["config"][key] for key in ("port", "timezone", "ml") if key in job["config"]}
        if job:
            public["operation"] = "start" if job.get("action") == "autostart" else job.get("action")
            public["canDelete"] = bool(job.get("registered") and job["config"].get("layout") == 2)
            if job.get("startBlocked"):
                public["startBlocked"] = job["startBlocked"]
        return dict(ok=ok, state="idle", message="", version=immich.VERSION, mounts=mounts,
                    containers=[dict(name=name, id=value) for name, value in ids.items()],
                    checks=checks, defaultTimezone=default_timezone(), mlSupported=ml, url=url,
                    catalogVersion=immich.VERSION,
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
        if job["state"] == "deleted":
            if runtime.containers(job["jobId"]):
                job = job | dict(state="failed", message="Immich containers exist after removal. Review the stack.")
            elif not runtime.port_released(job["config"]["port"]):
                job = job | dict(startBlocked="Immich’s assigned web port is in use. Free it before restoring the app.")
        elif job["state"] in AVAILABLE | {"stopped"}:
            current = runtime.containers(job["jobId"])
            if current != job.get("ids"):
                job = job | dict(state="failed", message="Recorded container identities changed. Review the stack.")
            elif runtime.stopped(current):
                job = job | dict(state="stopped", message="Immich is stopped. Guarded startup remains enabled.")
                if not runtime.port_released(job["config"]["port"]):
                    job["startBlocked"] = "Immich’s assigned web port is still in use. Check for another service or wait for shutdown to finish."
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
                require(set(payload) == {"drive"} and isinstance(payload["drive"], str)
                        and re.fullmatch("[a-f0-9]{64}", payload["drive"]), "Select one installation drive.")
                roots = self.roots()
                drive = payload["drive"]
                require(any(root["id"] == drive for root in roots), "The selected drive is no longer available.")
                job_id = uuid.uuid4().hex
                ml_supported = runtime.hardware([])
                port = app_ports.preview(self.home)
                config = options(dict(media=drive, database=drive, timezone=default_timezone(),
                                      ml=bool(ml_supported), port=port, layout=2))
                checks, ml = self.checks(config, roots)
                failed = next((c for c in checks if c["required"] and not c["ok"]), None)
                if failed or action == "preflight":
                    result = self.response(roots=roots, checks=checks, ml=ml, ok=not failed)
                    result["message"] = failed["message"] if failed else "Required checks passed."
                    result["config"] = {key: config[key] for key in ("port", "timezone", "ml")}
                    path = next(root.get("installPath") for root in roots if root["id"] == drive)
                    if path is not None:
                        result["installPath"] = path
                    return result
                config["port"] = app_ports.reserve(self.home, job_id)
                job = dict(jobId=job_id, config=config, version=immich.VERSION, registered=False,
                           owner=self.policy["owner"], application="immich", startedAt=int(time.time()),
                           service=runtime.SERVICE)
            else:
                require(action in {"start", "stop", "restart", "delete", "retry"} and job
                        and payload == {"jobId": job["jobId"]}, "Unknown action or deployment.")
                status = self.status(job)
                state = status["state"]
                if action == "retry":
                    require(state in {"failed", "access_required"}, "This deployment cannot be retried.")
                    if state == "access_required":
                        action = "verify"
                    elif job.get("registered") and job["state"] != "failed":
                        action = "start"
                    else:
                        action = job["action"]
                elif action == "start":
                    require(state == "deleted" or job.get("registered") and state == "stopped",
                            "Wait for Immich to stop before starting it.")
                    require(not status.get("startBlocked"), status.get("startBlocked"))
                elif action == "delete":
                    require(status["canDelete"] and state in AVAILABLE | {"stopped"},
                            "Verify the registered Immich installation before removing it.")
                else:
                    require(job.get("registered") and state in AVAILABLE,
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

    def signatures(self, project):
        return {name: hashlib.sha256(read_file(project / name)).hexdigest()
                for name in immich.PROJECT_FILES}

    @contextmanager
    def guarded(self, job, create=False):
        config = job["config"]
        with storage.locations(config, self.roots(), job["jobId"], create=create) as paths:
            inodes = {k: p.lstat().st_ino for k, p in paths.items()}
            if "inodes" in job:
                require(inodes == {role: value for role, value in job["inodes"].items() if role != "backup"},
                        "A data directory changed. Review the storage configuration.")
            else:
                require(create, "The original data directory identities are unavailable.")
                job["inodes"] = inodes
                save(self.job_file, job)
            project = paths.get("config", self.project)
            if config.get("layout") == 2:
                require(job.get("deploymentDirectory", str(project)) == str(project), "The project path changed.")
                job["deploymentDirectory"] = str(project)
            if "files" in job:
                require(project.resolve(strict=True) == project
                        and (project / "cache").resolve(strict=True) == project / "cache",
                        "Review the Compose project directory.")
                require(self.signatures(project) == job["files"], "The reviewed Immich project files changed.")
            yield paths

    def deploy(self, job):
        def stage(key, message):
            self.record(job, "running", key, message)
        config, action = job["config"], job["action"]
        stage("requirements", "Checking the Linux account, hardware and rootless provider.")
        runtime.prerequisites(self.policy["owner"])
        current = runtime.containers(job["jobId"])
        if action == "delete":
            require(job.get("registered") and config.get("layout") == 2
                    and current.items() <= job["ids"].items(),
                    "The original managed Immich deployment could not be verified for removal.")
        elif job.get("registered"):
            require(job["ids"] == current, "Recorded container identities changed. Review the stack.")
        if action == "install" and not job.get("registered"):
            require(job["version"] == immich.VERSION, "Review the changed catalog version before retrying.")
            checks, _ = self.checks(config, self.roots(), job)
            for check in checks:
                if check["required"]:
                    require(check["ok"], check["message"])
            stage("storage", "Verifying the selected mounted filesystems.")
            stage("directories", "Preparing private Immich directories.")
            with self.guarded(job, create="inodes" not in job) as paths:
                project = paths.get("config", self.project)
                private_dir(project)
                private_dir(project / "cache")
                stage("release", "Downloading verified Immich release files.")
                if "files" not in job:
                    extra = {"model_cache": paths["model_cache"]} if "model_cache" in paths else {}
                    immich.prepare_release(CATALOG, project, paths["media"], paths["database"],
                                           config["port"], config["ml"], config["timezone"], job["jobId"],
                                           progress=stage, **extra)
                    job["files"] = self.signatures(project)
                stage("validate", "Validating the generated project with Podman Compose.")
                runtime.compose(project, "config")
                stage("pull", "Pulling the reviewed image digests with Podman Compose.")
                runtime.compose(project, "pull")
        stage("storage", "Rechecking mounted storage and the reviewed project.")
        with self.guarded(job) as paths:
            project = paths.get("config", self.project)
            require("files" in job and project.resolve(strict=True) == project,
                    "Missing or unsafe Compose project.")
            require(runtime.containers(job["jobId"]) == current, "Container inventory changed. Refresh the stack.")
            if action == "delete":
                if current:
                    stage("stop", "Stopping the registered Immich project.")
                    runtime.compose(project, "stop")
                    runtime.wait_stopped(job["jobId"], current, None)
                stage("delete", "Removing Immich containers and the project network.")
                runtime.disable(self.home)
                runtime.compose(project, "down")
                require(not runtime.containers(job["jobId"]), "Immich containers remain after removal.")
                job.update(registered=False, ids={})
                self.record(job, "deleted", "deleted", "Immich was removed. Saved photos, database and settings were kept.")
                return
            if action in ("stop", "restart"):
                stage("stop", "Stopping the registered Immich project.")
                runtime.compose(project, "stop")
                runtime.wait_stopped(job["jobId"], current, config["port"])
                if action == "stop":
                    self.record(job, "stopped", "stop", "Immich is stopped. Guarded startup remains enabled.")
                    return
            if action != "verify":
                if config.get("layout") == 2:
                    app_ports.check(self.home, job["jobId"], config["port"],
                                    own_container=current.get(immich.CONTAINERS["immich-server"], False))
                stage("start", "Starting the reviewed rootless Compose project.")
                runtime.compose(project, "up", "-d", "--no-recreate")
            stage("health", "Checking every container, the loopback binding and the Immich ping.")
            job["ids"] = runtime.wait_healthy(job)
            if config.get("layout") == 2:
                runtime.verify_binds(config, job["ids"], paths)
            if not job.get("registered"):
                stage("autostart", "Enabling mount-guarded startup in the user manager.")
                runtime.enable(self.home)
                job["registered"] = True
            stage("access", "Verifying restricted HTTPS access over NetBird.")
            url = runtime.access(self.policy)
            if action == "install":
                stage("cleanup", "Removing any temporary preparation files for this job.")
                immich.cleanup_preparation(project, job["jobId"])
            self.record(job, "ready" if url else "access_required", "ready" if url else "access",
                        "Immich is ready." if url else ACCESS_REQUIRED)

    def execute(self, args):
        # systemd-run may start us while its SSH parent still holds the admission lock.
        with lock(self.folder / "admission.lock", wait=True):
            job = self.load()
            require(job, "No Immich deployment is registered.")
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
