"""Identity-aware access checks for guarded rootless Compose storage."""
from dataclasses import dataclass
import os
from pathlib import Path
import re
import sys

import yaml

from app_common import Blocked, read_file, require, run
from app_storage import mounted_id
import immich

PODMAN = "/usr/bin/podman"
MODULE = Path(__file__).resolve()
MAPS = 'cat /proc/self/uid_map; printf "\\n"; cat /proc/self/gid_map'
IDENTITY = 'id -u "$@" && id -g "$@"'
WRITE_PROBE = """
set -eu
umask 077
test -d "$1" && test -r "$1" && test -x "$1"
probe=$(mktemp -d "$1/.nexora-access.XXXXXXXX")
cleanup() { rm -f -- "$probe/write"; rmdir -- "$probe"; }
trap cleanup EXIT
printf nexora >"$probe/write"
test "$(cat "$probe/write")" = nexora
if [ "$2" = database ]; then
    case "${PG_MAJOR:-}" in ''|*[!0-9]*) exit 1;; esac
    # The reviewed image recognizes legacy /data/MAJOR and its nested MAJOR.
    # Validate existing cluster traversal and readability without changing it.
    for cluster in "$1/$PG_MAJOR" "$1/$PG_MAJOR/$PG_MAJOR"; do
        if [ -e "$cluster" ] || [ -L "$cluster" ]; then
            test ! -L "$cluster" && test -d "$cluster"
            test -r "$cluster" && test -w "$cluster" && test -x "$cluster"
            if [ -e "$cluster/PG_VERSION" ] || [ -L "$cluster/PG_VERSION" ]; then
                test ! -L "$cluster/PG_VERSION" && test -r "$cluster/PG_VERSION"
            fi
        fi
    done
fi
"""
PYTHON_ENTRY = (
    "import runpy,sys; script=sys.argv.pop(1); "
    "sys.path.insert(0,script.rsplit('/',1)[0]); runpy.run_path(script,run_name='__main__')"
)


@dataclass(frozen=True)
class StorageRole:
    service: str
    path: str
    target: str
    account: str = ""
    bootstrap_secret: bool = False


ROLES = (
    StorageRole("immich-server", "media", "/data", bootstrap_secret=True),
    StorageRole("database", "database", "/var/lib/postgresql/data", "postgres", True),
    StorageRole("immich-machine-learning", "model_cache", "/cache"),
)


def reviewed_images(project, machine_learning):
    try:
        services = yaml.safe_load(read_file(project / "compose.yaml"))["services"]
        require(set(services) == set(immich.services(machine_learning)),
                "The reviewed Compose service set changed. Review the application configuration.")
        images = {}
        for service, specification in services.items():
            repository = immich.IMAGE_TAGS[service].rsplit(":", 1)[0]
            image = specification["image"]
            require(isinstance(image, str) and re.fullmatch(
                re.escape(repository) + r"(?::[A-Za-z0-9_.-]+)?@sha256:[a-f0-9]{64}", image),
                "Storage checks require the reviewed local Immich image digests.")
            require(not any(specification.get(key) for key in (
                "userns_mode", "user", "privileged", "cap_add", "security_opt",
            )), "The reviewed Compose user namespace or privileges changed.")
            images[service] = image
        return images
    except (KeyError, TypeError, AttributeError, yaml.YAMLError):
        raise Blocked("The reviewed Compose project could not be read for permission checks.") from None


def container_probe(podman, image, script, *arguments, user=None, mount=None, installation=None):
    flags = [podman, "run", "--rm", "--pull=never", "--network=none", "--read-only",
             "--image-volume=ignore", "--cap-drop=all", "--security-opt=no-new-privileges",
             "--timeout=15", "--entrypoint=/bin/sh"]
    if installation is not None:
        require(isinstance(installation, str) and re.fullmatch(r"[a-f0-9]{32}", installation),
                "Invalid application installation identity.")
        flags.extend(("--label", f"io.nexora.installation={installation}",
                      "--label", "io.nexora.temporary=storage-check"))
    if user is not None:
        flags.extend(("--user", f"{user[0]}:{user[1]}"))
    if mount is not None:
        source, target, readonly = mount
        # A path is inherited exclusively from the verified storage context.
        require("," not in str(source), "The selected path cannot be passed safely to Podman.")
        flags.extend(("--mount", f"type=bind,source={source},target={target},ro={'true' if readonly else 'false'}"))
    return run(*flags, image, "-c", script, "nexora-storage-check", *arguments, timeout=25)


