#!/usr/bin/env bash
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
source "$root/install.sh"

dependencies=0
installed=0
nb_status='{"ip":"100.72.13.4"}'
pairing_ssh='{"username":"fixture-media"}'
confirmed=false

confirm() { "$confirmed"; }
ensure_arch_packages() {
    [[ " $* " == *' podman-compose podman-compose '* &&
        " $* " == *' /usr/lib/podman/aardvark-dns aardvark-dns '* ]]
    (( dependencies += 1 ))
}
as_root() {
    if [[ $1 == pacman ]]; then
        [[ "$*" == 'pacman -S --needed python-yaml tzdata' ]]
        return
    fi
    [[ $# == 4 && $1 == /usr/bin/bash && $2 == "$root/deploy/apps/install.sh" &&
        $3 == fixture-media && $4 == 100.72.13.4 ]]
    (( installed += 1 ))
}

configure_discover
[[ $installed == 0 && $dependencies == 0 ]]
confirmed=true
pairing_ssh='{"username":"root"}'
if configure_discover; then exit 1; fi
[[ $installed == 0 && $dependencies == 0 ]]
pairing_ssh='{"username":"fixture-media"}'
exec 3</dev/null
configure_discover
[[ $installed == 1 && $dependencies == 1 ]]
pairing_ssh=''
exec 3<<<'fixture-media'
configure_discover
[[ $installed == 2 && $dependencies == 2 ]]
printf '%s\n' 'Discover installer handoff fixtures passed.'

installer_source=$root
pairing_ip=100.72.13.4
enrolled=false
refreshed=0
as_root() {
    case "$1" in
        test) [[ $* == 'test -e /etc/nexora-apps.json' ]] && "$enrolled" ;;
        jq) [[ ${*: -1} == /etc/nexora-apps.json ]]; printf '%s\n' fixture-media ;;
        /usr/bin/bash)
            [[ $# == 5 && $2 == "$root/deploy/apps/install.sh" && $3 == fixture-media &&
                $4 == 100.72.13.4 && $5 == --refresh-only ]] || return 1
            (( refreshed += 1 ))
            ;;
        *) return 1 ;;
    esac
}
refresh_discover
[[ $refreshed == 0 ]]
enrolled=true
refresh_discover
[[ $refreshed == 1 ]]
printf '%s\n' 'Discover upgrade preserves the enrolled account and invokes the helper-only refresh.'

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
