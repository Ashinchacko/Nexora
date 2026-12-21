#!/usr/bin/env bash
set -euo pipefail
export PATH=/usr/bin
umask 077

[[ $EUID == 0 ]] || { printf '%s\n' 'Run this bundle with interactive sudo.' >&2; exit 1; }
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
sha256sum --strict --check checksums
bin=/usr/local/bin/nexora-server
[[ -x $bin && ! -L $bin ]]
[[ $(systemctl show -p User --value nexora) == nexora ]]
[[ $(systemctl show -p NoNewPrivileges --value nexora) == yes ]]
network=$(systemctl show -p RestrictNetworkInterfaces --value nexora)
[[ $network == *lo* && -n $network ]]

if [[ -d /var/lib/nexora-podman-jobs ]]; then
    for receipt in /var/lib/nexora-podman-jobs/*.json; do
        [[ -e $receipt ]] || continue
        case "${receipt##*/}" in registry-*) continue ;; esac
        jq -e '.state == "completed" or .state == "failed"' "$receipt" >/dev/null ||
            { printf '%s\n' 'A Podman update is active or unverified. Resolve it before activation.' >&2; exit 1; }
    done
fi
if systemctl is-active --quiet nexora-podman-check.service; then
    printf '%s\n' 'Wait for the current registry check before activation.' >&2
    exit 1
fi

backup=$(mktemp -d /var/backups/nexora-podman-repair.XXXXXXXX)
cp -a -- "$bin" "$backup/previous"
units=(nexora-podman.service nexora-podman.socket nexora-podman-check.service nexora-podman-check.timer)
for unit in "${units[@]}"; do
    cp -a -- "/etc/systemd/system/$unit" "$backup/$unit"
done
cp -a -- /etc/nexora/podman "$backup/policy"
printf 'Backup saved in %s\n' "$backup"

replace_binary() {
    local next
    next=$(mktemp /usr/local/bin/.nexora-podman.XXXXXXXX)
    install -o root -g root -m 0755 -T "$1" "$next"
    mv -fT -- "$next" "$bin"
}
rollback() {
    trap - ERR
    printf 'Activation failed. Restoring files from %s\n' "$backup" >&2
    systemctl stop nexora-podman-check.timer nexora-podman-check.service nexora-podman.socket nexora-podman.service || true
    replace_binary "$backup/previous"
    for unit in "${units[@]}"; do
        cp -a -- "$backup/$unit" "/etc/systemd/system/$unit"
    done
    systemctl daemon-reload
    systemctl restart nexora nexora-update-checker.service nexora-podman.socket nexora-podman-check.timer
}
trap rollback ERR
systemctl stop nexora-podman-check.timer nexora-podman.socket nexora-podman.service
replace_binary ./nexora-server
bash deploy/podman/install.sh --repair
systemctl restart nexora nexora-update-checker.service
for unit in nexora nexora-update-checker.service nexora-podman.socket nexora-podman-check.timer; do
    systemctl is-active --quiet "$unit"
done
test "$(systemctl show -p RestrictNetworkInterfaces --value nexora)" = "$network"
test "$(systemctl show -p User --value nexora)" = nexora
test "$(systemctl show -p NoNewPrivileges --value nexora)" = yes
trap - ERR
systemctl reset-failed nexora-podman-check.service
systemctl start nexora-podman-check.service
systemctl show nexora-podman-check.service -p Result -p ExecMainStatus
journalctl -u nexora-podman-check.service -n 15 --no-pager
