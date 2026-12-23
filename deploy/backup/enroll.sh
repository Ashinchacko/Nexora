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

repair=false
wizard=false
if [[ ${1:-} == --wizard ]]; then
    wizard=true
    shift
fi
if [[ ${1:-} == --repair ]]; then
    [[ -t 0 && -t 1 && -f /etc/arch-release ]] || fail 'Run Backup repair interactively on Arch Linux.'
    repair=true
    shift
fi
[[ $EUID == 0 && $# == 1 && $1 =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || fail 'Specify one local Linux account as root.'
if ! $wizard && [[ $(findmnt --noheadings --output FSTYPE --mountpoint /) != btrfs ]]; then
    if $repair; then fail 'System Backup repair requires a Btrfs root filesystem.'; fi
    exit 0
fi
account=$1
record=$(getent -s files passwd "$account") || fail 'The SSH account must be local.'
IFS=: read -r name _ uid _ _ home _ <<< "$record"
[[ $name == "$account" && $uid =~ ^[0-9]+$ && $uid -ge 1000 &&
    $uid -ne 65534 && $name != nexora && -d $home ]] || fail 'Choose a normal local SSH account.'
if $wizard; then
    [[ -f /etc/arch-release ]] || fail 'Use the Arch installer.'
elif $repair; then
    confirm "Repair the Nexora Backup tools for $account and keep its user manager active after logout?" ||
        fail 'Repair was cancelled.'
else
    confirm "Enable interactive System Backup operations for $account and keep its user manager active after logout?" || exit 0
fi

source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
missing=()
for package in python tmux sudo; do
    if ! pacman -Q "$package" >/dev/null 2>&1; then missing+=("$package"); fi
done
if (( ${#missing[@]} )); then
    if $wizard; then fail 'Required packages were not installed by the wizard.'; fi
    confirm 'Run a full interactive Arch upgrade to install missing System Backup dependencies?' ||
        fail 'Enrollment skipped because dependencies are missing.'
    pacman -Syu --needed "${missing[@]}" || fail 'Complete the full Arch upgrade before installing more packages.'
fi
for directory in /usr/local/libexec /usr/local/libexec/nexora-backup /etc/tmpfiles.d /run/nexora-backup-ops; do
    if [[ -e $directory || -L $directory ]]; then
        [[ -d $directory && ! -L $directory && $(stat -c '%u' "$directory") == 0 ]] ||
            fail "Unsafe backup installation directory: $directory"
        (( (8#$(stat -c '%a' "$directory") & 022) == 0 )) ||
            fail "Writable backup installation directory: $directory"
    fi
done
if { $repair || $wizard; } && [[ -d /run/nexora-backup-ops ]]; then
    for lock in /run/nexora-backup-ops/admission.lock /run/nexora-backup-ops/operation.lock; do
        if [[ -e $lock || -L $lock ]]; then
            [[ -f $lock && ! -L $lock && $(stat -c '%u' "$lock") == 0 ]] ||
                fail 'An existing backup lock is unsafe.'
            (( (8#$(stat -c '%a' "$lock") & 022) == 0 )) || fail 'An existing backup lock is writable.'
        fi
    done
    # When reinstalling an existing working helper, prevent a queued or active
    # snapshot from picking up a partially upgraded set of assets.
    if [[ -f /run/nexora-backup-ops/admission.lock && -f /run/nexora-backup-ops/operation.lock ]]; then
        exec 7</run/nexora-backup-ops/admission.lock 8</run/nexora-backup-ops/operation.lock
        if ! flock -n 7 || ! flock -n 8; then fail 'Wait for the current backup operation to finish and retry.'; fi
    fi
fi
getent -s files group nexora-backup >/dev/null || groupadd --system nexora-backup
install -d -o root -g root -m 0755 /usr/local/libexec/nexora-backup
install -o root -g root -m 0755 -T "$source_dir/nexora-system-backup" /usr/local/libexec/nexora-system-backup
install -o root -g root -m 0644 -T "$source_dir/background.py" /usr/local/libexec/nexora-backup/background.py
install -o root -g root -m 0644 -T "$source_dir/nexora-backup-background@.service" /etc/systemd/system/nexora-backup-background@.service
install -o root -g root -m 0644 -T "$source_dir/nexora-backup-operations.conf" /etc/tmpfiles.d/nexora-backup-operations.conf
install -o root -g root -m 0755 -T "$source_dir/install.sh" /usr/local/libexec/nexora-backup/install.sh
for asset in nexora-backup-status.service nexora-backup-status.timer; do
    install -o root -g root -m 0644 -T "$source_dir/$asset" "/usr/local/libexec/nexora-backup/$asset"
done
install -o root -g root -m 0755 -T "$source_dir/collector.py" /usr/local/libexec/nexora-backup/collector.py
systemd-tmpfiles --create /etc/tmpfiles.d/nexora-backup-operations.conf
systemctl daemon-reload
if ! id -nG "$account" | tr ' ' '\n' | grep -Fxq nexora-backup; then gpasswd -a "$account" nexora-backup; fi
loginctl enable-linger "$account"
if $repair; then
    systemctl start "user@${uid}.service"
    source "$source_dir/install.sh"
    backup_install_collector "$source_dir"
    if [[ -e /etc/nexora/backup-jobs.json || -L /etc/nexora/backup-jobs.json ]] &&
        confirm 'Also repair independent System Backup and its report timer?'; then
        /usr/bin/bash "$source_dir/infra/install.sh" --repair
    fi
fi
printf '%s\n' "Manual System Backup is enrolled. Reconnect SSH after the account’s systemd user manager picks up group membership."
