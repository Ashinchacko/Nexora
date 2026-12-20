#!/usr/bin/env bash
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
# shellcheck source=../../install.sh
source "$root/install.sh"

audit=()
as_root() {
    audit+=("$*")
}
confirm() {
    [[ $1 == 'Would you like to configure SSH terminal and SFTP access now?' ]] ||
        { printf 'Unexpected prompt: %s\n' "$1" >&2; exit 2; }
    return 1
}

output=$(mktemp)
trap 'rm -f -- "$output"' EXIT
configure_ssh_terminal > "$output"
[[ ${#audit[@]} == 1 ]]
[[ ${audit[0]} == 'install -o root -g root -m 0755 -T -- '*'/deploy/ssh/nexora-setup /usr/local/bin/nexora-setup' ]]
[[ -z $pairing_ssh ]]
grep -q 'SSH setup skipped' "$output"
printf '%s\n' 'Skipped setup installs only the local key utility and emits no SSH pairing metadata.'
