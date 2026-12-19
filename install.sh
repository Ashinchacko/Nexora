#!/usr/bin/env bash
# Turn off tracing and verbose input before reading any credentials.
set +x
set +v
set -euo pipefail

readonly INSTALLER_URL='https://pkgs.netbird.io/install.sh'
readonly API_URL='https://api.netbird.io/api'
readonly API_GUIDE='https://docs.netbird.io/manage/public-api'
readonly DEVICE_GUIDE='https://docs.netbird.io/get-started/install'
readonly CREDENTIAL_DIR='/etc/nexora/credentials'
readonly CREDENTIAL_FILE='netbird-api-token'

work_dir=''
nb_status=''
management_result='Skipped'
expiration_result='Not read'

heading() {
    printf '\n%s\n' "$1"
}

error() {
    printf 'Error: %s\n' "$1" >&2
    return 1
}

confirm() {
    local answer
    printf '%s [y/N] ' "$1"
    IFS= read -r -u 3 answer || return 1
    [[ ${answer,,} == y || ${answer,,} == yes ]]
}

clear_netbird_overrides() {
    local name
    # CLI environment flags could otherwise enroll with an inherited setup key
    # or change features such as NetBird SSH during an interactive run.
    for name in "${!NB_@}" "${!WT_@}"; do
        unset "$name"
    done
}

as_root() {
    if (( EUID == 0 )); then
        "$@"
    else
        sudo -- "$@"
    fi
}

arch_linux() {
    local line
    while IFS= read -r line || [[ -n $line ]]; do
        case "$line" in
            ID=arch|ID=\"arch\"|ID=\'arch\'|ID=archarm|ID=\"archarm\"|ID=\'archarm\'|ID=archlinux32|ID=\"archlinux32\"|ID=\'archlinux32\') return 0 ;;
            ID=*) return 1 ;;
        esac
    done < "$1"
    return 1
}

verify_dependencies() {
    local tool
    for tool in curl jq; do
        if ! command -v "$tool" >/dev/null; then
            error "$tool is required. Install the missing package with pacman and rerun."
            return 1
        fi
    done
}

verify_system() {
    local architecture
    if [[ ! -r /etc/os-release ]] || ! arch_linux /etc/os-release; then
        error 'This installer supports Arch Linux.'
        return 1
    fi
    architecture=$(uname -m) || return 1
    printf 'Arch Linux (%s)\n' "$architecture"

    verify_dependencies || return 1
    if ! command -v netbird >/dev/null; then
        case "$architecture" in
            x86_64|amd64|i?86|x86|aarch64|arm64) ;;
            *)
                error "The official NetBird Linux installer does not support $architecture."
                return 1
                ;;
        esac
        if [[ ! -d /run/systemd/system ]] || ! command -v systemctl >/dev/null; then
            error 'A booted systemd host is required for the native NetBird service.'
            return 1
        fi
        printf 'NetBird will be installed as a native systemd service.\n'
    else
        printf 'NetBird is already installed. Its existing configuration will be reused.\n'
    fi

    if (( EUID != 0 )); then
        if ! command -v sudo >/dev/null || ! sudo -v; then
            error 'Administrator privileges are required. Run from an account with sudo access or as root.'
            return 1
        fi
    fi
}

cleanup() {
    if [[ -n $work_dir ]]; then
        rm -rf -- "$work_dir"
    fi
}

install_netbird() {
    local download=/dev/null
    if ! command -v netbird >/dev/null; then
        download="$work_dir/netbird-install.sh"
    fi

    if ! curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --connect-timeout 10 --max-time 45 --max-filesize 1048576 --output "$download" "$INSTALLER_URL"; then
        error 'Could not reach the official NetBird download service over HTTPS.'
        return 1
    fi
    printf 'Internet access to the NetBird download service verified.\n'
    if [[ $download == /dev/null ]]; then
        return 0
    fi

    if [[ ! -s $download ]] || ! sh -n "$download"; then
        error 'The downloaded NetBird installer is empty or invalid.'
        return 1
    fi
    printf 'Running the official NetBird installer. It may request sudo access.\n'
    if ! USE_BIN_INSTALL=true SKIP_UI_APP=true UPDATE_NETBIRD=false sh "$download" <&3; then
        error 'NetBird installation failed. Review the official installer output before rerunning.'
        return 1
    fi
    hash -r
    if ! command -v netbird >/dev/null; then
        error 'NetBird was not found on PATH after installation.'
        return 1
    fi
}

