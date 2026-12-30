#!/usr/bin/env bash
# Interactive wizard support. Credential-bearing commands keep their own terminal I/O.
# The wizard reads and writes these functions' shared state in install.sh.
# shellcheck disable=SC2034,SC2154

installer_log=''
installer_stage=''

open_installer_terminal() {
    { exec 3<>/dev/tty; } 2>/dev/null
}

log_step() {
    [[ -n $installer_log ]] || return 0
    printf '%s %s\n' "$(date -u +%FT%TZ)" "$*" >> "$installer_log"
}

log_build_failure() {
    local output=$1
    if grep -Eqi 'no space left on device|disk quota exceeded' "$output"; then
        log_step 'Go build ran out of build-cache or temporary storage space.'
    elif grep -Eqi 'requires go >=|toolchain not available' "$output"; then
        log_step 'Go compiler or toolchain version is unavailable.'
    elif grep -Eqi 'connection refused|could not resolve|no such host|i/o timeout|TLS handshake timeout' "$output"; then
        log_step 'Go could not reach a build dependency or toolchain mirror.'
    else
        log_step 'Go build failed before the existing service was changed.'
    fi
}

open_installer_log() {
    local directory=$HOME
    if (( EUID == 0 )); then directory=/var/log; fi
    installer_log=$(mktemp "$directory/.nexora-install.XXXXXXXX.log") || return 1
    printf 'Setup log: %s\n' "$installer_log"
}

begin_stage() {
    installer_stage=$1
    heading "$1"
    log_step "Started $1"
}

finish_stage() {
    log_step "Completed $installer_stage"
    printf '  ✓ Complete\n'
    installer_stage=''
}

installer_exit() {
    local result=$?
    cleanup
    if (( result != 0 )); then
        log_step "Stopped during ${installer_stage:-setup} (exit $result)"
        if [[ -n $installer_stage ]]; then printf 'Setup stopped during %s.\n' "$installer_stage" >&2; fi
        if [[ -n $installer_log ]]; then printf 'Setup log: %s\n' "$installer_log" >&2; fi
        printf 'Run the wizard again to resume, or choose Repair if Nexora is already installed.\n' >&2
    fi
}

probe_host() {
    local os_release=${1:-/etc/os-release} systemd_dir=${2:-/run/systemd/system} memory_file=${3:-/proc/meminfo}
    local architecture rootfs btrfs_root available memory cpu interfaces podman netbird
    if [[ ! -r $os_release ]] || ! arch_linux "$os_release"; then
        error 'Use a booted Arch Linux server.'
        return 1
    fi
    architecture=$(uname -m) || return 1
    case "$architecture" in
        x86_64|aarch64) ;;
        *) error "Nexora requires a 64-bit x86 or ARM system. Found $architecture."; return 1 ;;
    esac
    if [[ ! -d $systemd_dir ]] || ! command -v systemctl >/dev/null; then
        error 'Start Arch Linux normally before installing Nexora.'
        return 1
    fi
    rootfs=$(findmnt -n -o FSTYPE --target /) || { error 'Could not identify the system filesystem.'; return 1; }
    root_is_btrfs=false
    if [[ $rootfs == btrfs ]]; then
        root_is_btrfs=true
        btrfs_root=$(findmnt -n -o FSROOT --target /) || return 1
        if [[ $btrfs_root == / ]]; then
            printf 'Btrfs root uses the top-level volume. System snapshots may be unavailable.\n'
        fi
    else
        printf 'System filesystem is %s. System snapshots require a Btrfs root subvolume.\n' "$rootfs"
    fi
    available=$(df -Pk -- / | awk 'NR == 2 {print $4}') || return 1
    [[ $available =~ ^[0-9]+$ ]] || { error 'Could not read free system storage.'; return 1; }
    (( available >= 1048576 )) ||
        { error 'Free at least 1 GiB on the system filesystem before continuing.'; return 1; }
    memory=$(awk '/^MemTotal:/ {print int($2 / 1024); exit}' "$memory_file")
    cpu=$(getconf _NPROCESSORS_ONLN) || return 1
    interfaces='pending package setup'
    if command -v ip >/dev/null; then
        interfaces=$(ip -o link show | awk -F': ' '$2 != "lo" {count++} END {print count+0}') || return 1
    fi
    [[ $cpu =~ ^[1-9][0-9]*$ && $memory =~ ^[1-9][0-9]*$ ]] ||
        { error 'Could not read CPU and memory information for this server.'; return 1; }
    netbird='setup required'
    podman='setup required'
    if command -v netbird >/dev/null; then netbird='installed'; fi
    if command -v podman >/dev/null; then podman='installed'; fi
    printf '%s · %s CPU threads · %s MiB RAM · %s network interfaces\n' "$architecture" "$cpu" "$memory" "$interfaces"
    printf '%s · %s GiB free on the system filesystem\n' "$rootfs" "$((available / 1048576))"
    printf 'NetBird %s · Podman %s\n' "$netbird" "$podman"
    log_step "Host $architecture; $cpu CPU threads; $memory MiB RAM; filesystem $rootfs; $available KiB free; $interfaces network interfaces; NetBird $netbird; Podman $podman"
    if [[ $root_is_btrfs == true ]]; then
        findmnt -rn -t btrfs -o TARGET,FSROOT | while read -r target subtree; do
            log_step "Btrfs mount $target, subvolume $subtree"
        done
    fi
}

