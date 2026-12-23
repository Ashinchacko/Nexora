#!/usr/bin/env bash
# The installer calls this stage as root and passes its terminal on stdin.
set -euo pipefail

backup_error() {
    printf 'System Backup: %s\n' "$*" >&2
    return 1
}

backup_confirm() {
    local answer
    printf '%s [y/Skip] ' "$1" >&2
    IFS= read -r answer || return 1
    [[ ${answer,,} == y || ${answer,,} == yes ]]
}

backup_root_field() {
    findmnt --noheadings --mountpoint / --output "$1"
}

backup_config_summary() {
    local listing
    listing=$(snapper --csvout --no-headers --separator $'\t' list-configs --columns config,subvolume) || return 1
    python3 -I -B -c '
import csv, re, sys
rows = [row for row in csv.reader(sys.stdin, delimiter="\t", strict=True) if row]
if not all(len(row) == 2 for row in rows):
    sys.exit("Could not parse Snapper configuration inventory.")
roots = [name for name, path in rows if path == "/"]
if len(roots) > 1 or any(not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}", name) for name in roots):
    sys.exit("Ambiguous or unsupported root Snapper configuration.")
print(roots[0] if roots else "-", len(rows))
' <<< "$listing"
}

backup_install_dependencies() {
    local binary package
    local -a missing=()
    while (( $# )); do
        binary=$1 package=$2
        shift 2
        command -v "$binary" >/dev/null || missing+=("$package")
    done
    if (( ${#missing[@]} )); then
        printf 'Required Arch packages: %s\n' "${missing[*]}"
        # Use the installer's package workflow with the current database.
        pacman -S --needed "${missing[@]}" || return 1
        hash -r
    fi
}

backup_schedule_conflict() {
    local file
    local -a paths=(
        /etc/crontab /etc/anacrontab /etc/cron.d/* /etc/cron.hourly/* /etc/cron.daily/*
        /etc/cron.weekly/* /etc/cron.monthly/* /var/spool/cron/root /var/spool/cron/crontabs/root
    )
    for file in "${paths[@]}"; do
        [[ -f $file ]] || continue
        if grep -Eiq '^[[:space:]]*[^#[:space:]].*snapper|^[[:space:]]*snapper' "$file"; then
            return 0
        fi
    done
    return 1
}

backup_existing_layout() {
    local uuid=$1 owner mode
    [[ -d /.snapshots && ! -L /.snapshots ]] || return 1
    read -r owner mode < <(stat -c '%u %a' /.snapshots) || return 1
    [[ $owner == 0 && $mode =~ ^[0-7]{3,4}$ ]] || return 1
    (( (8#$mode & 022) == 0 )) || return 1
    [[ $(findmnt --noheadings --target /.snapshots --output UUID) == "$uuid" ]] || return 1
    btrfs subvolume show /.snapshots >/dev/null
}

backup_new_layout() {
    [[ ! -e /.snapshots && ! -L /.snapshots && ! -e /etc/snapper/configs/root && ! -L /etc/snapper/configs/root ]] &&
        ! findmnt --noheadings --mountpoint /.snapshots >/dev/null &&
        ! findmnt --fstab --noheadings --mountpoint /.snapshots >/dev/null
}

backup_create_initial_restore_point() {
    local uuid=$1 snapshot path
    backup_existing_layout "$uuid" || { backup_error 'New root snapshot layout could not be verified.'; return 1; }
    snapshot=$(snapper -c root create --read-only --print-number \
        --description 'Initial Nexora system restore point' --cleanup-algorithm number --userdata nexora=setup) || return 1
    [[ $snapshot =~ ^[1-9][0-9]{0,9}$ ]] || { backup_error 'Snapper did not return a valid initial restore point.'; return 1; }
    path="/.snapshots/$snapshot/snapshot"
    [[ -d $path && ! -L "/.snapshots/$snapshot" && ! -L $path &&
       $(findmnt --noheadings --target "$path" --output UUID) == "$uuid" &&
       $(btrfs property get -ts "$path" ro) == ro=true ]] ||
        { backup_error 'The initial read-only root restore point could not be verified.'; return 1; }
    printf 'Verified initial root restore point %s.\n' "$snapshot"
}

backup_configure_root() {
    local summary config count uuid=$1
    summary=$(backup_config_summary) || { backup_error 'Could not verify existing Snapper configurations.'; return 1; }
    read -r config count <<< "$summary"
    if [[ $config != - ]]; then
        backup_existing_layout "$uuid" ||
            { backup_error 'Existing root snapshot layout could not be verified. It was left unchanged.'; return 1; }
        printf 'Existing Snapper configuration for /: %s. Retention and timers were preserved.\n' "$config"
        return 0
    fi
    backup_new_layout ||
        { backup_error 'An existing /.snapshots path, mount, or root configuration requires manual review.'; return 1; }

    local timeline=no cleanup=no
    if backup_schedule_conflict; then
        printf '%s\n' 'Snapper cron scheduling detected. New root automation is disabled pending schedule review.'
    elif (( count > 0 )); then
        printf '%s\n' 'Other Snapper configurations exist. Review shared scheduling before enabling root automation.'
    else
        # Check that both native units are loadable before enabling root settings.
        local timer
        for timer in snapper-timeline.timer snapper-cleanup.timer; do
            if [[ $(systemctl show "$timer" --property LoadState --value) != loaded ]]; then
                backup_error "Required timer is unavailable: $timer"
                return 1
            fi
        done
        timeline=yes
        cleanup=yes
    fi
    snapper -c root create-config / || return 1
    local -a retention=(
        "NUMBER_CLEANUP=$cleanup" NUMBER_LIMIT=10 NUMBER_LIMIT_IMPORTANT=5
        "TIMELINE_CREATE=$timeline" "TIMELINE_CLEANUP=$cleanup"
        TIMELINE_LIMIT_HOURLY=10 TIMELINE_LIMIT_DAILY=7 TIMELINE_LIMIT_WEEKLY=4
        TIMELINE_LIMIT_MONTHLY=0 TIMELINE_LIMIT_YEARLY=0
    )
    snapper -c root set-config "${retention[@]}" || return 1
    if [[ $timeline == yes ]]; then
        systemctl enable --now snapper-timeline.timer snapper-cleanup.timer || return 1
    fi
    backup_create_initial_restore_point "$uuid" || return 1
    printf '%s\n' 'Snapper root configuration created. No quotas were enabled.'
}

backup_install_collector() {
    local here=$1
    if ! command -v python3 >/dev/null; then
        printf '%s\n' 'Python is unavailable. The optional detailed snapshot status collector was skipped.' >&2
        return 0
    fi
    [[ -d /usr/local/libexec ]] || install -d -m 0755 /usr/local/libexec || return 1
    install -o root -g root -m 0755 "$here/collector.py" /usr/local/libexec/nexora-backup-collector || return 1
    install -o root -g root -m 0644 "$here/nexora-backup-status.service" "$here/nexora-backup-status.timer" /etc/systemd/system/ || return 1
    systemctl daemon-reload || return 1
    systemctl enable --now nexora-backup-status.timer || return 1
    if ! getent group nexora >/dev/null; then
        printf '%s\n' 'Snapshot status collection will start after the Nexora service account is configured.'
        return 0
    fi
    systemctl start nexora-backup-status.service
}

backup_main() {
    export PATH=/usr/bin LC_ALL=C
    umask 077
    [[ $EUID == 0 && -f /etc/arch-release ]] ||
        { backup_error 'Run this stage as root on Arch Linux.'; return 1; }
    local fs uuid here summary config count
    fs=$(backup_root_field FSTYPE) || { backup_error 'Could not determine the root filesystem.'; return 1; }
    if [[ ${1:-} == --is-configured && $# == 1 ]]; then
        [[ $fs == btrfs ]] || return 1
        uuid=$(backup_root_field UUID) && [[ -n $uuid ]] || return 1
        summary=$(backup_config_summary 2>/dev/null) || return 1
        read -r config count <<< "$summary"
        [[ $config != - ]] && backup_existing_layout "$uuid" >/dev/null 2>&1
        return
    fi
    [[ $# == 0 || ( $# == 1 && ( $1 == --wizard || $1 == --collector-only ) ) ]] ||
        { backup_error 'Unrecognized arguments.'; return 1; }
    here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
    if [[ ${1:-} == --collector-only ]]; then
        backup_install_collector "$here"
    else
        backup_setup "$fs" "$here" "${1:-}"
    fi
}

backup_setup() {
    local fs=$1 here=$2 mode=${3:-} uuid subvolume id options
    printf 'Root filesystem at /: %s\n' "$fs"
    if [[ $fs != btrfs ]]; then
        printf '%s\n' 'System snapshots require a compatible Btrfs root filesystem.'
        backup_install_collector "$here"
        return
    fi
    if [[ $mode != --wizard ]] && ! backup_confirm 'Configure System Backup and create the initial root restore point?'; then
        printf '%s\n' 'System snapshot configuration skipped.'
        backup_install_collector "$here"
        return
    fi
    # Never construct a layout for a top-level, read-only, or unidentified root.
    exec 7>/run/nexora-backup-setup.lock
    flock -n 7 || { backup_error 'Another backup setup is active.'; return 1; }
    uuid=$(backup_root_field UUID) && subvolume=$(backup_root_field FSROOT) && options=$(backup_root_field OPTIONS) &&
        [[ $uuid =~ ^[[:xdigit:]-]{36}$ && $subvolume == /* && $subvolume != / &&
            $subvolume != */.snapshots && $subvolume != */.snapshots/* && ",$options," == *,rw,* ]] ||
        { backup_error 'System snapshots require a compatible Btrfs root filesystem.'; return 1; }
    if ! command -v snapper >/dev/null && ! backup_new_layout; then
        backup_error 'An existing snapshot layout requires review before installing Snapper.'
        return 1
    fi
    backup_install_dependencies snapper snapper btrfs btrfs-progs python3 python || return 1
    id=$(btrfs inspect-internal rootid /) &&
        [[ $id =~ ^[0-9]+$ && $id != 5 ]] ||
        { backup_error 'Could not verify a dedicated root subvolume.'; return 1; }
    printf 'Root subvolume %s (ID %s), Btrfs UUID %s\n' "$subvolume" "$id" "$uuid"
    local configured=0
    backup_configure_root "$uuid" || configured=$?
    backup_install_collector "$here" || return 1
    return "$configured"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    backup_main "$@"
fi
