#!/usr/bin/env bash
# The main installer calls this after storage initialization, with its terminal on stdin.
set -euo pipefail
export PATH=/usr/bin LC_ALL=C
umask 077

error() {
    printf 'Independent backup setup: %s\n' "$*" >&2
    return 1
}

confirm() {
    local answer
    printf '%s [y/Skip] ' "$1" >&2
    IFS= read -r answer || return 1
    [[ ${answer,,} == y || ${answer,,} == yes ]]
}

[[ $EUID == 0 && -f /etc/arch-release ]] || error 'Run this stage as root on Arch Linux.'
base=/usr/local/libexec/nexora-backup-infra
policy=/etc/nexora/backup-jobs.json
if [[ $* == --initial && $# == 1 ]]; then
    if [[ -f $policy ]]; then
        /usr/bin/python3 -I -B "$base/policy.py" --initial
        systemctl start --no-block nexora-backup-infra-report.service
    fi
    exit 0
fi
(( $# == 0 )) || error 'Unrecognized argument.'
if [[ ! -e $policy && ! -L $policy ]]; then
    confirm 'Configure independent Nexora backups after storage initialization?' || exit 0
fi

local_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
missing=()
for package in python btrfs-progs snapper restic; do
    if ! pacman -Q "$package" >/dev/null 2>&1; then missing+=("$package"); fi
done
if (( ${#missing[@]} )); then
    printf 'Required Arch packages: %s\n' "${missing[*]}"
    confirm 'Run a full interactive Arch upgrade to install these missing dependencies?' || exit 0
    pacman -Syu --needed "${missing[@]}" || error 'Complete the full system upgrade before retrying.'
fi

for file in engine.py folders.py replication.py local_snapshot.py policy.py; do
    [[ -f $local_dir/$file && ! -L $local_dir/$file ]] || error "Missing backup launcher asset $file."
done
units=(nexora-backup-job@.service nexora-backup-manual@.service nexora-backup-verify@.service
       nexora-backup-infra-report.service nexora-backup-infra-report.timer)
for file in "${units[@]}"; do
    [[ -f $local_dir/$file && ! -L $local_dir/$file ]] || error "Missing backup unit $file."
done

[[ -d /etc/nexora && ! -L /etc/nexora ]] || install -d -o root -g root -m 0755 /etc/nexora
if [[ ! -e /etc/nexora/backup-secrets ]]; then
    install -d -o root -g root -m 0700 /etc/nexora/backup-secrets
fi
install -d -o root -g root -m 0755 "$base"
for file in engine.py folders.py replication.py local_snapshot.py policy.py; do
    install -o root -g root -m 0644 -T -- "$local_dir/$file" "$base/$file"
done
for file in "${units[@]}"; do
    install -o root -g root -m 0644 -T -- "$local_dir/$file" "/etc/systemd/system/$file"
done
systemctl daemon-reload
systemctl enable --now nexora-backup-infra-report.timer
/usr/bin/python3 -I -B "$base/policy.py"
