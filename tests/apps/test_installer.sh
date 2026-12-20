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