read_status() {
    local response
    nb_status=''
    response=$(as_root netbird status --json) || return 1
    nb_status=$(jq -cse '
        def text: if type == "string" and (test("[[:cntrl:]]") | not) then . else "" end;
        def ipv4:
            text | (split("/")[0] // "")
            | if (split(".") |
                length == 4 and all(.[]; test("^[0-9]{1,3}$") and (tonumber <= 255)))
              then . else "" end;
        select(length == 1) | .[0] |
        if type == "object" and (.daemonStatus | type == "string" and length > 0) then
            {
                daemon: (.daemonStatus | text),
                management: (.management.connected == true),
                signal: (.signal.connected == true),
                management_url: (.management.url | text),
                ip: (.netbirdIp | ipv4),
                fqdn: (.fqdn | text),
                expiration: (.sessionExpiresAt | text)
            }
        else empty end
    ' <<< "$response" 2>/dev/null)
}

is_connected() {
    jq -e '
        .daemon == "Connected" and .management and .signal and .ip != "" and .ip != "0.0.0.0"
    ' <<< "$nb_status" >/dev/null
}

wait_for_connection() {
    local attempt
    for ((attempt = 0; attempt < 15; attempt++)); do
        if read_status && is_connected; then
            return 0
        fi
        sleep 2
    done
    error 'NetBird has not reported a connected daemon, management and signal with an assigned IP.'
}

recover_daemon() {
    local load_state service_command binary attempt
    if ! command -v systemctl >/dev/null || [[ ! -d /run/systemd/system ]]; then
        error 'NetBird status is unavailable and its native systemd service could not be inspected.'
        return 1
    fi
    if ! load_state=$(as_root systemctl show --property=LoadState --value netbird.service 2>/dev/null) &&
        [[ $load_state != not-found ]]; then
        error 'Could not read the native NetBird service state.'
        return 1
    fi
    case "$load_state" in
        not-found)
            confirm 'Register and start the native service for the installed NetBird CLI?' || return 1
            if ! as_root netbird service install || ! as_root netbird service start; then
                error 'Could not register and start the native NetBird service.'
                return 1
            fi
            ;;
        loaded)
            binary=$(command -v netbird)
            service_command=$(as_root systemctl show --property=ExecStart --value netbird.service) || return 1
            if [[ $service_command != "{ path=$binary ;"* ]] ||
                as_root systemctl is-active --quiet netbird.service; then
                error 'NetBird status is unavailable. Inspect its daemon before changing the service.'
                return 1
            fi
            confirm 'Start the existing native NetBird service?' || return 1
            as_root systemctl start netbird.service || { error 'Could not start the NetBird service.'; return 1; }
            ;;
        *)
            error 'NetBird status is unavailable and its service cannot be started in its current state.'
            return 1
            ;;
    esac

    for ((attempt = 0; attempt < 5; attempt++)); do
        if read_status 2>/dev/null; then
            return 0
        fi
        sleep 1
    done
    error 'The NetBird daemon did not report its status after startup.'
}

authenticate_netbird() {
    local state
    if ! read_status; then
        recover_daemon || return 1
    fi
    if is_connected; then
        printf 'The existing NetBird connection is active.\n'
        return 0
    fi

    state=$(jq -r '.daemon' <<< "$nb_status") || return 1
    case "$state" in
        Connected|Connecting)
            printf 'Waiting for the existing NetBird connection.\n'
            ;;
        Idle|Disconnected|NeedsLogin|LoginFailed|SessionExpired)
            printf '%s\n' 'Ctrl+click the authentication link displayed in your terminal to open it in your browser. If your terminal does not support this, copy and paste the link into your browser.'
            if (( EUID != 0 )) && ! netbird status --json >/dev/null 2>"$work_dir/daemon-access.err" &&
                grep -Eqi 'permission denied|operation not permitted|must (be|run as) root|unprivileged|requires (root|administrator)' "$work_dir/daemon-access.err"; then
                printf 'This NetBird daemon requires elevated access.\n'
                as_root netbird up <&3 || { error 'NetBird sign-in did not complete.'; return 1; }
            else
                netbird up <&3 || { error 'NetBird sign-in did not complete.'; return 1; }
            fi
            ;;
        *)
            error 'NetBird returned an unrecognized daemon state. Check its status before changing the connection.'
            return 1
            ;;
    esac
    wait_for_connection
}

