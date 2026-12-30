#!/usr/bin/env bash
# Complete installation steps shared by Install, Update and Repair.
# shellcheck disable=SC2034,SC2154

readonly SSH_ENROLLMENT='/etc/nexora/ssh-enrollment.json'
owner=''
backup_capability=''
arch_advisories=true

install_required_software() {
    local package plan needs_upgrade=false
    local -a packages=(
        acl aardvark-dns bash btrfs-progs caddy ca-certificates curl fakeroot
        go iproute2 jq netavark nftables openssh openssl pacman-contrib passt podman podman-compose
        polkit python python-yaml qrencode shadow smartmontools snapper sudo systemd tmux tzdata util-linux
    )
    local -a missing=()
    # Arch ARM repositories may omit this advisory source. The checker exposes
    # the difference between unavailable data and zero advisories.
    if pacman -Q arch-audit >/dev/null 2>&1 || pacman -Si arch-audit >/dev/null 2>&1; then
        packages+=(arch-audit)
    else
        arch_advisories=false
        log_step 'The configured Arch package database does not list arch-audit'
    fi
    for package in "${packages[@]}"; do
        pacman -Q "$package" >/dev/null 2>&1 || missing+=("$package")
    done
    if (( ${#missing[@]} )); then
        log_step "Missing packages: ${missing[*]}"
        printf '  Installing required Arch packages…\n'
        # An already-refreshed database can require a full upgrade even if
        # a cached installation would otherwise succeed.
        if plan=$(pacman -Sp --needed --print-format '%n' "${missing[@]}" 2>>"$installer_log"); then
            while IFS= read -r package; do
                if [[ -n $package ]] && pacman -Q "$package" >/dev/null 2>&1; then
                    needs_upgrade=true
                    break
                fi
            done <<<"$plan"
        else
            needs_upgrade=true
        fi
        if [[ $needs_upgrade == true ]] ||
            ! as_root pacman -S --needed --noconfirm --noprogressbar "${missing[@]}" >>"$installer_log" 2>&1; then
            printf '  The required packages need a complete Arch package transaction.\n'
            confirm 'Refresh package lists and run a full Arch system upgrade?' ||
                { error 'The required packages could not be installed.'; return 1; }
            # Leave the approved full upgrade interactive. Pacman may need
            # decisions about replacements or local package conflicts.
            as_root pacman -Syu --needed --noprogressbar "${missing[@]}" <&3 || return 1
        fi
    fi
    for package in "${packages[@]}"; do
        pacman -Q "$package" >/dev/null 2>&1 ||
            { error "The required package $package is still missing."; return 1; }
    done
    hash -r
    /usr/bin/python3 -I -c 'import yaml; from zoneinfo import ZoneInfo; ZoneInfo("Etc/UTC")' ||
        { error 'Python package support could not be verified.'; return 1; }
}

# Run steps whose arguments, output and errors contain no credentials.
component() {
    local label=$1
    shift
    printf '  %s…\n' "$label"
    log_step "Started $label"
    if ! as_root "$@" <&3 >>"$installer_log" 2>&1; then
        error "$label did not complete. See the setup log."
        return 1
    fi
    log_step "Completed $label"
}

wizard_helper() {
    local label=$1 script=$2
    shift 2
    component "$label" /usr/bin/bash "$installer_source/deploy/$script" "$@"
}

protected_metadata() {
    as_root test -f "$1" && ! as_root test -L "$1" &&
        [[ $(as_root stat -c '%u:%a' -- "$1") == "0:$2" ]]
}

safe_owner() {
    local name=$1 login uid home shell
    [[ $name =~ ^[a-z_][a-z0-9_-]{0,31}$ && $name != root && $name != nexora ]] || return 1
    IFS=: read -r login _ uid _ _ home shell < <(getent -s files passwd "$name") || return 1
    [[ $login == "$name" && $uid =~ ^[0-9]+$ && $uid -ge 1000 && $uid -lt 65534 &&
        $home == /* && $home != / && -d $home && ! -L $home &&
        $(stat -c %u -- "$home") == "$uid" && $shell != */false && $shell != */nologin ]]
}

choose_owner() {
    local path record default=${SUDO_USER:-${USER:-}} uid map
    owner=
    for path in "$SSH_ENROLLMENT" /etc/nexora-apps.json /etc/nexora/storage-provision-account; do
        if ! as_root test -e "$path" && ! as_root test -L "$path"; then continue; fi
        case "$path" in
            "$SSH_ENROLLMENT")
                protected_metadata "$path" 600 &&
                    record=$(as_root jq -er '.username | select(type == "string")' "$path") || return 1 ;;
            /etc/nexora-apps.json)
                protected_metadata "$path" 644 &&
                    record=$(as_root jq -er '.owner | select(type == "string")' "$path") || return 1 ;;
            *)
                protected_metadata "$path" 600 && record=$(as_root cat -- "$path") || return 1 ;;
        esac
        if [[ -n $owner && $record != "$owner" ]]; then
            error 'The installed SSH, Apps and Storage accounts differ. Their policies were preserved.'
            return 1
        fi
        owner=$record
    done
    if [[ -z $owner ]]; then
        safe_owner "$default" || default=''
        printf 'Local Linux administrator%s: ' "${default:+ [$default]}"
        IFS= read -r -u 3 owner || return 1
        owner=${owner:-$default}
    fi
    safe_owner "$owner" ||
        { error 'Use an existing, non-root Linux administrator with a local home directory.'; return 1; }
    uid=$(id -u "$owner") || return 1
    for map in /etc/subuid /etc/subgid; do
        # shellcheck disable=SC2016
        if ! as_root awk -F: -v owner="$owner" -v id="$uid" \
            '($1 == owner || $1 == id) && $2 ~ /^[0-9]+$/ && $3 >= 65536 {ok=1} END {exit !ok}' "$map"; then
            error "Rootless Podman needs at least 65,536 subordinate IDs for $owner in $map. Review the host account mapping."
            return 1
        fi
    done
}

