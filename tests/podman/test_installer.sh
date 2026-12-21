#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
# shellcheck source=../../install.sh
source "$root/install.sh"

calls=()
podman_installed=no
fail_package=no
fail_worker=no

command() {
    if [[ $* == '-v podman' ]]; then
        [[ $podman_installed == yes ]] || return 1
        printf '%s\n' /usr/bin/podman
    elif [[ $* == '-v pacman' ]]; then
        printf '%s\n' /usr/bin/pacman
    elif [[ ${1:-} == -v && ${2:-} =~ ^(podman-compose|skopeo|curl|python3|newuidmap|newgidmap)$ ]]; then
        printf '/usr/bin/%s\n' "$2"
    else
        builtin command "$@"
    fi
}

as_root() {
    calls+=("$*")
    case "$*" in
        'pacman -S --needed podman')
            [[ $fail_package == no ]] || return 1
            podman_installed=yes
            ;;
        "bash $root/deploy/podman/install.sh"|"bash $root/deploy/podman/install.sh media")
            [[ $podman_installed == yes && $fail_worker == no ]]
            ;;
        *)
            printf 'Unexpected privileged call: %s\n' "$*" >&2
            return 1
            ;;
    esac
}

jq() {
    [[ $1 == -er ]] || return 1
    read -r input
    [[ $input == '{"username":"media"}' ]] || return 1
    printf '%s\n' media
}

configure_podman 3<<<'' >/dev/null
configure_podman 3<<<'n' >/dev/null
configure_podman 3</dev/null >/dev/null
[[ ${#calls[@]} == 0 ]]

podman_installed=yes
configure_podman 3<<<'yes' >/dev/null
[[ ${#calls[@]} == 1 && ${calls[0]} == "bash $root/deploy/podman/install.sh" ]]

calls=()
podman_installed=no
configure_podman 3<<<'yes' >/dev/null
[[ ${#calls[@]} == 2 && ${calls[0]} == 'pacman -S --needed podman' &&
   ${calls[1]} == "bash $root/deploy/podman/install.sh" ]]

calls=()
podman_installed=no
fail_package=yes
if configure_podman 3<<<'yes' >/dev/null 2>&1; then
    printf '%s\n' 'Podman setup ignored a package installation failure.' >&2
    exit 1
fi
[[ ${#calls[@]} == 1 && ${calls[0]} == 'pacman -S --needed podman' ]]

calls=()
podman_installed=yes
fail_worker=yes
if configure_podman 3<<<'yes' >/dev/null 2>&1; then
    printf '%s\n' 'Podman setup ignored a broker setup failure.' >&2
    exit 1
fi
[[ ${#calls[@]} == 1 && ${calls[0]} == "bash $root/deploy/podman/install.sh" ]]

calls=()
fail_worker=no
pairing_ssh='{"username":"media"}'
configure_podman 3<<<'yes' >/dev/null
[[ ${#calls[@]} == 1 && ${calls[0]} == "bash $root/deploy/podman/install.sh media" ]]

# Exercise upgrade admission without creating or replacing units in /etc.
source "$root/deploy/podman/install.sh"
unit=nexora-podman-check.service
fixture_dir=$(mktemp -d)
trap 'unlink "$fixture_dir/missing" 2>/dev/null || true; unlink "$fixture_dir/stock"; rmdir "$fixture_dir"' EXIT
new_unit="$root/deploy/podman/$unit"
previous="$fixture_dir/stock"
review_unit "$unit" "$new_unit" "$fixture_dir/missing"
stat() {
    [[ ${*: -1} == "$previous" ]] || return 1
    printf '%s\n' '0:644'
}
sed -E '/^(StartLimitIntervalSec|StartLimitBurst|Restart|RestartSec)=/d' "$new_unit" >"$previous"
review_unit "$unit" "$new_unit" "$previous"
printf '\n# operator customization\n' >>"$previous"
if review_unit "$unit" "$new_unit" "$previous"; then
    printf '%s\n' 'Podman setup accepted an operator-customized checker unit.' >&2
    exit 1
fi
ln -s "$previous" "$fixture_dir/missing"
if review_unit "$unit" "$new_unit" "$fixture_dir/missing"; then
    printf '%s\n' 'Podman setup accepted a symlinked checker unit.' >&2
    exit 1
fi

printf '%s\n' 'Podman installer consent, preservation, dependency, and failure fixtures passed.'