management_instructions() {
    heading 'NetBird Management API'
    printf '%s\n' \
        'A future Nexora version will manage permissions, groups, devices, and service access from Android.' \
        '1. Open https://app.netbird.io.' \
        '2. In Users → Service Users, create a dedicated service user named Nexora.' \
        '3. Select the Admin role for the intended management operations.' \
        '4. Open Access Tokens, generate a token, choose its expiration date, and copy it.' \
        "Official guide $API_GUIDE" \
        'This token is a powerful management credential. A device enrollment setup key serves a different purpose.' \
        'Future Nexora versions will provide expiration notices and secure token replacement in the app.'
}

api_request() {
    local method=$1 endpoint=$2 code
    local -a payload=()
    if [[ $method == PUT ]]; then
        payload=(--header 'Content-Type: application/json' --data-binary "@$work_dir/peer-update.json")
    fi
    # Disable curl configuration and keep the only credential-bearing header on stdin.
    if ! code=$(printf 'Authorization: Token %s\n' "$api_token" |
        curl -q --silent --proto '=https' --connect-timeout 10 --max-time 30 --max-filesize 16777216 \
            --request "$method" --header @- --header 'Accept: application/json' \
            "${payload[@]}" --output "$work_dir/api.json" --write-out '%{http_code}' "$API_URL$endpoint"); then
        error "The NetBird API request failed over HTTPS ($method $endpoint)."
        return 1
    fi

    case "$code" in
        2[0-9][0-9]) return 0 ;;
        401) error 'NetBird rejected the token. It may be invalid, expired, or revoked.' ;;
        403) error 'The token lacks permission for this NetBird request.' ;;
        404) error 'NetBird could not find the requested resource in this account.' ;;
        429) error 'NetBird rate limited the request. Try again later.' ;;
        5[0-9][0-9]) error "NetBird returned a service error (HTTP $code)." ;;
        *) error "NetBird rejected the request (HTTP $code)." ;;
    esac
}