prepare_storage_management() {
    local fsroot options
    backup_capability=available
    if [[ $root_is_btrfs != true ]]; then
        backup_capability='the system root is not Btrfs'
    else
        fsroot=$(findmnt -n -o FSROOT --mountpoint /) || return 1
        options=$(findmnt -n -o OPTIONS --mountpoint /) || return 1
        if [[ $fsroot == / || $fsroot == */.snapshots || $fsroot == */.snapshots/* ]]; then
            backup_capability='the system root is not a dedicated Btrfs subvolume'
        elif [[ ,$options, != *,rw,* ]]; then
            backup_capability='the system root is read-only'
        fi
    fi
    wizard_helper 'Installing storage management' storage-provision/install.sh "$owner" --wizard || return 1
    log_step "System snapshot capability: $backup_capability"
}

verify_enrolled_ssh() {
    local record=$1 peer port fingerprint observed
    peer=$(jq -er '.peer | select(type == "string")' <<<"$record") || return 1
    port=$(jq -er '.port | select(type == "number" and . >= 1 and . <= 65535 and floor == .)' <<<"$record") || return 1
    fingerprint=$(jq -er '.device_fingerprint | select(type == "string" and startswith("SHA256:"))' <<<"$record") || return 1
    observed=$(as_root /usr/local/bin/nexora-setup ssh-verify --account "$owner" \
        --netbird-address "$pairing_ip" --peer-address "$peer" --port "$port" --device-fingerprint "$fingerprint") || return 1
    pairing_ssh=$(jq -ce --argjson saved "$record" --arg address "$pairing_ip" '
        select($saved.address == $address and .username == $saved.username and .port == $saved.port and
               .host_key_algorithm == $saved.host_key_algorithm and
               .host_key_fingerprint == $saved.host_key_fingerprint)' <<<"$observed") || return 1
}

add_phone_ssh_key() {
    local address record account port fingerprint
    local -a options=()
    address=$(as_root jq -er '.address | select(type == "string")' /etc/nexora/config.json) ||
        { error 'Could not read the installed Nexora server address.'; return 1; }
    clear_netbird_overrides
    if ! read_status || ! is_connected || [[ $(jq -er '.ip' <<<"$nb_status") != "$address" ]]; then
        error 'Connect NetBird using the address registered with this Nexora server.'
        return 1
    fi
    if as_root test -e "$SSH_ENROLLMENT" || as_root test -L "$SSH_ENROLLMENT"; then
        protected_metadata "$SSH_ENROLLMENT" 600 ||
            { error 'The saved SSH enrollment requires review.'; return 1; }
        record=$(as_root cat -- "$SSH_ENROLLMENT") || return 1
        account=$(jq -er --arg address "$address" '
            select(.address == $address and .host_key_algorithm == "ssh-ed25519") |
            .username | select(type == "string" and length > 0)' <<<"$record") ||
            { error 'The saved SSH enrollment differs from this server.'; return 1; }
        port=$(jq -er '.port | select(type == "number" and floor == .)' <<<"$record") || return 1
        fingerprint=$(jq -er '.host_key_fingerprint | select(type == "string" and startswith("SHA256:"))' <<<"$record") || return 1
        options=(--account "$account" --port "$port" --expected-host "$fingerprint")
    fi
    as_root install -o root -g root -m 0755 -T -- "$installer_source/deploy/ssh/nexora-setup" \
        /usr/local/bin/nexora-setup || return 1
    printf '%s\n' 'In Nexora, open SSH key setup and copy the phone’s Ed25519 public key.'
    as_root /usr/local/bin/nexora-setup ssh-add-key --netbird-address "$address" "${options[@]}" <&3
}

configure_wizard_ssh() {
    local record unit
    local -a bootstrap=()
    component 'Installing SSH and Files pairing' install -o root -g root -m 0755 -T -- \
        "$installer_source/deploy/ssh/nexora-setup" /usr/local/bin/nexora-setup || return 1
    if as_root test -e "$SSH_ENROLLMENT" || as_root test -L "$SSH_ENROLLMENT"; then
        if systemctl is-enabled --quiet nexora-sshd.service && ! systemctl is-active --quiet nexora-sshd.service; then
            component 'Starting the saved Nexora SSH service' systemctl start nexora-sshd.service || return 1
        fi
        if ! protected_metadata "$SSH_ENROLLMENT" 600 ||
            ! record=$(as_root cat -- "$SSH_ENROLLMENT") || ! verify_enrolled_ssh "$record"; then
            error 'The saved phone or SSH host key could not be verified. Restore the paired key and listener or review the enrollment locally.'
            return 1
        fi
        return 0
    fi
    if ! as_root test -e /etc/ssh/nexora-sshd.conf; then
        for unit in sshd.service sshd.socket nexora-sshd.service; do
            if systemctl is-active --quiet "$unit" || systemctl is-enabled --quiet "$unit"; then
                break
            fi
            if [[ $unit == nexora-sshd.service ]]; then bootstrap=(--fresh-openssh); fi
        done
    fi
    printf '%s\n' 'Connect your phone to NetBird. In Nexora, open SSH key setup and generate a device key.' \
        'Allow only your administrator devices to reach the server in NetBird.'
    record=$(as_root /usr/local/bin/nexora-setup ssh-add-key --account "$owner" \
        --netbird-address "$pairing_ip" --enrollment-json "${bootstrap[@]}" <&3) || return 1
    if [[ -z $record ]] || ! verify_enrolled_ssh "$record"; then
        error 'Phone key enrollment did not complete.'
        return 1
    fi
    # The backend owns this directory. Publish metadata without overwriting an
    # enrollment from a concurrent run.
    # shellcheck disable=SC2016
    printf '%s\n' "$record" | as_root /usr/bin/bash -c '
        set -eu
        umask 077
        dir=${1%/*}
        [[ -d $dir && ! -L $dir && $(stat -c %u "$dir") == 0 ]]
        (( (8#$(stat -c %a "$dir") & 022) == 0 ))
        file=$(mktemp "$dir/.ssh-enrollment.XXXXXXXX")
        cleanup_record() { unlink -- "$file"; }
        trap cleanup_record EXIT
        cat >"$file"
        ln -T -- "$file" "$1"
    ' nexora-ssh "$SSH_ENROLLMENT"
}

install_wizard_components() {
    local backup_mode=--wizard
    configure_podman --wizard || return 1
    wizard_helper 'Configuring rootless Apps and Compose' apps/install.sh "$owner" "$pairing_ip" --wizard || return 1
    wizard_helper 'Configuring private application certificates' certificates/install.sh "$owner" --wizard || return 1
    wizard_helper 'Installing Files operations' files-sftp/install.sh "$owner" --wizard || return 1
    if [[ $backup_capability != available ]]; then backup_mode=--collector-only; fi
    wizard_helper 'Configuring System Backup' backup/install.sh "$backup_mode" || return 1
    wizard_helper 'Installing persistent backup operations' backup/enroll.sh --wizard "$owner" || return 1
    wizard_helper 'Installing backup replication support' backup/infra/install.sh --wizard || return 1
    if [[ $backup_capability == available ]]; then
        wizard_helper 'Resuming previously approved backup jobs' backup/infra/install.sh --initial || return 1
    fi
}

verify_wizard_components() {
    local unit boot state unauthorized ssh_ready=false
    local -a active_units=(
        nexora.service nexora-firewall.service nexora-monitor.service nexora-smart.timer
        nexora-drive-protection.timer nexora-drive-protection-shutdown.timer
        nexora-storage-provision-report.timer nexora-update-checker.socket nexora-podman.socket
        nexora-certificate-proxy.service nexora-certificate-firewall.service nexora-certificate-refresh.timer
        nexora-backup-status.timer nexora-backup-infra-report.timer
    )
    for unit in "${active_units[@]}"; do
        if ! systemctl is-active --quiet "$unit"; then
            error "A required service did not start ($unit)."
            return 1
        fi
        case "$unit" in
            nexora-firewall.service|nexora-certificate-firewall.service) continue ;;
        esac
        boot=$(systemctl is-enabled "$unit" 2>/dev/null) || true
        [[ $boot == enabled ]] || { error "A required service is not enabled at boot ($unit)."; return 1; }
    done
    for unit in nexora-sshd.service sshd.socket sshd.service; do
        if systemctl is-active --quiet "$unit" && [[ $(systemctl is-enabled "$unit" 2>/dev/null) == enabled ]]; then
            ssh_ready=true
            break
        fi
    done
    [[ $ssh_ready == true ]] || { error 'The verified SSH listener must be enabled at boot.'; return 1; }
    [[ $(loginctl show-user "$owner" -p Linger --value) == yes ]] ||
        { error 'The Linux account cannot keep background jobs running after logout.'; return 1; }
    [[ $(systemctl show nexora.service -p User --value) == nexora &&
        $(systemctl show nexora-monitor.service -p User --value) == nexora ]] ||
        { error 'The backend or monitor is not configured to run as the unprivileged Nexora user.'; return 1; }

    # Refresh reports without provisioning disks. Missing compatible SMART hardware
    # can yield an empty report, but a collector failure still stops setup.
    component 'Checking storage inventory' systemctl start nexora-storage-provision-report.service || return 1
    component 'Checking drive monitoring' systemctl start nexora-smart.service || return 1
    component 'Checking backup status' systemctl start nexora-backup-status.service || return 1
    if [[ $backup_capability == available ]]; then
        wizard_helper 'Checking the verified root snapshot configuration' backup/install.sh --is-configured || return 1
    fi
    component 'Checking backup replication status' systemctl start nexora-backup-infra-report.service || return 1
    component 'Checking the Podman inventory policy' /usr/local/bin/nexora-server --mode=podman-policy-check || return 1
    component 'Checking application certificates' systemctl start nexora-certificate-refresh.service || return 1
    component 'Checking the system update service' systemctl start nexora-update-checker.service || return 1
    state=$(systemctl is-active nexora-update-checker.service) || return 1
    [[ $state == active ]] || { error 'The system update checker did not start.'; return 1; }
    if ! read_status || ! is_connected; then
        error 'NetBird disconnected before verification.'
        return 1
    fi
    unauthorized=$(as_root curl -qsS --noproxy '*' --connect-timeout 3 --max-time 8 \
        --cacert /etc/nexora/tls/ca.crt -o /dev/null -w '%{http_code}' \
        "https://$pairing_ip:8443/api/v1/storage/devices") || return 1
    [[ $unauthorized == 401 ]] || { error 'The HTTPS administrator access check failed.'; return 1; }
    log_step 'Verified backend HTTPS and authentication boundary, monitoring, helper services and boot activation'
}
