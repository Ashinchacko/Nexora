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
repair=false
if [[ $* == --initial && $# == 1 ]]; then
    if [[ -f $policy ]]; then
        /usr/bin/python3 -I -B "$base/policy.py" --initial
        systemctl start --no-block nexora-backup-infra-report.service
    fi
    exit 0
fi
if [[ $* == --repair && $# == 1 ]]; then
    repair=true
    if [[ -e $policy || -L $policy ]]; then
        [[ -f $policy && ! -L $policy ]] || error 'Repair requires a regular backup policy.'
    else
        [[ -f /etc/nexora-apps.json && ! -L /etc/nexora-apps.json && -x /usr/local/bin/nexora-apps ]] ||
            error 'Repair requires registered jobs or an enrolled Discover deployment.'
    fi
    [[ -t 0 && -t 1 ]] || error 'Run independent backup repair from an interactive terminal.'
else
    (( $# == 0 )) || error 'Unrecognized argument.'
fi
if ! $repair && [[ ! -e $policy && ! -L $policy ]]; then
    confirm 'Configure independent Nexora backups after storage initialization?' || exit 0
fi

local_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
missing=()
packages=(python btrfs-progs snapper restic)
if $repair && [[ ! -e $policy ]]; then packages=(python); fi
for package in "${packages[@]}"; do
    if ! pacman -Q "$package" >/dev/null 2>&1; then missing+=("$package"); fi
done
if (( ${#missing[@]} )); then
    printf 'Required Arch packages: %s\n' "${missing[*]}"
    if ! confirm 'Run a full interactive Arch upgrade to install these missing dependencies?'; then
        if $repair; then error 'Repair was cancelled because dependencies are missing.'; fi
        exit 0
    fi
    pacman -Syu --needed "${missing[@]}" || error 'Complete the full system upgrade before retrying.'
fi

modules=(engine.py folders.py replication.py local_snapshot.py policy.py manual.py applications.py)
for file in "${modules[@]}"; do
    [[ -f $local_dir/$file && ! -L $local_dir/$file ]] || error "Missing backup launcher asset $file."
done
units=(nexora-backup-job@.service nexora-backup-manual@.service nexora-backup-verify@.service
       nexora-backup-infra-report.service nexora-backup-infra-report.timer)
for file in "${units[@]}"; do
    [[ -f $local_dir/$file && ! -L $local_dir/$file ]] || error "Missing backup unit $file."
done

for directory in /etc/nexora /etc/systemd/system /usr/local/libexec "$base"; do
    if [[ -e $directory || -L $directory ]]; then
        [[ -d $directory && ! -L $directory && $(stat -c '%u' "$directory") == 0 ]] ||
            error "Unsafe backup installation directory: $directory"
        (( (8#$(stat -c '%a' "$directory") & 022) == 0 )) ||
            error "Writable backup installation directory: $directory"
    fi
done
if $repair && [[ -e /var/lib/nexora-backup-jobs/operation.lock || -L /var/lib/nexora-backup-jobs/operation.lock ]]; then
    lock=/var/lib/nexora-backup-jobs/operation.lock
    [[ -f $lock && ! -L $lock && $(stat -c '%u' "$lock") == 0 ]] ||
        error 'An existing independent backup lock is unsafe.'
    (( (8#$(stat -c '%a' "$lock") & 022) == 0 )) || error 'An existing independent backup lock is writable.'
    exec 9<"$lock"
    flock -n 9 || error 'Wait for the independent backup job to finish and retry.'
fi
[[ -d /etc/nexora ]] || install -d -o root -g root -m 0755 /etc/nexora
if ! $repair && [[ ! -e /etc/nexora/backup-secrets && ! -L /etc/nexora/backup-secrets ]]; then
    install -d -o root -g root -m 0700 /etc/nexora/backup-secrets
fi
install -d -o root -g root -m 0755 "$base"
for file in "${modules[@]}"; do
    install -o root -g root -m 0644 -T -- "$local_dir/$file" "$base/$file"
done
for file in "${units[@]}"; do
    install -o root -g root -m 0644 -T -- "$local_dir/$file" "/etc/systemd/system/$file"
done
systemctl daemon-reload
systemctl enable --now nexora-backup-infra-report.timer
if $repair; then
    if [[ -e $policy ]]; then /usr/bin/python3 -I -B "$base/policy.py" --repair; fi
    systemctl start --no-block nexora-backup-infra-report.service
else
    /usr/bin/python3 -I -B "$base/policy.py"
fi
