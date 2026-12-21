#!/usr/bin/env bash
# Install the collector from the same trusted checkout as the backend.
set -euo pipefail
export PATH=/usr/bin
umask 077

[[ $EUID == 0 && $# == 1 && -f $1 && ! -L $1 && -x /usr/bin/smartctl ]] || {
    printf '%s\n' 'Run as root with the built nexora-smart binary and smartmontools installed.' >&2
    exit 1
}
getent -s files group nexora >/dev/null
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
exec 9>/run/nexora-deploy.lock
flock -n 9 || { printf '%s\n' 'Another Nexora deployment is active.' >&2; exit 1; }

publish() {
    local source=$1 target=$2 mode=$3 staging
    if [[ -e $target || -L $target ]]; then
        [[ -f $target && ! -L $target && $(stat -c '%u:%a' -- "$target") == "0:${mode#0}" ]]
    fi
    staging=$(mktemp "${target%/*}/.nexora-smart.XXXXXXXX")
    if install -o root -g root -m "$mode" -- "$source" "$staging" && mv -fT -- "$staging" "$target"; then
        return
    fi
    unlink -- "$staging"
    return 1
}

publish "$1" /usr/local/bin/nexora-smart 0755
for unit in nexora-smart.service nexora-smart.timer; do
    publish "$here/$unit" "/etc/systemd/system/$unit" 0644
done
systemctl daemon-reload
systemctl enable --now nexora-smart.timer
systemctl --no-block start nexora-smart.service