installed_nexora() {
    local file
    for file in /etc/nexora/config.json /var/lib/nexora-data/nexora.db \
        /etc/systemd/system/nexora.service /usr/local/bin/nexora-server /etc/nexora/tls/ca.crt; do
        if as_root test -e "$file"; then return 0; fi
    done
    return 1
}

choose_install_action() {
    local answer
    if ! installed_nexora; then install_action=install; return 0; fi
    printf '\nExisting Nexora installation found.\n\n'
    printf '%s\n' '1. Update Nexora' '2. Repair installation' '3. Add administrator' '4. Manage administrators' '5. View server status' '6. Uninstall Nexora' '7. Add phone SSH key' '8. Exit'
    while true; do
        printf 'Choose an option [8]: '
        IFS= read -r -u 3 answer || return 1
        case "${answer:-8}" in
            1) install_action=update; return ;;
            2) install_action=repair; return ;;
            3) install_action=invite_admin; return ;;
            4) install_action=manage_admins; return ;;
            5) install_action=status; return ;;
            6) install_action=uninstall; return ;;
            7) install_action=ssh_add_key; return ;;
            8) install_action='exit'; return ;;
            *) printf 'Enter a number from 1 to 8.\n' ;;
        esac
    done
}

show_install_status() {
    local unit state enabled
    for unit in nexora.service nexora-monitor.service nexora-firewall.service nexora-smart.timer \
        nexora-update-checker.socket nexora-podman.socket nexora-backup-status.timer \
        nexora-storage-provision-report.timer nexora-drive-protection.timer \
        nexora-certificate-proxy.service nexora-backup-infra-report.timer; do
        state=$(systemctl is-active "$unit" 2>/dev/null) || true
        enabled=$(systemctl is-enabled "$unit" 2>/dev/null) || true
        printf '%-33s %s (%s)\n' "$unit" "${state:-unavailable}" "${enabled:-unknown}"
    done
    printf 'Administrator data and monitoring history: /var/lib/nexora-data\n'
}

uninstall_backend() {
    printf '\nThis removes the core Nexora API and monitoring services.\n'
    printf '%s\n' 'Server applications, installed helpers, NetBird, SSH, RAID arrays, snapshots and data will be kept.' \
        'Administrator accounts, TLS identity, settings and monitoring history will be available on reinstall.'
    if ! confirm 'Uninstall the core Nexora backend?'; then printf 'Uninstall cancelled.\n'; return 0; fi
    as_root bash "$installer_source/deploy/install-backend.sh" --uninstall
}

