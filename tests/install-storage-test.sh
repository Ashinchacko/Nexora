#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/../install.sh"
as_root() { echo 'unexpected privileged call' >&2; exit 1; }
configure_storage 3<<<''
configure_storage 3<<<'n'
configure_storage 3</dev/null
pacman() { exit 1; }
called=no
as_root() {
    [[ "$*" == 'pacman -S --needed btrfs-progs util-linux' ]] || exit 1
    called=yes
}
ensure_arch_packages missing_mkfs btrfs-progs missing_btrfs btrfs-progs missing_lsblk util-linux 3</dev/null
[[ $called == yes ]]
as_root() { return 1; }
if ensure_arch_packages missing_mkfs btrfs-progs 3</dev/null; then exit 1; fi
echo 'Storage skip and dependency fixtures passed'
