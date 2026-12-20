#!/usr/bin/env bash
# Exercise setup decisions with scripted commands and no real package or snapshot operations.
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/../../deploy/backup/install.sh"

audit=$(mktemp)
trap 'rm -f -- "$audit"' EXIT
uuid=01234567-0123-0123-0123-0123456789ab
configs=
layout=new
cron=no
snapper() {
    if [[ $1 == --csvout ]]; then printf '%s' "$configs"; else printf 'snapper %s\n' "$*" >> "$audit"; fi
}
systemctl() {
    if [[ $1 == show ]]; then printf 'loaded\n'; else printf 'systemctl %s\n' "$*" >> "$audit"; fi
}
backup_existing_layout() { [[ $1 == "$uuid" && $layout == existing ]]; }
backup_new_layout() { [[ $layout == new ]]; }
backup_create_initial_restore_point() { [[ $1 == "$uuid" ]] && printf 'initial root restore point\n' >> "$audit"; }
backup_schedule_conflict() { [[ $cron == yes ]]; }
backup_install_collector() { printf 'collector\n' >> "$audit"; }

backup_setup ext4 fixture > /dev/null
[[ $(cat "$audit") == collector ]]
printf 'PASS unsupported root leaves Snapper untouched\n'

: > "$audit"
backup_setup btrfs fixture <<< skip > /dev/null
[[ $(cat "$audit") == collector ]]
printf 'PASS declining automatic snapshots only configures the status collector\n'

: > "$audit"
layout=existing
configs=$'custom\t/\ndata\t/Storage/main\n'
backup_configure_root "$uuid" >/dev/null
[[ ! -s $audit ]]
printf 'PASS existing root configuration preserves settings and shared timers\n'

: > "$audit"
configs=$'a\t/\nb\t/\n'
if backup_configure_root "$uuid" 2>/dev/null; then exit 1; fi
[[ ! -s $audit ]]
printf 'PASS ambiguous root configuration leaves system unchanged\n'

: > "$audit"
configs=
layout=conflict
if backup_configure_root "$uuid" 2>/dev/null; then exit 1; fi
[[ ! -s $audit ]]
printf 'PASS conflicting snapshot path stops setup before mutation\n'

: > "$audit"
layout=new
backup_configure_root "$uuid" > /dev/null
grep -Fxq 'snapper -c root create-config /' "$audit"
grep -Fq 'NUMBER_CLEANUP=yes NUMBER_LIMIT=10 NUMBER_LIMIT_IMPORTANT=5 TIMELINE_CREATE=yes' "$audit"
grep -Fq 'TIMELINE_LIMIT_DAILY=7 TIMELINE_LIMIT_WEEKLY=4 TIMELINE_LIMIT_MONTHLY=0 TIMELINE_LIMIT_YEARLY=0' "$audit"
grep -Fxq 'systemctl enable --now snapper-timeline.timer snapper-cleanup.timer' "$audit"
grep -Fxq 'initial root restore point' "$audit"
printf 'PASS new root uses requested retention and native timers\n'

: > "$audit"
cron=yes
backup_configure_root "$uuid" >/dev/null
grep -Fq 'TIMELINE_CREATE=no TIMELINE_CLEANUP=no' "$audit"
! grep -Fq 'systemctl enable' "$audit"
printf 'PASS existing cron inhibits duplicate root scheduling\n'

: > "$audit"
cron=no
configs=$'data\t/Storage/main\n'
backup_configure_root "$uuid" > /dev/null
grep -Fq 'TIMELINE_CREATE=no' "$audit"
! grep -Fq 'systemctl enable' "$audit"
printf 'PASS data configuration does not gain new global timer scheduling\n'

: > "$audit"
pacman() { printf 'pacman %s\n' "$*" >> "$audit"; }
backup_install_dependencies python3 python nexora-fixture-snapper snapper nexora-fixture-btrfs btrfs-progs > /dev/null
grep -Fxq 'pacman -S --needed snapper btrfs-progs' "$audit"
printf 'PASS only missing dependencies are installed using the current Arch package database\n'
