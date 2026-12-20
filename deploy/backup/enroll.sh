#!/usr/bin/env bash
set -euo pipefail
export PATH=/usr/bin

fail() { printf 'System Backup: %s\n' "$*" >&2; exit 1; }
confirm() {
    local answer
    printf '%s [y/N] ' "$1" >&2
    read -r answer || return 1
    [[ ${answer,,} == y || ${answer,,} == yes ]]
}

[[ $EUID == 0 && $# == 1 && $1 =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || fail 'Specify one local Linux account as root.'
if [[ $(findmnt --noheadings --output FSTYPE --mountpoint /) != btrfs && ! -f /etc/nexora/backup-jobs.json ]]; then
    exit 0
fi
account=$1
record=$(getent -s files passwd "$account") || fail 'The SSH account must be local.'
IFS=: read -r name _ uid _ _ home _ <<< "$record"
[[ $name == "$account" && $uid =~ ^[0-9]+$ && $uid -ge 1000 &&
    $uid -ne 65534 && $name != nexora && -d $home ]] || fail 'Choose a normal local SSH account.'
if ! confirm "Enable interactive System Backup operations for $account and keep its user manager active after logout?"; then
    exit 0
fi

source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
missing=()
for package in python tmux sudo; do
    if ! pacman -Q "$package" >/dev/null 2>&1; then missing+=("$package"); fi
done
if (( ${#missing[@]} )); then
    confirm 'Run a full interactive Arch upgrade to install missing System Backup dependencies?' ||
        fail 'Enrollment skipped because dependencies are missing.'
    pacman -Syu --needed "${missing[@]}" || fail 'Complete the full Arch upgrade before installing more packages.'
fi
getent -s files group nexora-backup >/dev/null || groupadd --system nexora-backup
install -d -o root -g root -m 0755 /usr/local/libexec/nexora-backup
install -o root -g root -m 0755 -T "$source_dir/nexora-system-backup" /usr/local/libexec/nexora-system-backup
install -o root -g root -m 0644 -T "$source_dir/nexora-backup-operations.conf" /etc/tmpfiles.d/nexora-backup-operations.conf
install -o root -g root -m 0755 -T "$source_dir/install.sh" /usr/local/libexec/nexora-backup/install.sh
for asset in nexora-backup-status.service nexora-backup-status.timer; do
    install -o root -g root -m 0644 -T "$source_dir/$asset" "/usr/local/libexec/nexora-backup/$asset"
done
install -o root -g root -m 0755 -T "$source_dir/collector.py" /usr/local/libexec/nexora-backup/collector.py
systemd-tmpfiles --create /etc/tmpfiles.d/nexora-backup-operations.conf
if ! id -nG "$account" | tr ' ' '\n' | grep -Fxq nexora-backup; then gpasswd -a "$account" nexora-backup; fi
loginctl enable-linger "$account"
printf '%s\n' 'Manual System Backup is enrolled. Reconnect SSH after the account’s systemd user manager picks up group membership.'
