"""Conservative, idempotent cleanup for a cancelled fresh application installation."""
import json
import os
from pathlib import Path
import re

from app_common import read_file, require, run
import app_storage as storage

CLEANUP = "nexora-immich-cancel.service"
JOB_ID = re.compile(r"[a-f0-9]{32}")
OPERATION = {"install"}
LIMIT = "The operation can no longer be cancelled safely."


def install_in_progress(job):
    return bool(job and job.get("action") in OPERATION and not job.get("registered")
                and job["config"].get("layout") == 2
                and job["state"] in {"queued", "running", "failed", "cancelling", "cleanup_failed"})


def can_cancel(job):
    return install_in_progress(job) or bool(
        job and job.get("action") in {"start", "restore", "update"}
        and job.get("cancelReturnState") in {"ready", "access_required", "stopped", "deleted"}
        and job["state"] in {"queued", "running", "cancelling", "cleanup_failed"}
    )


def intent(path):
    try:
        record = json.loads(read_file(path))
    except FileNotFoundError:
        return None
    require(type(record) is dict and set(record) == {"jobId"}
            and type(record["jobId"]) is str and JOB_ID.fullmatch(record["jobId"]),
            "The cancellation record could not be verified.")
    return record["jobId"]


def clear(path):
    path.unlink(missing_ok=True)
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def project_path(config, roots):
    root = next((candidate for candidate in roots if candidate["id"] == config["media"]), None)
    require(root is not None, "The selected drive is unavailable. Reconnect it to resume cleanup.")
    base = storage.install_base(Path(root["path"]), root["_mount"])
    require(root.get("_install_base", str(base)) == str(base),
            "The selected application storage location changed.")
    return base / "Applications" / "Immich", root["_mount"]


def remove_project(project, mount, job, podman, module, remember_witness):
    """Use the typed, namespace-aware eraser only for this installation's marker."""
    if not os.path.lexists(project.parent):
        return
    require(job.get("deploymentDirectory", str(project / "config")) == str(project / "config"),
            "The saved Immich storage location changed.")
    claim = {"jobId": job["jobId"], "mount": job["config"]["media"]}
    require(project.parent.resolve(strict=True) == project.parent,
            "The application directory no longer resolves to the verified storage.")
    with storage.directory(project.parent, mount) as parent:
        info = os.fstat(parent)
        require(info.st_uid == os.getuid() and not info.st_mode & 0o022,
                "Applications is not owned by the enrolled account.")
        storage.clear_staged_project(parent, mount, claim)
        if not os.path.lexists(project):
            return
        require(project.resolve(strict=True) == project,
                "The dedicated Immich directory no longer resolves to the verified storage.")
        with storage.directory(project.name, mount, parent=parent) as directory:
            info = os.fstat(directory)
            verified = [info.st_dev, info.st_ino]
            saved = job.get("cancellationStorageWitness")
            require(info.st_uid == os.getuid() and not info.st_mode & 0o077
                    and (saved is None or saved == verified), "The dedicated application folder changed.")
            try:
                marker = json.loads(read_file(Path(f"/proc/self/fd/{directory}/.nexora-installation")))
            except FileNotFoundError:
                # A terminated eraser may have removed the final marker immediately
                # before rmdir. Only an empty, previously checked inode can resume.
                require(saved == verified, "The dedicated installation marker is missing.")
                require(os.path.samestat(info, os.stat(project.name, dir_fd=parent, follow_symlinks=False)),
                        "The original dedicated application folder changed.")
                os.rmdir(project.name, dir_fd=parent)
                return
            require(marker == claim, "The application folder belongs to another installation.")
            remember_witness(verified)
            run(podman, "unshare", "/usr/bin/python3", "-I", "-B", "-c",
                "import runpy,sys; path=sys.argv.pop(1); sys.path.insert(0,path.rsplit('/',1)[0]); "
                "runpy.run_path(path,run_name='__main__')", str(module), str(project),
                str(info.st_dev), str(info.st_ino), claim["jobId"], claim["mount"], timeout=600)
            require(not os.path.lexists(project), "Part of the cancelled installation directory remains.")