select_server_name() {
    local answer
    if as_root test -e /etc/nexora/config.json; then
        server_name=$(as_root jq -er '.name | select(type == "string" and length > 0 and length <= 253)' /etc/nexora/config.json) ||
            { error 'The saved Nexora server name could not be read. Check the existing configuration.'; return 1; }
        return 0
    fi
    server_name=$(hostname -s 2>/dev/null) || server_name=''
    if [[ ! $server_name =~ ^[[:alnum:]][[:alnum:]._-]{0,62}$ ]]; then server_name='Nexora Server'; fi
    while true; do
        printf 'Server display name [%s]: ' "$server_name"
        IFS= read -r -u 3 answer || return 1
        if [[ -z $answer ]]; then return 0; fi
        if [[ ${#answer} -le 64 && $answer =~ [^[:space:]] && ! $answer =~ [[:cntrl:]] ]]; then
            server_name=$answer
            return 0
        fi
        printf 'Use 1–64 characters with no control characters.\n'
    done
}

show_ready() {
    local qr
    qr=$(show_pairing "$pairing_ip" "$pairing_fingerprint" compact) || { printf '%s\n' "$qr"; return 1; }
    printf '\nYour Nexora server is ready.\n'
    printf 'Server: %s\nConnection: NetBird connected\nAddress: https://%s:8443\n' "$server_name" "$pairing_ip"
    printf '%s\n' "$qr"
    printf 'Connect your phone to NetBird, open Nexora, scan the QR code, and sign in.\n'
    if confirm 'Show manual pairing details?'; then print_pairing_details "$pairing_ip" "$pairing_fingerprint"; fi
}

installed_admin_command() {
    as_root test -x /usr/local/bin/nexora-server ||
        { error 'Choose Repair to install the Nexora server first.'; return 1; }
    as_root runuser -u nexora -- /usr/local/bin/nexora-server "$@"
}

invite_administrator() {
    local username identity ip fingerprint invite payload format
    as_root systemctl is-active --quiet nexora.service ||
        { error 'Start Nexora before creating an invitation.'; return 1; }
    identity=$(as_root jq -er '.address | select(type == "string")' /etc/nexora/config.json) || return 1
    if ! read_status || ! is_connected; then
        error 'Connect the server to NetBird before creating an invitation.'
        return 1
    fi
    ip=$(jq -er '.ip' <<<"$nb_status") || return 1
    [[ $ip == "$identity" ]] || { error 'The server address differs from its pairing configuration.'; return 1; }
    fingerprint=$(as_root openssl x509 -in /etc/nexora/tls/ca.crt -noout -sha256 -fingerprint) || return 1
    fingerprint=${fingerprint#*=}
    fingerprint=${fingerprint//:/}
    [[ $fingerprint =~ ^[A-F0-9]{64}$ ]] || return 1
    printf 'New administrator username: '
    IFS= read -r -u 3 username || return 1
    invite=$(installed_admin_command --mode=invite-admin --username "$username") || return 1
    payload=$(jq -ce --arg address "https://$ip:8443" --arg ca "SHA256:$fingerprint" '
        .token | select(type == "string" and test("^[A-Za-z0-9_-]{43}$")) |
        {version:1,address:$address,ca_fingerprint:$ca,enrollment_token:.}' <<<"$invite") || return 1
    format=ANSIUTF8
    if [[ ${NEXORA_QR_FORMAT:-} == UTF8 || ${TERM:-} == dumb || -n ${NO_COLOR:-} ]]; then format=UTF8; fi
    printf '\nConnect the new phone to NetBird and scan this single-use invitation in Nexora.\n'
    qrencode -t "$format" -m 4 <<<"$payload" ||
        { error 'Could not render the invitation. Revoke it under Manage administrators.'; return 1; }
}

manage_administrators() {
    local accounts selected
    accounts=$(installed_admin_command --mode=list-admins) || return 1
    jq -r '.[] | "\(.id)  \(.username)  \(.status)"' <<<"$accounts" || return 1
    printf '\nAccount or invitation ID to revoke [leave blank to return]: '
    IFS= read -r -u 3 selected || return 1
    [[ -n $selected ]] || return 0
    [[ $selected =~ ^-?[1-9][0-9]{0,17}$ ]] || { error 'Enter an ID from the list.'; return 1; }
    jq -e --argjson id "$selected" 'any(.[]; .id == $id)' <<<"$accounts" >/dev/null ||
        { error 'That account or invitation is no longer in the list.'; return 1; }
    confirm 'Revoke this administrator or pending invitation and its Nexora sessions?' || return 0
    installed_admin_command --mode=remove-admin --account-id "$selected" || return 1
    printf 'Access revoked.\n'
}
