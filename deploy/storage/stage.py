"""Interactive Btrfs creation. Only install.sh invokes this privileged worker."""
import fcntl
import json
import os
from pathlib import Path
import signal
import stat
import sys
import tempfile
import uuid

if __name__ == "__main__":
    # install.sh starts isolated Python (-I -B), without user site or PYTHONPATH.
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from common import LABEL, TARGET, SUBVOL, StorageError, run
from inventory import discover
from pool import _mounted, create_mount, inspect_existing

PENDING = Path("/var/lib/nexora-storage/pending.json")
WARNING = ("WARNING: The selected drives will be reformatted. Existing files, partitions "
           "and filesystems may become inaccessible or permanently lost. Ensure that you "
           "have a separate backup before proceeding. RAID is not a backup.")


def ask(prompt):
    return input(prompt)


def capacity(size):
    return f"{size / (1 << 30):,.2f} GiB ({size:,} bytes)"


def describe(disk):
    print(f"{disk.path}  {disk.model}  Serial: {disk.serial}  {capacity(disk.size)}")
    print("   Existing:", ", ".join(disk.signatures) or "no detected signatures")
    print("   Mounted:", ", ".join(disk.mounts) or "no")


def estimate(mode, disks):
    sizes = [d.size for d in disks]
    if mode == "raid1":
        return min(sum(sizes) // 2, sum(sizes) - max(sizes))
    # Conservative stripes across equal-size portions of an even set.
    return min(sizes) * (len(sizes) // 2)


def mkfs_args(mode, label):
    if mode not in ("raid0", "raid1", "raid10"):
        raise StorageError("Unsupported Btrfs profile")
    return ["mkfs.btrfs", "-K", "-L", label, "-m", mode, "-d", mode]


def validate_profile(mode, disks):
    # mkfs.btrfs has no dry-run. Exercise the installed allocator on private
    # sparse regular files only, matching member count and individual sizes.
    directory = Path(tempfile.mkdtemp(prefix="nexora-profile-", dir="/run"))
    files = []
    try:
        for i, disk in enumerate(disks):
            path = directory / str(i)
            with path.open("xb") as handle:
                files.append(str(path))
                handle.truncate(disk.size)
        run(*mkfs_args(mode, "Nexora_Probe"), *files)
    finally:
        for path in files:
            os.unlink(path)
        directory.rmdir()


def read_members(paths):
    run("udevadm", "settle", "--timeout=30")
    ids, members = set(), set()
    for path in paths:
        fields = dict(line.split("=", 1) for line in
                      run("blkid", "-p", "-o", "export", "--", path).splitlines() if "=" in line)
        if fields.get("TYPE") != "btrfs" or fields.get("LABEL") != LABEL:
            raise StorageError(f"Unexpected filesystem after creation on {path}")
        ids.add(str(uuid.UUID(fields["UUID"])))
        members.add(str(uuid.UUID(fields["UUID_SUB"])))
    if len(ids) != 1 or len(members) != len(paths):
        raise StorageError("Btrfs member identities do not match the confirmed selection")
    return ids.pop()


def revalidate(disks):
    if inspect_existing():
        raise StorageError("A pool appeared during selection. Start again.")
    current = {d.path: d for d in discover()}
    for d in disks:
        if current.get(d.path) != d or d.reasons or d.mounts:
            raise StorageError(f"{d.path} changed or is protected. Select and confirm again.")


def record_intent(mode, disks):
    directory = PENDING.parent
    directory.mkdir(mode=0o700, exist_ok=True)
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o077:
        raise StorageError(f"Unsafe recovery directory: {directory}")
    with PENDING.open("x") as stream:
        json.dump({"mode": mode, "label": LABEL, "target": TARGET,
                   "devices": [(d.path, d.model, d.serial, d.size) for d in disks]}, stream)
        stream.flush()
        os.fsync(stream.fileno())
    fd = os.open(directory, os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def verify_device(disk):
    _, number, sequence, *_ = disk.identity
    fd = os.open(disk.path, os.O_RDONLY | os.O_EXCL | os.O_NOFOLLOW | os.O_NONBLOCK)
    try:
        node = os.fstat(fd)
        actual = f"{os.major(node.st_rdev)}:{os.minor(node.st_rdev)}"
        if (not stat.S_ISBLK(node.st_mode) or actual != number or
                Path("/sys/dev/block", actual, "diskseq").read_text().strip() != sequence):
            raise StorageError(f"Device replaced: {disk.path}")
    finally:
        os.close(fd)


def format_pool(mode, disks):
    paths = [d.path for d in disks]
    command = mkfs_args(mode, LABEL)
    if any(d.signatures for d in disks):
        command.append("-f")
    record_intent(mode, disks)
    try:
        revalidate(disks)
        # Last checks are independent of the earlier lsblk snapshot. O_EXCL on
        # a block device rejects an active holder. Do not retry a failed mkfs.
        for disk in disks:
            verify_device(disk)
    except BaseException:
        PENDING.unlink()
        raise
    try:
        run(*command, *paths)
        fsid = read_members(paths)
        print(f"Created {LABEL} UUID={fsid}. Verifying mount and persistence.", flush=True)
        create_mount(fsid, mode, paths)
    except BaseException:
        print(f"Storage setup interrupted or incomplete. Preserve the devices. "
              f"Review {PENDING} before manual recovery. Do not repeat formatting.", file=sys.stderr)
        raise
    PENDING.unlink()
    return fsid


def offer_files_access(fsid, username):
    # Keep shared validation usable in the standalone provisioning helper.
    from storage_access import AccessError, account_for, grant_root
    try:
        account = account_for(username)
        answer = ask(f"Grant SSH user {username} (UID {account.pw_uid}) read and write access directly at {TARGET}? [y/N] ")
        if answer.strip().lower() not in ("y", "yes"):
            return
        root = "/" + SUBVOL
        grant_root(TARGET, int(_mounted(TARGET, fsid, root)), account, fsid, root)
        print(f"Verified create, rename, move and delete access at {TARGET} for {username}.")
    except (AccessError, StorageError, OSError, ValueError, KeyError, EOFError) as exc:
        print(f"Optional Files access was not verified: {exc}", file=sys.stderr)


def configure(username=None):
    if inspect_existing():
        if ask("Existing verified pool. Type keep to retain it, or Enter to skip: ").lower() == "keep":
            print("Keeping the verified pool unchanged.")
        else:
            print("Storage skipped. Existing pool unchanged.")
        return
    if os.path.lexists(PENDING):
        raise StorageError(f"Previous storage attempt requires manual review: {PENDING}")
    inventory = discover()
    eligible = []
    print("Physical storage")
    for disk in inventory:
        if disk.reasons or disk.mounts:
            print("Protected · unavailable:", ", ".join(disk.reasons) or "mounted")
        else:
            eligible.append(disk)
            print(f"[{len(eligible)}] Available · not protected")
        describe(disk)
    if len(eligible) < 2:
        print("Fewer than two eligible drives. Skipping storage.")
        return
    print("1   RAID 1 · two copies on different drives (at least two drives)")
    if len(eligible) >= 4:
        print("10  RAID 10 · striping and mirroring (at least four drives)")
    choice = ask("Select a mode, or [s]kip: ").strip().lower()
    if choice in ("", "s", "skip"):
        return
    if choice not in ("1", "10") or (choice == "10" and len(eligible) < 4):
        raise StorageError("Invalid or unavailable RAID profile")
    mode = "raid" + choice
    print("Similarly sized disks are recommended. No drives are preselected.")
    numbers = ask("Enter drive numbers separated by spaces, or Enter to cancel: ").split()
    if not numbers:
        return
    choices = {str(i): d for i, d in enumerate(eligible, 1)}
    if any(n not in choices for n in numbers) or len(numbers) != len(set(numbers)):
        raise StorageError("Choose distinct eligible drive numbers")
    selected = [choices[n] for n in numbers]
    if len(selected) < (4 if mode == "raid10" else 2):
        raise StorageError("Too few selected drives for this profile")
    print(f"\nBtrfs {mode.upper()} · data and metadata · label {LABEL}")
    print(f"Subvolume {SUBVOL} at {TARGET}")
    for disk in selected:
        describe(disk)
    print("Estimated usable before overhead:", capacity(estimate(mode, selected)))
    print(WARNING)
    phrase = "FORMAT " + mode + " " + " ".join(d.path for d in selected)
    if ask(f"Type exactly {phrase} to continue: ") != phrase:
        print("Storage cancelled. No drives changed.")
        return
    validate_profile(mode, selected)
    revalidate(selected)
    fsid = format_pool(mode, selected)
    if username is not None:
        offer_files_access(fsid, username)


def interrupt(signum, _frame):
    raise StorageError(f"Storage setup interrupted by signal {signum}")


def main():
    if len(sys.argv) > 2 or os.geteuid() or not sys.stdin.isatty():
        raise StorageError("Start storage setup from the interactive Nexora installer")
    os.umask(0o077)
    os.environ.clear()
    os.environ.update(PATH="/usr/bin:/usr/sbin", LC_ALL="C")
    for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
        signal.signal(sig, interrupt)
    with open("/run/nexora-storage.lock", "a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        configure(sys.argv[1] if len(sys.argv) == 2 else None)


if __name__ == "__main__":
    try:
        main()
    except (StorageError, OSError, ValueError, KeyError, EOFError) as exc:
        sys.exit(f"Storage setup stopped: {exc}")
