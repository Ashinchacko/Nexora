#!/usr/bin/env bash
# Check the main installer's handoff without running pacman or systemd.
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
# shellcheck source=../../install.sh
source "$root/install.sh"

as_root() {
    [[ $# == 3 && $1 == /usr/bin/bash && $2 == "$root/deploy/updates/install.sh" && $3 == fixture-admin ]] || return 1
    called=$((called + 1))
}

called=0
pairing_ssh='{"username":"fixture-admin"}'
exec 3</dev/null
configure_system_updates
[[ $called == 1 ]]

pairing_ssh=''
exec 3<<<'n'
configure_system_updates
[[ $called == 1 ]]

exec 3<<<$'y\nfixture-admin'
configure_system_updates
[[ $called == 2 ]]
printf '\nSystem Updates installer handoff fixtures passed.\n'
