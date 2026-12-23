"""Privileged directory creation for an explicitly authorized Discover mount."""
from contextlib import redirect_stdout
import json
import os
from pathlib import Path
import re
import sys

from app_common import Blocked, lock, read_file, require, run
from app_storage import candidate, needs_storage_access
from app_mount_access import AccessError, account_for, grant, mount_identity, valid_volume

POLICY = Path("/etc/nexora-apps.json")


def selected_mount(drive, rows, extras):
    matches = []
    for row in rows:
        target = row.get("target")
        if not valid_volume(target):
            continue
        path = Path(target)
        if target not in extras and not any(valid_volume(str(parent)) for parent in path.parents):
            continue
        try:
            item = candidate(path, row, {})
        except OSError:
            continue
        if item and item["id"] == drive:
            matches.append(item)
    require(len(matches) == 1, "The selected writable storage mount changed. Refresh Discover and try again.")
    return matches[0]


def prepare(drive):
    require(os.geteuid() == 0 and re.fullmatch(r"[a-f0-9]{64}", drive),
            "Administrator authorization and a verified storage selection are required.")
    policy = json.loads(read_file(POLICY, root=True))
    account = account_for(policy["owner"])
    require(os.environ.get("SUDO_USER") == account.pw_name and
            os.environ.get("SUDO_UID") == str(account.pw_uid),
            "Authorize storage preparation as the enrolled rootless Podman account.")
    extras = policy.get("mounts", [])
    require(isinstance(extras, list) and all(isinstance(path, str) for path in extras),
            "The Discover mount policy could not be verified.")
    with lock(Path("/run/nexora-deploy.lock"), system=True):
        rows = json.loads(run("/usr/bin/findmnt", "--json", "--list", "--output",
                              "ID,TARGET,FSTYPE,UUID,FSROOT,OPTIONS,LABEL"))["filesystems"]
        mount = selected_mount(drive, rows, extras)
        require(needs_storage_access(Path(mount["path"]), mount["_mount"]),
                "Private app storage already exists or the selected mount is unsuitable.")
        uuid, _ = mount_identity(mount["path"], mount["_mount"])
        require(uuid == mount["_uuid"], "The chosen filesystem changed. Refresh Discover and try again.")
        grant(mount["path"], mount["_mount"], account, "app-data")


def main(args):
    try:
        require(len(args) == 1, "Select one verified Discover storage location.")
        os.umask(0o077)
        # Keep the SSH helper response a single JSON document.
        with redirect_stdout(sys.stderr):
            prepare(args[0])
        print(json.dumps({"ok": True}))
    except (Blocked, AccessError) as error:
        print(json.dumps({"ok": False, "message": str(error)}))
    except (OSError, ValueError, KeyError, TypeError):
        print(json.dumps({"ok": False, "message": "Could not prepare private app storage. Check the mount and directory access."}))
    return 0
