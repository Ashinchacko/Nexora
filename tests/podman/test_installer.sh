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
        "bash $root/deploy/podman/install.sh")
            [[ $podman_installed == yes && $fail_worker == no ]]
            ;;
        *)
            printf 'Unexpected privileged call: %s\n' "$*" >&2
            return 1
            ;;
    esac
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

printf '%s\n' 'Podman installer consent, preservation, dependency, and failure fixtures passed.'