find_server_peer() {
    local ip=$1 fqdn=$2
    api_request GET /peers || return 1
    if ! peer_id=$(jq -ers --arg ip "$ip" --arg fqdn "$fqdn" '
        def dns: ascii_downcase | rtrimstr(".");
        select(length == 1) | .[0] |
        if type != "array" or any(.[]; type != "object") then empty
        else
            map(select(.ip == $ip))
            | select(length == 1) | first
            | select((.dns_label | type) == "string" and (.dns_label | dns) == ($fqdn | dns))
            | .id | select(type == "string" and test("^[A-Za-z0-9_-]{1,128}\\z"))
        end
    ' "$work_dir/api.json" 2>/dev/null); then
        error 'Expected exactly one NetBird peer with this IP and matching FQDN.'
        return 1
    fi
}

read_peer_settings() {
    local ip=$1 fqdn=$2
    api_request GET "/peers/$peer_id" || return 1
    if ! peer_settings=$(jq -ces --arg id "$peer_id" --arg ip "$ip" --arg fqdn "$fqdn" '
        def dns: ascii_downcase | rtrimstr(".");
        select(length == 1) | .[0] |
        select(type == "object" and .id == $id and .ip == $ip
            and (.dns_label | type) == "string" and (.dns_label | dns) == ($fqdn | dns)
            and (.name | type == "string" and length > 0)
            and (.ssh_enabled | type) == "boolean"
            and (.login_expiration_enabled | type) == "boolean"
            and (.inactivity_expiration_enabled | type) == "boolean"
            and ((has("approval_required") | not) or (.approval_required | type) == "boolean"))
        | {name, ssh_enabled, login_expiration_enabled, inactivity_expiration_enabled}
          + (if has("approval_required") then {approval_required} else {} end)
    ' "$work_dir/api.json" 2>/dev/null); then
        error 'The peer identity or its settings could not be verified.'
        return 1
    fi
}

configure_expiration() {
    local ip=$1 fqdn=$2 management_url=$3 prior=$peer_settings payload put_ok=yes
    if [[ $(jq -r '.login_expiration_enabled' <<< "$prior") == false ]]; then
        expiration_result='Already disabled on this server'
        return 0
    fi

    expiration_result='Enabled on this server'
    printf 'Periodic NetBird login expiration is enabled and may interrupt remote management.\n'
    if ! confirm 'Disable periodic NetBird session expiration for this server only?'; then
        return 0
    fi

    if ! read_status || ! is_connected ||
        ! jq -e --arg ip "$ip" --arg fqdn "$fqdn" --arg url "$management_url" \
            '.ip == $ip and .fqdn == $fqdn and .management_url == $url' <<< "$nb_status" >/dev/null; then
        error 'The local NetBird identity changed. No peer update was sent.'
        return 1
    fi
    read_peer_settings "$ip" "$fqdn" || return 1
    if [[ $peer_settings != "$prior" ]]; then
        error 'The peer settings changed since confirmation. Review them and rerun.'
        return 1
    fi
    if ! payload=$(jq -ce '.login_expiration_enabled = false' <<< "$peer_settings") ||
        ! printf '%s\n' "$payload" > "$work_dir/peer-update.json"; then
        error 'Could not construct the peer update. No update was sent.'
        return 1
    fi

    expiration_result='Update not verified'
    if ! api_request PUT "/peers/$peer_id"; then
        put_ok=no
        printf 'Checking the current peer setting before any retry.\n'
    fi
    if read_peer_settings "$ip" "$fqdn" && [[ $peer_settings == "$payload" ]]; then
        if [[ $put_ok == yes ]]; then
            expiration_result='Disabled on this server and verified'
            return 0
        fi
        expiration_result='Disabled on readback. The update request reported an error'
    else
        error 'The peer update could not be verified. Inspect the peer before retrying.'
        return 1
    fi
    return 1
}

save_credential() {
    local writer
    writer=$(cat <<'BASH'
set -euo pipefail
umask 077
directory=$1
destination="$directory/$2"
parent=${directory%/*}
for path in "$parent" "$directory"; do
    if [[ ! -e $path && ! -L $path ]]; then
        mkdir -m 0700 -- "$path"
    fi
    [[ ! -L $path && -d $path && $(stat -c "%u:%g" -- "$path") == 0:0 ]] || exit 1
    mode=$(stat -c "%a" -- "$path")
    (( (8#$mode & 022) == 0 )) || exit 1
done
if [[ $(stat -c "%a" -- "$directory") != 700 ||
      -L $destination || ( -e $destination && ! -f $destination ) ]]; then
    exit 1
fi
temporary=$(mktemp "$directory/.netbird-token.XXXXXXXX")
trap 'rm -f -- "$temporary"' EXIT
trap 'exit 1' HUP INT TERM
cat > "$temporary"
[[ -s $temporary ]]
chmod 600 -- "$temporary"
mv -fT -- "$temporary" "$destination"
BASH
    )
    # Only the fixed file writer is elevated. The token arrives on stdin.
    printf '%s\n' "$api_token" | as_root bash -c "$writer" nexora-save-credential "$CREDENTIAL_DIR" "$CREDENTIAL_FILE"
}

configure_management() {
    local api_token='' ip fqdn management_url peer_id peer_settings
    export -n api_token
    management_instructions
    if ! confirm 'Configure the NetBird Cloud Management API?'; then
        return 0
    fi

    ip=$(jq -r '.ip' <<< "$nb_status") || return 1
    fqdn=$(jq -r '.fqdn' <<< "$nb_status") || return 1
    management_url=$(jq -r '.management_url' <<< "$nb_status") || return 1
    management_result='Not configured'
    if [[ -n $management_url && ! $management_url =~ ^https://api\.netbird\.io(:443)?/?$ ]]; then
        error 'Management API setup is available for NetBird Cloud. The current connection was preserved.'
        return 1
    fi
    if [[ -z $fqdn ]]; then
        error 'The connected daemon reported no FQDN. The Cloud peer cannot be verified.'
        return 1
    fi

    printf 'Management API token (hidden input, Enter to skip) '
    if ! IFS= read -r -s -u 3 api_token; then
        printf '\n'
        error 'Token entry was interrupted.'
        return 1
    fi
    printf '\n'
    if [[ -z $api_token ]]; then
        management_result='Skipped'
        return 0
    fi
    if [[ ! $api_token =~ ^[A-Za-z0-9_-]{1,1024}$ ]]; then
        error 'The token contains invalid characters. Paste the complete Access Tokens value.'
        return 1
    fi

    api_request GET /groups || return 1
    if ! jq -es 'length == 1 and (.[0] | type == "array" and all(.[]; type == "object"))' "$work_dir/api.json" >/dev/null 2>&1; then
        error 'The NetBird groups response was malformed.'
        return 1
    fi
    find_server_peer "$ip" "$fqdn" || return 1
    read_peer_settings "$ip" "$fqdn" || return 1
    management_result='Read access and server identity verified for this run'
    printf 'The token can read groups and the verified server peer. Write permissions have not been established.\n'

    if confirm 'Save this token as a root-only Nexora credential?'; then
        if ! save_credential; then
            error "Could not save the credential in $CREDENTIAL_DIR. Check the directory ownership and permissions."
            return 1
        fi
        management_result='Validated credential saved for the future Go service'
    fi
    configure_expiration "$ip" "$fqdn" "$management_url"
}

show_summary() {
    local ip='' fqdn='' expires=''
    heading 'NetBird setup'
    if [[ -n $nb_status ]]; then
        ip=$(jq -r '.ip' <<< "$nb_status")
        fqdn=$(jq -r '.fqdn' <<< "$nb_status")
        expires=$(jq -r '.expiration' <<< "$nb_status")
        jq -r '
            "Daemon: \(.daemon)\nManagement: \(if .management then "Connected" else "Disconnected" end)\nSignal: \(if .signal then "Connected" else "Disconnected" end)"
        ' <<< "$nb_status"
    else
        printf 'Daemon, management, and signal status unavailable.\n'
    fi
    printf 'Server IP: %s\nServer FQDN: %s\n' "${ip:-Unavailable}" "${fqdn:-Unavailable}"
    if [[ -n $expires && $expires != 0001-01-01T00:00:00Z ]]; then
        printf 'Session expiration reported by the daemon: %s\n' "$expires"
    fi
    printf 'Management API: %s\nPeriodic login expiration: %s\n' "$management_result" "$expiration_result"
    printf 'Add Android phones, PCs, laptops, or other supported devices to your NetBird network.\n%s\n' "$DEVICE_GUIDE"
    if [[ -n $ip ]]; then
        printf 'An authorized NetBird peer can use ssh username@%s if SSH is already configured and policy allows TCP port 22.\n' "$ip"
    fi
}

main() {
    local result=0
    case "${1:-}" in
        -h|--help)
            printf 'Usage: bash install.sh\nInteractive stage 1 setup for Arch Linux. Set NEXORA_SSH_DOC_URL to supply the SSH guide link.\n'
            return 0
            ;;
        '') ;;
        *) error 'Unknown argument. Run bash install.sh --help.'; return 1 ;;
    esac

    if ! { exec 3<>/dev/tty; } 2>/dev/null; then
        error 'An interactive terminal is required. Allocate a terminal when connecting over SSH.'
        return 1
    fi
    heading 'NEXORA'
    printf '%s\n' 'Server setup · Stage 1' \
        'Nexora is a home server manager. This wizard verifies Arch Linux, connects NetBird, and offers optional Cloud API and server session setup.' \
        "Run this over SSH from a PC on the server's local network so you can open the NetBird sign-in link in its browser." \
        'A local terminal also works. SSH settings stay under your control.' \
        "Nexora SSH guide: ${NEXORA_SSH_DOC_URL:-[link pending]}"
    if ! confirm 'Start Nexora server setup?'; then
        printf 'Setup cancelled.\n'
        return 0
    fi

    clear_netbird_overrides
    heading 'System verification'
    verify_system || return 1
    umask 077
    work_dir=$(mktemp -d /tmp/nexora-install.XXXXXXXX) || return 1
    trap cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP

    heading 'NetBird'
    install_netbird || return 1
    authenticate_netbird || return 1
    configure_management || result=1
    if ! read_status || ! is_connected; then
        error 'The final NetBird connection could not be verified.' || result=1
    fi
    show_summary
    return "$result"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    main "$@"
fi
