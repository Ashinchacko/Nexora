#!/usr/bin/env bash
# Upgrade Drive Protection without changing existing disk or filesystem configuration.
set -euo pipefail
export PATH=/usr/bin
umask 077

[[ $EUID == 0 && $# -eq 0 ]] || {
    printf '%s\n' 'Run this setup with sudo and no arguments.' >&2
    exit 1
}
for command in python3 findmnt btrfs smartctl systemctl busctl flock; do
    command -v "$command" >/dev/null || { printf 'Missing dependency: %s\n' "$command" >&2; exit 1; }
done
getent -s files group nexora >/dev/null
[[ -x /usr/local/bin/nexora-smart ]] || { printf '%s\n' 'Install the updated Nexora SMART collector first.' >&2; exit 1; }
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
root=/usr/local/libexec/nexora-drive-protection
exec 9>>/run/nexora-deploy.lock
flock -n 9 || { printf '%s\n' 'Another Nexora deployment is active.' >&2; exit 1; }
if [[ -e $root || -L $root ]]; then
    [[ -d $root && ! -L $root && $(stat -c '%u:%a' -- "$root") == 0:755 ]]
else
    install -d -o root -g root -m 0755 -- "$root"
fi
publish() {
    local source=$1 target=$2 temp
    if [[ -e $target || -L $target ]]; then
        [[ -f $target && ! -L $target && $(stat -c '%u:%a' -- "$target") == 0:644 ]]
    fi
    temp=$(mktemp "${target%/*}/.nexora-drive-protection.XXXXXXXX")
    if ! install -o root -g root -m 0644 -- "$source" "$temp" || ! mv -fT -- "$temp" "$target"; then
        unlink -- "$temp"
        return 1
    fi
}
# Stop the old timers and verify both workers are idle before replacing assets.
# Restore previously running timers if an upgrade step fails.
restore_timers=()
restore_on_failure() {
    local result=$?
    if ((result != 0)) && (("${#restore_timers[@]}" != 0)); then
        systemctl start "${restore_timers[@]}" || true
    fi
}
trap restore_on_failure EXIT
for timer in nexora-drive-protection.timer nexora-drive-protection-shutdown.timer; do
    if [[ -f /etc/systemd/system/$timer ]]; then
        if systemctl is-active --quiet "$timer"; then
            restore_timers+=("$timer")
        fi
        systemctl stop "$timer"
    fi
done
for worker in nexora-drive-protection.service nexora-drive-protection-shutdown.service; do
    if [[ -f /etc/systemd/system/$worker ]]; then
        active=$(systemctl show --property=ActiveState --value "$worker")
        if [[ "$active" != inactive && "$active" != failed ]]; then
            printf 'Wait for %s to finish before updating.\n' "$worker" >&2
            exit 1
        fi
    fi
done
for file in policy.py drive-protection.py; do
    publish "$here/$file" "$root/$file"
done
for unit in nexora-drive-protection.service nexora-drive-protection.timer nexora-drive-protection-shutdown.service nexora-drive-protection-shutdown.timer; do
    publish "$here/$unit" "/etc/systemd/system/$unit"
done
systemctl daemon-reload
systemctl enable --now nexora-drive-protection.timer nexora-drive-protection-shutdown.timer
systemctl --no-block start nexora-drive-protection.service
trap - EXIT
printf '%s\n' 'Drive Protection monitoring is enabled. Automatic shutdown is off on new installations.'