def read_identity(podman, image, role, expected_map, installation=None):
    result = container_probe(podman, image, IDENTITY + "; printf 'MAP\\n'; " + MAPS,
                             *((role.account,) if role.account else ()), installation=installation)
    values, separator, observed_map = result.partition("MAP\n")
    require(bool(separator) and observed_map.strip() == expected_map.strip(),
            "The container and rootless Podman user mappings differ. Review Podman namespace settings.")
    pieces = values.split()
    require(len(pieces) == 2 and all(re.fullmatch(r"[0-9]{1,10}", value) for value in pieces),
            "The reviewed application image did not report a valid runtime identity.")
    return tuple(map(int, pieces))


def repair_directory(podman, path, uid, gid):
    require(path.resolve(strict=True) == path, "The verified application directory changed.")
    fd = os.open(path, os.O_PATH | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        info = os.fstat(fd)
        require(os.path.samestat(info, path.lstat()), "The verified application directory changed.")
        require(os.fstatvfs(fd).f_flag & os.ST_RDONLY == 0, "The selected storage is read-only.")
        if uid == gid == 0 and (info.st_uid, info.st_gid, info.st_mode & 0o777) == (os.getuid(), os.getgid(), 0o700):
            return
        mount = mounted_id(fd)
        run(podman, "unshare", "/usr/bin/python3", "-I", "-B", "-c", PYTHON_ENTRY, str(MODULE),
            str(path), str(info.st_dev), str(info.st_ino), str(uid), str(gid))
        current = os.open(path, os.O_PATH | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            require(mounted_id(current) == mount and os.path.samestat(info, os.fstat(current)),
                    "The selected application directory changed during repair.")
        finally:
            os.close(current)
    finally:
        os.close(fd)


def repair_in_namespace(path, device, inode, uid, gid):
    """Change only the guarded directory inode, even on interrupted/replaced paths."""
    require(os.getuid() == 0 and str(Path(path).resolve(strict=True)) == path,
            "Unable to verify the directory in the rootless Podman namespace.")
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        info = os.fstat(fd)
        # podman unshare may clone the mount namespace, which assigns new
        # mount IDs. Device/inode still identify the very object opened outside.
        require((info.st_dev, info.st_ino) == (device, inode),
                "The selected application directory changed before repair.")
        if (info.st_mode & 0o7777) != 0o700:
            os.fchmod(fd, 0o700)
        if (info.st_uid, info.st_gid) != (uid, gid):
            os.fchown(fd, uid, gid)
        repaired = os.fstat(fd)
        require((repaired.st_uid, repaired.st_gid, repaired.st_mode & 0o7777) == (uid, gid, 0o700),
                "The application directory ownership could not be verified.")
    finally:
        os.close(fd)


def prepare(config, paths, project, podman=PODMAN, *, installation=None):
    """Repair and prove role access before invoking Compose start."""
    images = reviewed_images(project, config["ml"])
    expected_map = run(podman, "unshare", "/bin/sh", "-c", MAPS)
    require(bool(expected_map), "Could not verify the enrolled account's rootless Podman mappings.")
    for role in ROLES:
        if role.service not in images or role.path not in paths:
            continue
        image, path = images[role.service], paths[role.path]
        identity = read_identity(podman, image, role, expected_map, installation=installation)
        try:
            # Check a healthy populated deployment without modifying ownership.
            # Repair only the root of a guarded role if actual namespace access fails.
            try:
                container_probe(podman, image, WRITE_PROBE, role.target, role.path, user=identity,
                                mount=(path, role.target, False), installation=installation)
            except Blocked:
                repair_directory(podman, path, *identity)
                container_probe(podman, image, WRITE_PROBE, role.target, role.path, user=identity,
                                mount=(path, role.target, False), installation=installation)
            if role.bootstrap_secret:
                container_probe(podman, image, 'test -r "$1"', immich.PASSWORD_MOUNT,
                                mount=(project / ".db-password", immich.PASSWORD_MOUNT, True), installation=installation)
        except (OSError, Blocked):
            label = {"database": "PostgreSQL", "media": "Immich library", "model_cache": "machine learning cache"}[role.path]
            raise Blocked(f"Preparing storage: {label} cannot access its dedicated directory. "
                          "Review the selected mount and the enrolled account's rootless UID/GID mappings.") from None


if __name__ == "__main__":
    repair_in_namespace(sys.argv[1], *(int(value) for value in sys.argv[2:]))
