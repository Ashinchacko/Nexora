"""One reviewed rootless Compose project per enrolled Linux account."""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import signal
import stat
import sys
import tempfile
import time
import uuid
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from app_common import Blocked, CommandFailure, WorkerInterrupted, atomic_write, lock, private_dir, read_file, require, run, save
import app_cancel as cancellation
import app_runtime as runtime
import app_storage as storage
import app_ports
import app_permissions
import app_releases
import immich

POLICY = Path("/etc/nexora-apps.json")
HERE = Path(__file__).resolve().parent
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
        self.cancel_file = self.folder / "cancel.json"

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
        if state == "queued":
            self.begin_operation(job)
            job["unit"] = runtime.SERVICE if job["action"] == "autostart" else runtime.operation_unit(job["operationId"])
            job["operationStartedAt"] = now
            job.pop("operationFinishedAt", None)
        elif state in AVAILABLE | {"stopped", "failed", "deleted", "purged", "cancelled", "cleanup_failed"}:
            job["operationFinishedAt"] = now
            if state in AVAILABLE:
                job.setdefault("completedAt", now)
                if "progress" in job:
                    job["progress"] = {"percent": 100}
        job.update(state=state, stage=stage, message=message, updatedAt=now)
        job["logs"] = (job.get("logs", []) + [dict(stage=stage, message=message,
                                                  updatedAt=job["updatedAt"])])[-24:]
        save(self.job_file, job)

    def begin_operation(self, job):
        previous = job.get("operationId") or (job["jobId"] if job.get("logs") else None)
        if previous and re.fullmatch(r"[a-f0-9]{32}", previous):
            history = self.folder / "operations"
            private_dir(history)
            receipt = {key: job[key] for key in ("state", "stage", "progress", "logs", "diagnostics") if key in job}
            save(history / (previous + ".json"), receipt | {"operationId": previous})
            records = sorted(history.glob("*.json"), key=lambda path: path.stat().st_mtime_ns)
            for old in records[:-24]:
                old.unlink()
        job.update(operationId=uuid.uuid4().hex, logs=[])
        job.pop("progress", None)
        job.pop("diagnostics", None)
        if job["action"] in {"install", "update"}:
            job["progress"] = {"percent": 0}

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
                                             "logs", "operationId", "progress", "diagnostics", "operationCancelled")
                  if job and key in job}
        mounts = [{k: v for k, v in r.items() if not k.startswith("_")} for r in roots]
        ids = job.get("ids", {}) if job else {}
        installed = app_releases.version(job["version"]) if job else None
        if job and "config" in job:
            public["config"] = {key: job["config"][key] for key in ("port", "timezone", "ml") if key in job["config"]}
        if job:
            action = job.get("action")
            public["operation"] = {"autostart": "start", "delete": "remove", "delete-data": "delete"}.get(action, action)
            public["canCancel"] = cancellation.can_cancel(job) and job["state"] != "cancelling"
            public["canDelete"] = bool(job.get("registered") and job["config"].get("layout") == 2)
            public["canPurge"] = bool(job["config"].get("layout") == 2 and
                                      (job.get("registered") or job["state"] == "deleted"))
            if job.get("startBlocked"):
                public["startBlocked"] = job["startBlocked"]
        return dict(ok=ok, state="idle", message="", version=immich.VERSION, mounts=mounts,
                    containers=[dict(name=name, id=value) for name, value in ids.items()],
                    checks=checks, defaultTimezone=default_timezone(), mlSupported=ml, url=url,
                    catalogVersion=immich.VERSION,
                    manualUpdate=installed is not None and installed < app_releases.version(immich.VERSION)) | public

    def status(self, job):
        if not job or job["state"] in {"purged", "cancelled"}:
            roots = self.roots()
            checks, ml = self.checks(None, roots)
            result = self.response(job, roots=roots, checks=checks, ml=ml)
            for check in checks:
                if check["name"] == "Existing installation":
                    result.update(state="unmanaged", message=check["message"])
            return result
        if cancellation.intent(self.cancel_file) == job["jobId"]:
            if job["state"] != "cleanup_failed":
                job = job | dict(state="cancelling", stage="cancel",
                                 message=self.cancellation_message(job))
            return self.response(job)
        url = ""
        if job["state"] in ACTIVE and time.time() - job["updatedAt"] > 15:
            unit = runtime.deployment_unit(job)
            state = run(*runtime.SYSTEMCTL, "show", "--property=ActiveState", "--value", unit)
            if state in ("failed", "inactive"):
                job = job | dict(state="failed", message="The worker was interrupted. Check the server before retrying.")
        if job["state"] == "deleted":
            remaining = runtime.containers(job["jobId"])
            if remaining and not runtime.stopped(remaining):
                job = job | dict(state="failed", message="Running Immich containers were found after removal. Review the stack.")
            elif not runtime.port_released(job["config"]["port"]):
                job = job | dict(startBlocked=app_ports.busy_message(job["config"]["port"]))
        elif job["state"] in AVAILABLE | {"stopped"}:
            current = runtime.containers(job["jobId"])
            if current != job.get("ids"):
                job = job | dict(state="failed", message="Recorded container identities changed. Review the stack.")
            elif runtime.stopped(current):
                job = job | dict(state="stopped", message="Immich is stopped. Guarded startup remains enabled.")
                if not runtime.port_released(job["config"]["port"]):
                    job["startBlocked"] = app_ports.busy_message(job["config"]["port"])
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
        if action == "cancel":
            return self.cancel(payload)
        if action == "status" and not payload:
            return self.status(self.load())
        if action == "release" and set(payload) == {"refresh"} and type(payload["refresh"]) is bool:
            job = self.load()
            if not job or job["state"] in {"deleted", "purged", "cancelled", "cancelling", "cleanup_failed"}:
                return {"ok": True, "state": "not_installed"}
            with lock(self.folder / "release.lock", wait=True):
                release = app_releases.get(self.folder / "release.json", refresh=payload["refresh"])
            return {"ok": True, "installedVersion": job["version"], **app_releases.project_status(job, release)}
        with lock(self.folder / "admission.lock"), lock(self.folder / "cancel.lock", wait=True):
            require(cancellation.intent(self.cancel_file) is None, "Wait for installation cleanup to finish.")
            job = self.load()
            if action in {"install", "preflight"}:
                require(not job or job["state"] in {"purged", "cancelled"}, "An Immich deployment already exists. Refresh its status.")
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
                           service=runtime.SERVICE, storagePreparationStarted=False)
            elif action == "delete-data":
                require(job and payload == {"jobId": job["jobId"], "confirmation": "DELETE IMMICH"}
                        and job["config"].get("layout") == 2 and not job.get("upgradeUnconfirmed"),
                        "Type DELETE IMMICH to confirm permanent deletion of this dedicated installation.")
                require(self.status(job)["state"] in AVAILABLE | {"stopped", "deleted"},
                        "Verify the Immich installation before permanently deleting its data.")
            elif action == "update":
                require(job and job["state"] not in ACTIVE and not job.get("upgradeUnconfirmed")
                        and set(payload) == {"jobId", "version", "reviewed"}
                        and payload["jobId"] == job["jobId"] and payload["reviewed"] is True,
                        "Review the release notes and confirm that your Immich data is backed up.")
                require(self.status(job)["state"] in AVAILABLE, "Start Immich and verify its health before updating.")
                with lock(self.folder / "release.lock", wait=True):
                    release = app_releases.get(self.folder / "release.json")
                report = app_releases.project_status(job, release)
                require(report["state"] == "available" and report["version"] == payload["version"],
                        report.get("message", "Refresh the app release before updating."))
                job["updateVersion"] = payload["version"]
            else:
                require(action in {"start", "stop", "restart", "delete", "retry"} and job
                        and payload == {"jobId": job["jobId"]}, "Unknown action or deployment.")
                status = self.status(job)
                state = status["state"]
                if action == "retry":
                    require(not job.get("upgradeUnconfirmed"), "An earlier upgrade may have changed the database. Review the retained backup and activity before continuing.")
                    require(job.get("action") != "delete-data", "Permanent deletion did not complete. Review the dedicated directory and activity before attempting recovery.")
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
                    if state == "deleted":
                        action = "restore"
                elif action == "delete":
                    require(status["canDelete"] and state in AVAILABLE | {"stopped"},
                            "Verify the registered Immich installation before removing it.")
                else:
                    require(job.get("registered") and state in AVAILABLE,
                            "Refresh the running state before changing this installation.")
            job.pop("cancelReturnState", None)
            job.pop("operationCancelled", None)
            if action in {"start", "restore", "update"} and job["state"] in AVAILABLE | {"stopped", "deleted"}:
                job["cancelReturnState"] = job["state"]
            job["action"] = action
            self.record(job, "queued", "queued", "Waiting for the persistent user worker.")
            try:
                # Podman's detached rootless port helper can remain in this
                # cgroup after a successful install. A unique unit avoids
                # reusing a name that remains loaded while those helpers live.
                run("/usr/bin/systemd-run", "--user", "--quiet", "--collect",
                    "--unit=" + job["unit"], "--property=UMask=0077",
                    "--property=KillMode=process", "--property=TimeoutStopSec=15s",
                    runtime.ENTRY, *runtime.work_arguments(job))
            except Blocked as exc:
                if isinstance(exc, CommandFailure):
                    job["diagnostics"] = [exc.diagnostic]
                self.record(job, "failed", "queued", failure(exc))
            return self.response(job)

    def cancel(self, payload):
        with lock(self.folder / "cancel.lock", wait=True):
            job = self.load()
            expected = {"jobId": job["jobId"]} if job else {}
            if job and "operationId" in payload and job.get("operationId"):
                expected["operationId"] = job["operationId"]
            require(job and payload == expected, "The requested installation could not be verified.")
            if job["state"] == "cancelled":
                return self.status(job)
            require(cancellation.can_cancel(job), cancellation.LIMIT)
            pending = cancellation.intent(self.cancel_file)
            require(pending is None or pending == job["jobId"], "An earlier cleanup must finish first.")
            if pending is None:
                save(self.cancel_file, {"jobId": job["jobId"]})
        try:
            run("/usr/bin/systemd-run", "--user", "--quiet", "--collect", "--no-block",
                "--unit=" + cancellation.CLEANUP, "--property=UMask=0077",
                "--property=RuntimeMaxSec=20min", runtime.ENTRY, "resume-cleanup")
        except Blocked:
            # Recovery timer reopens the durable intent even if SSH or the
            # transient unit submission disappeared before acknowledgement.
            pass
        return self.response(job | dict(state="cancelling", stage="cancel", message=self.cancellation_message(job)))

    def cancellation_message(self, job):
        if cancellation.install_in_progress(job):
            return "Cancelling installation and removing its dedicated resources."
        return "Stopping this operation and keeping existing application data."

    def resume_cleanup(self):
        with lock(self.folder / "cleanup.lock", wait=True):
            pending = cancellation.intent(self.cancel_file)
            if pending is None:
                return
            job = self.load()
            require(job and pending == job["jobId"], "The cleanup no longer matches the saved installation.")
            if job["state"] == "cancelled" or job.get("operationCancelled"):
                cancellation.clear(self.cancel_file)
                return
            require(cancellation.can_cancel(job), cancellation.LIMIT)
            try:
                runtime.stop_install_worker(job)
                with lock(self.folder / "admission.lock", wait=True), lock(DEPLOY_LOCK, system=True):
                    job = self.load()
                    require(job and job["jobId"] == pending and cancellation.can_cancel(job),
                            "The installation changed before cancellation.")
                    if not cancellation.install_in_progress(job):
                        previous = job.pop("cancelReturnState")
                        job.pop("progress", None)
                        job["operationCancelled"] = True
                        self.record(job, previous, "cancelled", "Operation cancelled before changing the application.")
                        cancellation.clear(self.cancel_file)
                        return
                    self.record(job, "cancelling", "cleanup", "Removing the cancelled installation's resources.")

                    def remember_pod(identifier):
                        job["cancellationPod"] = identifier
                        save(self.job_file, job)

                    runtime.remove_cancelled(pending, job.get("cancellationPod"), remember_pod)
                    runtime.remove_owned_startup(self.home, pending)
                    if job.get("storagePreparationStarted", True):
                        project, mount = cancellation.project_path(job["config"], self.roots())

                        def remember_witness(identity):
                            job["cancellationStorageWitness"] = identity
                            save(self.job_file, job)

                        cancellation.remove_project(project, mount, job, runtime.PODMAN,
                                                    HERE / "app_storage.py", remember_witness)
                    app_ports.release(self.home, pending, job["config"]["port"], strict=True)
                    job.update(ids={}, registered=False)
                    self.record(job, "cancelled", "cancelled", "Installation cancelled. Dedicated files and resources were removed.")
                    cancellation.clear(self.cancel_file)
            except Exception as exc:
                # Keep the intent across transient failures and require
                # successful cleanup before any installation can be admitted.
                job = self.load()
                if job and job["jobId"] == pending and cancellation.can_cancel(job):
                    message = "Cancellation cleanup could not finish. " + failure(exc)
                    self.record(job, "cleanup_failed", "cleanup", message)
                raise

    def begin_application_changes(self, job):
        if "cancelReturnState" not in job:
            return
        with lock(self.folder / "cancel.lock", wait=True):
            require(cancellation.intent(self.cancel_file) is None, "Operation cancellation was requested.")
            job.pop("cancelReturnState")
            save(self.job_file, job)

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
        def stage(key, message, percent=None):
            require(cancellation.intent(self.cancel_file) is None, "Installation cancellation was requested.")
            if percent is not None and action in {"install", "update"}:
                previous = job.get("progress", {}).get("percent", 0)
                job["progress"] = {"percent": max(previous, percent)}
            self.record(job, "running", key, message)

        def download_progress(downloaded, total):
            job["progress"] = {"percent": 15 + (downloaded * 5 // total),
                               "downloadedBytes": downloaded, "totalBytes": total}
            save(self.job_file, job)

        config, action = job["config"], job["action"]
        stage("requirements", "Checking the Linux account, hardware and rootless provider.")
        runtime.prerequisites(self.policy["owner"])
        current = runtime.containers(job["jobId"])
        if action in {"delete", "delete-data"}:
            require(action != "delete-data" or config.get("layout") == 2,
                    "Permanent deletion requires the dedicated one-drive application layout.")
            require(job.get("registered") and config.get("layout") == 2
                    and current.items() <= job["ids"].items()
                    or action == "delete-data" and not job.get("registered") and not job.get("ids")
                    and (not current or runtime.stopped(current)),
                    "The original managed Immich deployment could not be verified for removal.")
        elif job.get("registered"):
            require(job["ids"] == current, "Recorded container identities changed. Review the stack.")
        if action == "install" and not job.get("registered"):
            require(job["version"] == immich.VERSION, "Review the changed catalog version before retrying.")
            if current and "files" in job and runtime.stopped(current):
                with self.guarded(job):
                    runtime.cleanup_stopped(job["jobId"], current)
            checks, _ = self.checks(config, self.roots(), job)
            for check in checks:
                if check["required"]:
                    require(check["ok"], check["message"])
            stage("storage", "Verifying the selected mounted filesystems.", 5)
            stage("directories", "Preparing private Immich directories.")
            job["storagePreparationStarted"] = True
            save(self.job_file, job)
            with self.guarded(job, create="inodes" not in job) as paths:
                project = paths.get("config", self.project)
                private_dir(project)
                private_dir(project / "cache")
                stage("release", "Downloading verified Immich release files.", 15)
                if "files" not in job:
                    extra = {"model_cache": paths["model_cache"]} if "model_cache" in paths else {}
                    immich.prepare_release(CATALOG, project, paths["media"], paths["database"],
                                           config["port"], config["ml"], config["timezone"], job["jobId"],
                                           progress=stage, download_progress=download_progress, **extra)
                    job["files"] = self.signatures(project)
                stage("validate", "Validating the generated project with Podman Compose.")
                runtime.compose(project, "config")
                services = immich.services(config["ml"])
                for index, service in enumerate(services):
                    stage("pull", f"Downloading image {index + 1} of {len(services)}.",
                          20 + (index * 50 // len(services)))
                    runtime.compose(project, "pull", service)
        stage("storage", "Rechecking mounted storage and the reviewed project.", 70)
        with self.guarded(job) as paths:
            project = paths.get("config", self.project)
            require("files" in job and project.resolve(strict=True) == project,
                    "Missing or unsafe Compose project.")
            require(runtime.containers(job["jobId"]) == current, "Container inventory changed. Refresh the stack.")
            if action == "update":
                self.upgrade(job, paths, current, stage)
                return
            if action in {"delete", "delete-data"}:
                if current:
                    stage("stop", "Stopping the registered Immich project.")
                    runtime.compose(project, "stop")
                    runtime.wait_stopped(job["jobId"], current, None)
                    runtime.cleanup_stopped(job["jobId"], current)
                stage("delete", "Removing Immich containers and the project network.")
                if job.get("registered"):
                    runtime.disable(self.home)
                if job.get("registered") or current:
                    runtime.compose(project, "down")
                require(not runtime.containers(job["jobId"]), "Immich containers remain after removal.")
                job.update(registered=False, ids={})
                if action == "delete-data":
                    runtime.remove_owned_startup(self.home, job["jobId"])
                    base = project.parent
                    info = base.lstat()
                    stage("purge", "Deleting the dedicated Immich database, library and settings.")
                    run(runtime.PODMAN, "unshare", "/usr/bin/python3", "-I", "-B", "-c",
                        "import runpy,sys; path=sys.argv.pop(1); sys.path.insert(0,path.rsplit('/',1)[0]); "
                        "runpy.run_path(path,run_name='__main__')", str(HERE / "app_storage.py"),
                        str(base), str(info.st_dev), str(info.st_ino), job["jobId"], config["media"], timeout=3600)
                    require(not os.path.lexists(base), "Part of the dedicated Immich data could not be removed.")
                    app_ports.release(self.home, job["jobId"], config["port"])
                    for version_tag in job.get("retainedVersions", []):
                        if app_releases.version(version_tag) is not None:
                            for name in ("compose.yaml", "env"):
                                (self.folder / f"before-{version_tag}-{name}").unlink(missing_ok=True)
                    self.record(job, "purged", "deleted", "The dedicated Immich installation and its data were deleted.")
                    return
                self.record(job, "deleted", "deleted", "Immich was removed. Saved photos, database and settings were kept.")
                return
            if action in ("stop", "restart"):
                stage("stop", "Stopping the registered Immich project.")
                runtime.compose(project, "stop")
                runtime.wait_stopped(job["jobId"], current, None if action == "stop" else config["port"])
                if action == "stop":
                    runtime.cleanup_stopped(job["jobId"], current)
                    if config.get("layout") == 2:
                        app_ports.reconcile(self.home, job["jobId"], config["port"])
                    self.record(job, "stopped", "stop", "Immich is stopped. Guarded startup remains enabled.")
                    return
            if action != "verify":
                self.begin_application_changes(job)
                if config.get("layout") == 2:
                    if job.get("registered") or action == "restore":
                        app_ports.reconcile(self.home, job["jobId"], config["port"])
                    if (action != "restart" and current and runtime.stopped(current)
                            and not runtime.port_released(config["port"])):
                        stage("network", "Releasing the old Immich network resources.")
                        runtime.wait_stopped(job["jobId"], current, config["port"])
                    app_ports.check(self.home, job["jobId"], config["port"],
                                    own_container=current.get(immich.CONTAINERS["immich-server"], False))
                stage("configure", "Verifying and repairing per-service storage access.", 70)
                app_permissions.prepare(config, paths, project, installation=job["jobId"])
                stage("start", "Starting the reviewed rootless Compose project.", 80)
                runtime.start_stack(project, job)
            stage("health", "Checking every container, the loopback binding and the Immich ping.", 90)

            def verify_storage(ids):
                if config.get("layout") == 2:
                    runtime.verify_binds(config, ids, paths)

            job["ids"] = runtime.wait_healthy(job, verify_storage)
            verify_storage(job["ids"])
            stage("access", "Verifying restricted HTTPS access over NetBird.", 97)
            url = runtime.access(self.policy)
            if action == "install":
                stage("cleanup", "Removing any temporary preparation files for this job.")
                immich.cleanup_preparation(project, job["jobId"])
            # Commit guarded startup and registration atomically with respect
            # to cancellation admission. A completed app is no longer eligible.
            with lock(self.folder / "cancel.lock", wait=True):
                require(cancellation.intent(self.cancel_file) is None, "Installation cancellation was requested.")
                if not job.get("registered"):
                    stage("autostart", "Enabling mount-guarded startup in the user manager.")
                    runtime.enable(self.home, job["jobId"])
                    job["registered"] = True
                self.record(job, "ready" if url else "access_required", "ready" if url else "access",
                            "Immich is ready." if url else ACCESS_REQUIRED)

    def upgrade(self, job, paths, current, stage):
        require(not job.get("upgradeUnconfirmed") and job["config"].get("layout") == 2
                and job.get("registered") and runtime.healthy(job, current),
                "The recorded Immich stack must be healthy before it can be updated.")
        with lock(self.folder / "release.lock", wait=True):
            release = app_releases.get(self.folder / "release.json")
        report = app_releases.project_status(job, release)
        require(report["state"] == "available" and report["version"] == job["updateVersion"],
                report.get("message", "A different Immich release is now available. Review it before updating."))
        stage("verify_release", "Checking the official release assets and deployment compatibility.", 5)
        app_releases.verify_database(release, current[immich.CONTAINERS["database"]], runtime.PODMAN)
        try:
            candidate = app_releases.prepare(job, release, paths, runtime.PODMAN)
        except (ValueError, KeyError, TypeError):
            raise Blocked("The release configuration changed in a way Nexora cannot apply safely. Review the upstream migration instructions.") from None
        project = paths["config"]
        with tempfile.TemporaryDirectory(prefix="update-probe-", dir=self.folder) as scratch:
            reviewed = Path(scratch)
            atomic_write(reviewed / "compose.yaml", candidate["compose.yaml"].decode("utf-8"))
            images = app_permissions.reviewed_images(reviewed, job["config"]["ml"])
            downloads = list(dict.fromkeys(images.values()))
            for index, image in enumerate(downloads):
                stage("pull", f"Downloading image {index + 1} of {len(downloads)}.", 20 + index * 50 // len(downloads))
                run(runtime.PODMAN, "pull", image, timeout=900)
        self.begin_application_changes(job)
        app_releases.preserve(project, self.folder, job["version"])
        job["retainedVersions"] = sorted(set(job.get("retainedVersions", [])) | {job["version"]})
        job["upgradeUnconfirmed"] = True
        stage("stop", "Stopping the registered Immich project for the update.", 70)
        runtime.compose(project, "stop")
        runtime.wait_stopped(job["jobId"], current, job["config"]["port"])
        runtime.compose(project, "down")
        require(not runtime.containers(job["jobId"]), "The old Immich containers could not be fully removed.")
        # Persist before replacing files or starting containers that can migrate PostgreSQL.
        stage("configure", "Applying the reviewed release to the complete Immich stack.", 75)
        for name, content in candidate.items():
            atomic_write(project / name, content.decode("utf-8"))
        job["files"] = self.signatures(project)
        save(self.job_file, job)
        runtime.compose(project, "config")
        stage("storage", "Verifying and repairing per-service storage access for the update.")
        app_permissions.prepare(job["config"], paths, project, installation=job["jobId"])
        stage("start", "Starting the reviewed updated Immich project.", 80)
        runtime.start_stack(project, job)
        stage("health", "Verifying the updated containers, storage and Immich version.", 90)
        job["ids"] = runtime.wait_healthy(job, lambda ids: runtime.verify_binds(job["config"], ids, paths))
        runtime.verify_binds(job["config"], job["ids"], paths)
        require(runtime.server_version(job["config"]["port"]) == app_releases.version(release["version"]),
                "The running Immich version did not match the reviewed release.")
        job["version"] = release["version"]
        job.pop("upgradeUnconfirmed")
        url = runtime.access(self.policy)
        self.record(job, "ready" if url else "access_required", "ready",
                    "Immich update verified." if url else "Immich updated successfully. " + ACCESS_REQUIRED)

    def repair_ports(self):
        with lock(self.folder / "admission.lock"):
            job = self.load()
            if not job or job["config"].get("layout") != 2 or cancellation.intent(self.cancel_file) is not None:
                return
            if job["state"] in {"purged", "cancelled"}:
                app_ports.release(self.home, job["jobId"], job["config"]["port"])
                return
            if job["state"] in ACTIVE or job.get("upgradeUnconfirmed") or job.get("action") == "delete-data":
                return
            if not (job.get("registered") or job["state"] == "deleted"):
                return
            with lock(DEPLOY_LOCK, system=True), self.guarded(job) as paths:
                current = runtime.containers(job["jobId"])
                require(not job.get("registered") or current == job["ids"],
                        "The installed Immich project changed. Existing resources were preserved.")
                stopped = current and runtime.stopped(current)
                if stopped:
                    runtime.cleanup_stopped(job["jobId"], current)
                app_ports.reconcile(self.home, job["jobId"], job["config"]["port"])
                if current and job.get("registered") and not stopped:
                    web = current.get(immich.CONTAINERS["immich-server"])
                    recovered = False
                    if web and runtime.internal_web_healthy(web) and app_ports.available(job["config"]["port"]):
                        runtime.verify_binds(job["config"], current, paths)
                        if runtime.restore_loopback(job, current):
                            runtime.wait_healthy(job)
                            recovered = True
                    elif (job["state"] == "failed" and job["stage"] == "queued"
                          and runtime.deployment_unit(job) == runtime.INSTALL and runtime.healthy(job, current)):
                        # A verified stack can outlive a failed legacy dispatch.
                        # Archive that receipt without repeating its requested action.
                        runtime.verify_binds(job["config"], current, paths)
                        recovered = True
                    if recovered:
                        url = runtime.access(self.policy)
                        job["action"] = "verify"
                        self.begin_operation(job)
                        self.record(job, "ready" if url else "access_required", "ready",
                                    "Immich is ready." if url else ACCESS_REQUIRED)

    def execute(self, args):
        # systemd-run may start us while its SSH parent still holds the admission lock.
        with lock(self.folder / "admission.lock", wait=True):
            job = self.load()
            require(job, "No Immich deployment is registered.")
            if cancellation.intent(self.cancel_file) == job["jobId"]:
                return
            if args == ["autostart"]:
                require(job.get("registered") and job["state"] not in ACTIVE,
                        "Review the unfinished deployment before automatic startup.")
                require(not job.get("upgradeUnconfirmed"), "An earlier Immich upgrade still needs verification.")
                job["action"] = "autostart"
                self.record(job, "queued", "queued", "Starting the registered app after boot.")
            else:
                require(job["state"] == "queued" and args == runtime.work_arguments(job), "Unexpected job.")
            try:
                with lock(DEPLOY_LOCK, system=True):
                    maintenance()
                    self.deploy(job)
            except Exception as exc:
                if cancellation.intent(self.cancel_file) == job["jobId"]:
                    return
                if isinstance(exc, CommandFailure):
                    job["diagnostics"] = [exc.diagnostic]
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
        def interrupted(_signal, _frame):
            raise WorkerInterrupted()

        if args != ["request"]:
            signal.signal(signal.SIGTERM, interrupted)
        if args == ["request"]:
            line = sys.stdin.buffer.readline(8193)
            require(0 < len(line) <= 8192, "Invalid request size.")
            print(json.dumps(worker.request(json.loads(line)), separators=(",", ":")))
        elif args == ["resume-cleanup"]:
            worker.resume_cleanup()
        elif args == ["repair-ports"]:
            worker.repair_ports()
        else:
            worker.execute(args)
        return 0
    except WorkerInterrupted:
        return 143
    except Exception as exc:
        if args == ["request"]:
            print(json.dumps(dict(ok=False, state="unknown", message=failure(exc))))
            return 0
        print(failure(exc), file=sys.stderr)
        return 1
