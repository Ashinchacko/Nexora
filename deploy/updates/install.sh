#!/usr/bin/env bash
# Standalone installer stage. Call from the main installer with the existing
# confirmation descriptor on stdin and an explicitly chosen Linux account.
set -euo pipefail
export PATH=/usr/bin
umask 077

fail() {
    printf 'System Updates setup: %s\n' "$*" >&2
    exit 1
}

confirm() {
    local answer
    printf '%s [y/N] ' "$1" >&2
    read -r answer || return 1
    [[ $answer == [yY] || $answer == [yY][eE][sS] ]]
}

[[ $EUID == 0 ]] || fail 'Run setup as root or through the authorized installer.'
[[ ( $# == 1 || ( $# == 2 && $2 == --wizard ) ) && $1 =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || fail 'Specify the authorized local Linux account.'
[[ -f /etc/arch-release ]] || fail 'This stage supports Arch Linux.'
account=$1
record=$(getent -s files passwd "$account") || fail 'The Linux account is not configured locally.'
IFS=: read -r name _ uid _ _ home _ <<< "$record"
[[ $name == "$account" && $uid =~ ^[0-9]+$ && $uid -ge 1000 && $uid -ne 65534 &&
    $account != nexora && $home == /* && -d $home ]] || fail 'Choose a local, non-service Linux account with a home.'

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
for asset in nexora-update-checker.socket nexora-update-checker.service nexora-upgrade@.service background_upgrade.py nexora-system-update nexora-system-update.conf 49-nexora-update-inhibitor.rules; do
    [[ -f "$here/$asset" ]] || fail "Missing installer asset $asset."
done
if [[ ${2:-} != --wizard ]]; then
    confirm "Enroll $account for interactive System Updates and keep its systemd user manager active after logout?" ||
        fail 'No update setup changes were made.'
fi

# If this is a repeated installation, share the same coordination locks as the
# wrapper. Keep them open until setup finishes.
if [[ -f /run/nexora-update-admission.lock && -f /run/nexora-update.lock ]]; then
    exec 8</run/nexora-update-admission.lock 9</run/nexora-update.lock
    if ! flock -xn 8 || ! flock -xn 9; then fail 'Another System Updates operation is active.'; fi
fi
[[ ! -e /var/lib/pacman/db.lck && ! -L /var/lib/pacman/db.lck ]] ||
    fail 'Pacman is busy. Leave its database lock in place.'

required=()
for package in pacman-contrib fakeroot tmux python sudo polkit; do
    if ! pacman -Q "$package" >/dev/null 2>&1; then
        required+=("$package")
    fi
done

optional=false
if ! pacman -Q arch-audit >/dev/null 2>&1; then
    optional=true
fi

if [[ ${2:-} == --wizard ]]; then
    (( ${#required[@]} == 0 )) || fail 'Required packages were not installed by the wizard.'
    if $optional; then
        printf 'Security advisory details are unavailable because arch-audit is missing.\n'
    fi
elif (( ${#required[@]} > 0 )); then
    printf 'Required packages: %s\n' "${required[*]}"
    confirm 'Run a full interactive Arch system upgrade to install the required packages?' ||
        fail 'The required dependencies were not installed.'
    if ! pacman -Syu --needed "${required[@]}"; then
        fail 'The full upgrade failed. Complete it before installing any other packages.'
    fi
    # The complete upgrade immediately above synchronized and upgraded this
    # host. Do not synchronize the package database again to install arch-audit.
    if $optional && { ! pacman -Si arch-audit >/dev/null 2>&1 || ! pacman -S --needed arch-audit; }; then
        printf 'Security advisory details will be unavailable because arch-audit could not be installed.\n' >&2
    fi
elif $optional; then
    if ! pacman -Si arch-audit >/dev/null 2>&1; then
        printf 'Security advisory details will be unavailable because arch-audit is absent from the configured package database.\n' >&2
    elif confirm 'Install optional arch-audit through a full interactive Arch system upgrade?'; then
        if ! pacman -Syu --needed arch-audit; then
            printf 'arch-audit setup failed. Complete the full upgrade before installing other packages.\n' >&2
        fi
    fi
fi

if ! getent -s files group nexora-update >/dev/null; then
    groupadd --system nexora-update
fi
for directory in /usr/local/libexec /etc/tmpfiles.d /etc/polkit-1/rules.d; do
    [[ -d $directory ]] || install -d -m 0755 "$directory"
done
install -o root -g root -m 0755 "$here/nexora-system-update" /usr/local/libexec/nexora-system-update
install -d -o root -g root -m 0755 /usr/local/libexec/nexora-update
install -o root -g root -m 0644 "$here/background_upgrade.py" /usr/local/libexec/nexora-update/background_upgrade.py
install -o root -g root -m 0644 "$here/nexora-system-update.conf" /etc/tmpfiles.d/nexora-system-update.conf
install -o root -g root -m 0644 "$here/49-nexora-update-inhibitor.rules" /etc/polkit-1/rules.d/49-nexora-update-inhibitor.rules
systemd-tmpfiles --create /etc/tmpfiles.d/nexora-system-update.conf
if ! id -nG "$account" | tr ' ' '\n' | grep -Fxq nexora-update; then
    gpasswd -a "$account" nexora-update
fi
loginctl enable-linger "$account"
[[ $(loginctl show-user "$account" --property=Linger --value) == yes ]] ||
    fail 'The user manager could not be verified as persistent.'
printf 'System Updates configured for %s. Use a fresh SSH login.\n' "$account"
printf 'If the user manager was already running, verify it sees the updated Linux group membership before upgrading.\n'

# On fresh installs the backend stage creates the nexora user and installs
# the executable later. Both units are pulled in when nexora.service starts.
for unit in nexora-update-checker.socket nexora-update-checker.service nexora-upgrade@.service; do
    install -o root -g root -m 0644 "$here/$unit" "/etc/systemd/system/$unit"
done
systemctl daemon-reload
systemctl enable nexora-update-checker.socket nexora-update-checker.service
if systemctl is-active --quiet nexora.service && /usr/local/bin/nexora-server -help 2>&1 | grep -q update-checker; then
    systemctl restart nexora-update-checker.socket nexora-update-checker.service
fi
