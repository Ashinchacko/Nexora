#!/usr/bin/env bash
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
source "$root/install.sh"

installer_source=$root
installer_log=$(mktemp)
trap 'rm -f -- "$installer_log"' EXIT
owner=fixture-media
pairing_ip=100.72.13.4
backup_capability=available
as_root() {
    if [[ $2 == "$root/deploy/apps/install.sh" ]]; then
        [[ $# == 5 && $1 == /usr/bin/bash && $3 == fixture-media && $4 == 100.72.13.4 && $5 == --wizard ]] || return 1
        printf 'Verified Apps wizard handoff\n'
    fi
}
install_wizard_components 3</dev/null >/dev/null
grep -Fq 'Verified Apps wizard handoff' "$installer_log"
printf '%s\n' 'Discover wizard handoff uses the saved account and NetBird binding.'

# Source only the retirement function. Running the full installer would
# require a real enrolled account and rootless Podman setup.
# shellcheck source=/dev/null
source <(sed -n '/^retire_legacy_database_timer() {$/,/^}$/p' "$root/deploy/apps/install.sh")
# shellcheck disable=SC2034
user_home=/fixture/home
as_owner() {
    case "$*" in
        *' list-unit-files '*) printf '%s\n' 'nexora-immich-backup.timer disabled' ;;
        *'-p ActiveState '*) printf '%s\n' inactive ;;
        *'-p UnitFileState '*) printf '%s\n' disabled ;;
        *) printf 'Unexpected retirement command: %s\n' "$*" >&2; return 1 ;;
    esac
}
retire_legacy_database_timer </dev/null
printf '%s\n' 'Discover leaves an already-disabled Nexora timer alone.'
