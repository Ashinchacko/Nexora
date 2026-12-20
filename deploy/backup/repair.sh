#!/usr/bin/env bash
# Run interactively with sudo from a trusted Nexora checkout.
set -euo pipefail
export PATH=/usr/bin LC_ALL=C

if [[ $EUID != 0 || ! -t 0 || ! -t 1 || $# != 1 || ! -f /etc/arch-release ]]; then
    printf '%s\n' 'Usage on an Arch server, from an interactive terminal: sudo bash deploy/backup/repair.sh PAIRED_LINUX_USER' >&2
    exit 1
fi
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
exec /usr/bin/bash "$source_dir/enroll.sh" --repair "$1"
