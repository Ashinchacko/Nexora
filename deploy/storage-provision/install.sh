#!/usr/bin/env bash
# Standalone enrollment for an existing Arch Nexora installation.
set -euo pipefail
export PATH=/usr/bin:/usr/sbin LC_ALL=C
umask 077

fail() { printf 'Storage provisioning: %s\n' "$1" >&2; exit 1; }
[[ $EUID == 0 && -t 0 && -f /etc/arch-release && ( $# == 1 || ( $# == 2 && $2 == --wizard ) ) && $1 =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] ||
    fail 'Run this standalone setup with sudo and one local SSH username on Arch Linux.'
account=$1
[[ $account != nexora ]] || fail 'Use the normal SSH account.'
record=$(getent -s files passwd "$account") || fail 'SSH account must exist locally.'
IFS=: read -r user _ uid _ _ _ _ <<< "$record"
[[ $user == "$account" && $uid =~ ^[0-9]+$ && $uid -ge 1000 && $uid -lt 65534 ]] ||
    fail 'Use a regular local SSH account.'
for command in python3 btrfs mkfs.btrfs blkid wipefs findmnt lsblk udevadm runuser mount umount sudo systemctl systemd-run systemd-inhibit flock; do
    command -v "$command" >/dev/null || fail "Install the supported package providing $command before enrollment."
done

root=/usr/local/libexec/nexora-storage-provision
config=/etc/nexora/storage-provision-account
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
for directory in /etc/nexora "$root" "$root/storage"; do
    if [[ -e $directory || -L $directory ]]; then
        [[ -d $directory && ! -L $directory && $(stat -c '%u' "$directory") == 0 ]] ||
            fail "Unsafe directory: $directory"
        (( (8#$(stat -c '%a' "$directory") & 022) == 0 )) || fail "Writable directory: $directory"
    fi
done
if [[ -e $config || -L $config ]]; then
    [[ -f $config && ! -L $config && $(stat -c '%u:%a' "$config") == 0:600 ]] ||
        fail 'Unsafe existing enrollment.'
    [[ $(cat "$config") == "$account" ]] || fail 'A different account is already enrolled.'
fi
if [[ ${2:-} != --wizard ]]; then
    printf 'Enable live storage provisioning for %s. Every operation still requires interactive sudo.\n' "$account"
    printf 'Type ENABLE STORAGE PROVISIONING: '
    IFS= read -r confirmation
    [[ $confirmation == 'ENABLE STORAGE PROVISIONING' ]] || fail 'Enrollment cancelled.'
fi
[[ ! -L /run/nexora-storage.lock ]] || fail 'Unsafe storage admission lock.'
exec 9>>/run/nexora-storage.lock
flock -n 9 || fail 'Storage administration is already in progress.'

getent -s files group nexora-storage-provision >/dev/null || groupadd --system nexora-storage-provision
group=$(getent -s files group nexora-storage-provision)
IFS=: read -r _ _ gid members <<< "$group"
[[ -z $members || $members == "$account" ]] || fail 'Provisioning report group contains another account.'
! getent -s files passwd | awk -F: -v gid="$gid" -v account="$account" '
    $4 == gid && $1 != account { found=1 } END { exit !found }
' || fail "Provisioning report group is another account’s primary group."
install -d -o root -g root -m 0755 /etc/nexora "$root" "$root/storage"
for module in common.py inventory.py stage.py pool.py; do
    install -o root -g root -m 0644 -T "$source_dir/../storage/$module" "$root/storage/$module"
done
for module in engine.py mounting.py maintenance.py decommission.py decommission_inventory.py wiping.py; do
    install -o root -g root -m 0644 -T "$source_dir/$module" "$root/$module"
done
for unit in nexora-storage-provision@.service nexora-storage-provision-report.service nexora-storage-provision-report.timer; do
    install -o root -g root -m 0644 -T "$source_dir/$unit" "/etc/systemd/system/$unit"
done
if [[ ! -f $config ]]; then
    (set -o noclobber; printf '%s\n' "$account" > "$config") || fail 'Account enrollment changed concurrently.'
fi
if ! id -nG "$account" | tr ' ' '\n' | grep -Fxq nexora-storage-provision; then
    gpasswd -a "$account" nexora-storage-provision
fi
systemctl daemon-reload
systemctl enable --now nexora-storage-provision-report.timer
systemctl start --no-block nexora-storage-provision-report.service
printf 'Storage provisioning enabled. Reconnect SSH to pick up the report group.\n'
