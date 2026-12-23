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
# shellcheck source=deploy/installer.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/deploy/installer.sh"

work_dir=''
nb_status=''
management_result='Skipped'
expiration_result='Not read'
pairing_ssh=''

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

ensure_arch_packages() {
    local tool
    local -a missing=()
    while (( $# )); do
        tool=$1
        if ! command -v "$tool" >/dev/null && [[ " ${missing[*]} " != *" $2 "* ]]; then
            missing+=("$2")
        fi
        shift 2
    done
    if (( ${#missing[@]} )); then
        printf 'Required Arch packages: %s\n' "${missing[*]}"
        command -v pacman >/dev/null || { error 'pacman is required.'; return 1; }
        if ! as_root pacman -S --needed "${missing[@]}" <&3; then
            printf 'The cached package transaction failed. Refreshing Arch package lists requires a full system upgrade.\n'
            confirm 'Run a full Arch upgrade and install the missing packages?' || return 1
            as_root pacman -Syu --needed --noprogressbar "${missing[@]}" <&3 ||
                { error 'Complete the Arch package upgrade before retrying setup.'; return 1; }
        fi
        log_step "Installed requested packages: ${missing[*]}"
        hash -r
    fi
}

verify_dependencies() {
    local tool
    for tool in curl jq flock; do
        if ! command -v "$tool" >/dev/null; then
            error "$tool is still unavailable after package verification."
            return 1
        fi
    done
}

verify_tls_dependencies() {
    local tool
    local -a missing=()
    for tool in openssl qrencode; do
        if ! command -v "$tool" >/dev/null; then
            missing+=("$tool")
        fi
    done
    if (("${#missing[@]}" == 0)); then
        return 0
    fi
    if ! command -v pacman >/dev/null; then
        error "Required packages are missing: ${missing[*]}. Install them and rerun."
        return 1
    fi

    printf 'Required Arch packages: %s\n' "${missing[*]}"
    if ! confirm 'Install these packages with pacman -S --needed?'; then
        error 'OpenSSL and qrencode are required to continue.'
        return 1
    fi
    if ! as_root pacman -S --needed "${missing[@]}" <&3; then
        error 'Could not install the required packages. Check pacman and the current Arch package state.'
        return 1
    fi
    hash -r
    for tool in "${missing[@]}"; do
        if ! command -v "$tool" >/dev/null; then
            error "$tool is unavailable after installation."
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

    if (( EUID != 0 )); then
        if ! command -v sudo >/dev/null || ! sudo -v; then
            error 'Administrator privileges are required. Run from an account with sudo access or as root.'
            return 1
        fi
    fi
    ensure_arch_packages flock util-linux jq jq curl curl || return 1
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
}

cleanup() {
    if [[ -n $work_dir ]]; then
        rm -rf -- "$work_dir"
    fi
}

install_netbird() {
    local download="$work_dir/netbird-install.sh"
    command -v netbird >/dev/null && return 0

    if ! curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --connect-timeout 10 --max-time 45 --max-filesize 1048576 --output "$download" "$INSTALLER_URL"; then
        error 'Could not reach the official NetBird download service over HTTPS.'
        return 1
    fi
    printf 'Internet access to the NetBird download service verified.\n'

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

# This worker runs as root with fixed production paths. Tests supply owned
# temporary directories. Its stdout contains only public certificate metadata.
prepare_tls_material() (
    set -euo pipefail
    umask 077
    export LC_ALL=C
    local ip=$1 fqdn=$2 tls_dir=$3 pki_dir=$4
    local ca_cert="$tls_dir/ca.crt" ca_key="$pki_dir/ca.key" serial="$pki_dir/ca.srl"
    local leaf_cert="$tls_dir/server.crt" leaf_key="$tls_dir/server.key"
    local tls_stage='' pki_stage='' ca_state=Reused new_leaf=no new_key=no
    local path mode group lock_fd dates_ca dates_leaf fingerprint san common_name

    tls_fail() {
        printf 'Error: %s\n' "$1" >&2
        exit 1
    }

    key_matches_cert() {
        local certificate_public key_public
        certificate_public=$(openssl x509 -in "$1" -noout -pubkey) &&
            key_public=$(openssl pkey -in "$2" -passin pass: -pubout) &&
            [[ -n $certificate_public && $certificate_public == "$key_public" ]]
    }

    group=$(id -g) || tls_fail 'Could not determine TLS file ownership.'
    for path in "${tls_dir%/*}" "$tls_dir" "${pki_dir%/*}" "$pki_dir"; do
        if [[ ! -e $path && ! -L $path ]]; then
            mkdir -m 0700 -- "$path" || tls_fail "Could not create $path."
        fi
        [[ ! -L $path && -d $path && $(stat -c '%u:%g' -- "$path") == "$EUID:$group" ]] ||
            tls_fail "Unexpected directory or ownership at $path."
        mode=$(stat -c '%a' -- "$path") || tls_fail "Could not read permissions at $path."
        (( (8#$mode & 022) == 0 )) || tls_fail "Group or other users can write to $path."
    done

    exec {lock_fd}< "$pki_dir" || tls_fail 'Could not open the PKI directory lock.'
    flock -n "$lock_fd" || tls_fail 'Another Nexora certificate setup is in progress.'

    for path in "$ca_cert" "$ca_key" "$serial" "$leaf_cert" "$leaf_key"; do
        [[ -e $path || -L $path ]] || continue
        [[ ! -L $path && -f $path && $(stat -c '%u:%g' -- "$path") == "$EUID:$group" ]] ||
            tls_fail "Unexpected file or ownership at $path."
        mode=$(stat -c '%a' -- "$path") || tls_fail "Could not read permissions at $path."
        (( (8#$mode & 022) == 0 )) || tls_fail "Group or other users can write to $path."
        case "$path" in
            *.key) [[ $mode == 600 ]] || tls_fail "Private key $path must have mode 600." ;;
        esac
    done

    trap '[[ -z $tls_stage ]] || rm -rf -- "$tls_stage"; [[ -z $pki_stage ]] || rm -rf -- "$pki_stage"' EXIT
    trap 'exit 1' HUP INT TERM

    if [[ ! -e $ca_cert && ! -e $ca_key ]]; then
        [[ ! -e $leaf_cert && ! -e $leaf_key && ! -e $serial ]] ||
            tls_fail 'The existing TLS files have no CA pair. Restore the original CA certificate and key.'
        pki_stage=$(mktemp -d "$pki_dir/.nexora-pki.XXXXXXXX") ||
            tls_fail 'Could not stage the local CA.'
        ca_key="$pki_stage/ca.key"
        ca_cert="$pki_stage/ca.crt"
        openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$ca_key" ||
            tls_fail 'Could not generate the local CA key.'
        openssl req -new -x509 -key "$ca_key" -sha256 -days 1825 -out "$ca_cert" \
            -subj '/CN=Nexora Local CA' \
            -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' \
            -addext 'keyUsage=critical,keyCertSign,cRLSign' ||
            tls_fail 'Could not generate the local CA certificate.'
        ca_state=Generated
    fi

    [[ -f $ca_cert && -f $ca_key ]] ||
        tls_fail 'The local CA is incomplete. Restore the original certificate and key.'
    [[ $(grep -c '^-----BEGIN CERTIFICATE-----$' "$ca_cert") == 1 ]] ||
        tls_fail 'The local CA file must contain a single PEM certificate.'
    san=$(openssl x509 -in "$ca_cert" -noout -ext basicConstraints) ||
        tls_fail 'Could not read the local CA certificate.'
    if [[ $san != *CA:TRUE* ]] || ! key_matches_cert "$ca_cert" "$ca_key" ||
        ! openssl verify -no-CApath -no-CAstore -check_ss_sig -CAfile "$ca_cert" "$ca_cert" >/dev/null; then
        tls_fail 'The local CA certificate or signing key failed validation. Restore the original CA files.'
    fi

    if [[ ! -e $leaf_cert ]]; then
        tls_stage=$(mktemp -d "$tls_dir/.nexora-tls.XXXXXXXX") ||
            tls_fail 'Could not stage the server certificate.'
        if [[ -z $pki_stage ]]; then
            pki_stage=$(mktemp -d "$pki_dir/.nexora-pki.XXXXXXXX") ||
                tls_fail 'Could not stage the CA serial.'
        fi
        if [[ -e $serial ]]; then
            cp -- "$serial" "$pki_stage/ca.srl" || tls_fail 'Could not stage the CA serial.'
        fi
        if [[ ! -e $leaf_key ]]; then
            leaf_key="$tls_stage/server.key"
            openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$leaf_key" ||
                tls_fail 'Could not generate the server key.'
            new_key=yes
        fi
        # OpenSSL limits CN to 64 characters. The complete DNS identity stays in the SAN.
        common_name=$ip
        if [[ -n $fqdn ]] && ((${#fqdn} <= 64)); then
            common_name=$fqdn
        fi
        openssl req -new -key "$leaf_key" -passin pass: -out "$pki_stage/server.csr" \
            -subj "/CN=$common_name" || tls_fail 'Could not generate the server certificate request.'
        san="IP:$ip"
        if [[ -n $fqdn ]]; then
            san+=",DNS:$fqdn"
        fi
        printf '%s\n' \
            'basicConstraints=critical,CA:FALSE' \
            'keyUsage=critical,digitalSignature' \
            'extendedKeyUsage=serverAuth' \
            "subjectAltName=$san" \
            'subjectKeyIdentifier=hash' \
            'authorityKeyIdentifier=keyid,issuer' > "$pki_stage/server.ext" ||
            tls_fail 'Could not stage the server extensions.'
        leaf_cert="$tls_stage/server.crt"
        openssl x509 -req -in "$pki_stage/server.csr" -CA "$ca_cert" -CAkey "$ca_key" -passin pass: \
            -CAserial "$pki_stage/ca.srl" -CAcreateserial -out "$leaf_cert" -days 90 \
            -sha256 -extfile "$pki_stage/server.ext" || tls_fail 'Could not sign the server certificate.'
        new_leaf=yes
    fi

    [[ -f $leaf_key ]] || tls_fail 'The server certificate has no matching key. Restore the original server key.'
    if ! key_matches_cert "$leaf_cert" "$leaf_key" ||
        ! openssl verify -no-CApath -no-CAstore -CAfile "$ca_cert" -purpose sslserver \
            -verify_ip "$ip" "$leaf_cert" >/dev/null; then
        tls_fail 'The server certificate failed key, chain, validity, purpose, or IP verification.'
    fi
    if [[ -n $fqdn ]]; then
        san=$(openssl x509 -in "$leaf_cert" -noout -ext subjectAltName) ||
            tls_fail 'Could not read the server certificate SAN.'
        # Require a DNS SAN even when OpenSSL could match the common name.
        if ! grep -Eiq "(^|,)[[:blank:]]*DNS:${fqdn//./\\.}([[:blank:]]*,|[[:blank:]]*$)" <<< "$san" ||
            ! openssl verify -no-CApath -no-CAstore -CAfile "$ca_cert" -purpose sslserver \
                -verify_hostname "$fqdn" "$leaf_cert" >/dev/null; then
            tls_fail 'The server certificate failed FQDN verification.'
        fi
    fi

    dates_ca=$(openssl x509 -in "$ca_cert" -noout -dates) || tls_fail 'Could not read the CA expiration.'
    dates_leaf=$(openssl x509 -in "$leaf_cert" -noout -dates) ||
        tls_fail 'Could not read the server certificate expiration.'
    fingerprint=$(openssl x509 -in "$ca_cert" -noout -fingerprint -sha256) ||
        tls_fail 'Could not read the local CA fingerprint.'
    fingerprint=${fingerprint#*=}
    fingerprint=${fingerprint//:/}
    fingerprint=${fingerprint^^}
    [[ $fingerprint =~ ^[0-9A-F]{64}$ ]] || tls_fail 'Unexpected SHA-256 CA fingerprint format.'
    [[ $dates_ca == *notAfter=* && $dates_leaf == *notAfter=* ]] ||
        tls_fail 'Certificate expiration dates are unavailable.'

    # Publish only validated material, with each rename on its destination filesystem.
    if [[ $ca_state == Generated ]]; then
        if ! install -m 644 -- "$ca_cert" "$tls_stage/ca.crt" ||
            ! chmod 600 -- "$ca_key" || ! mv -T -- "$ca_key" "$pki_dir/ca.key" ||
            ! mv -T -- "$tls_stage/ca.crt" "$tls_dir/ca.crt"; then
            tls_fail 'Could not publish the local CA.'
        fi
    fi
    if [[ $new_leaf == yes ]]; then
        if ! chmod 600 -- "$pki_stage/ca.srl" || ! mv -T -- "$pki_stage/ca.srl" "$serial"; then
            tls_fail 'Could not publish the CA serial.'
        fi
        if [[ $new_key == yes ]] &&
            { ! chmod 600 -- "$leaf_key" || ! mv -T -- "$leaf_key" "$tls_dir/server.key"; }; then
            tls_fail 'Could not publish the server key.'
        fi
        if ! chmod 644 -- "$leaf_cert" || ! mv -T -- "$leaf_cert" "$tls_dir/server.crt"; then
            tls_fail 'Could not publish the server certificate.'
        fi
    fi
    printf '%s\t%s\t%s\t%s\n' "$ca_state" "${dates_ca##*notAfter=}" "${dates_leaf##*notAfter=}" "$fingerprint"
)

print_pairing_details() {
    local ip=$1 fingerprint=$2
    printf 'Server HTTPS address: https://%s:8443\nCA fingerprint: SHA256:%s\n' "$ip" "$fingerprint"
    if [[ -n $pairing_ssh ]]; then
        jq -r '"SSH login: \(.username) on TCP \(.port)\nSSH host fingerprint: \(.host_key_fingerprint)"' <<< "$pairing_ssh"
    fi
}

show_pairing() {
    local ip=$1 fingerprint=$2 address payload format qr
    address="https://$ip:8443"
    if [[ ${3:-} != compact ]]; then print_pairing_details "$ip" "$fingerprint" || return 1; fi
    printf -v payload '{"version":1,"address":"%s","ca_fingerprint":"SHA256:%s"}' "$address" "$fingerprint"
    if [[ -n $pairing_ssh ]]; then
        payload=$(jq -ce --argjson ssh "$pairing_ssh" '. + {ssh: $ssh}' <<< "$payload") || return 1
    fi
    format=ANSIUTF8
    if [[ ${NEXORA_QR_FORMAT:-} == UTF8 || ${TERM:-} == dumb || -n ${NO_COLOR:-} ]]; then
        format=UTF8
    fi
    if ! qr=$(printf '%s' "$payload" | qrencode -t "$format" -m 4) || [[ -z $qr ]]; then
        if [[ $format == UTF8 ]] || ! qr=$(printf '%s' "$payload" | qrencode -t UTF8 -m 4) || [[ -z $qr ]]; then
            print_pairing_details "$ip" "$fingerprint"
            error 'Could not render the pairing QR. Use the manual pairing details.'
            return 1
        fi
    fi
    printf '\n%s\n' "$qr"
}

setup_tls() {
    local ip fqdn label writer metadata ca_state ca_expiry server_expiry fingerprint
    ip=$(jq -er '.ip | select(split(".") | length == 4 and
        all(.[]; test("^[0-9]{1,3}$") and (tonumber <= 255)))' <<< "$nb_status") ||
        { error 'NetBird did not report a valid IPv4 address for TLS.'; return 1; }
    fqdn=$(jq -er '.fqdn' <<< "$nb_status") || return 1
    if [[ -n $fqdn ]]; then
        fqdn=${fqdn%.}
        label='[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?'
        if ((${#fqdn} > 253)) || [[ ! $fqdn =~ ^($label\.)+$label$ ]]; then
            error 'NetBird reported an invalid FQDN for TLS.'
            return 1
        fi
    fi

    heading 'TLS and pairing'
    writer=$(declare -f prepare_tls_material) || return 1
    writer+=$'\nprepare_tls_material "$@"'
    metadata=$(as_root bash -c "$writer" nexora-tls "$ip" "$fqdn" /etc/nexora/tls /var/lib/nexora/pki) ||
        return 1
    if ! IFS=$'\t' read -r ca_state ca_expiry server_expiry fingerprint <<< "$metadata" ||
        [[ ( $ca_state != Generated && $ca_state != Reused ) || -z $ca_expiry ||
           -z $server_expiry || ! $fingerprint =~ ^[0-9A-F]{64}$ ]]; then
        error 'Could not read verified certificate metadata.'
        return 1
    fi
    if [[ -n $installer_log ]]; then
        log_step "TLS verified; CA $ca_state; CA expiry $ca_expiry; leaf expiry $server_expiry"
    else
        printf 'Local CA: %s\nCA expiration: %s\nServer certificate: server.crt: OK\nServer expiration: %s\n' \
            "$ca_state" "$ca_expiry" "$server_expiry"
    fi
    pairing_ip=$ip
    pairing_fingerprint=$fingerprint
    if [[ ${1:-} != defer-qr ]]; then
        show_pairing "$ip" "$fingerprint"
    fi
}

find_backend_network() {
    local links units unit load sub rest pid process binary
    local -a matching=()
    links=$(ip -j -4 address show up) || return 1
    backend_interface=$(jq -er --arg address "$pairing_ip" '
        [ .[] | select(.ifname != "lo" and any(.addr_info[]?; .local == $address)) | .ifname ]
        | select(length == 1) | .[0] | select(test("^[A-Za-z0-9_.-]{1,15}$"))' <<< "$links") ||
        { error 'The NetBird address does not map to one active kernel network interface.'; return 1; }

    binary=$(readlink -f "$(command -v netbird)") || return 1
    units=$(systemctl list-units --type=service --state=running --no-legend --plain --no-pager) || return 1
    while read -r unit load sub rest; do
        [[ -n $load && -n $sub && -n $rest && $unit =~ ^[A-Za-z0-9_.@-]+\.service$ ]] || continue
        pid=$(systemctl show --property=MainPID --value "$unit") || continue
        [[ $pid =~ ^[1-9][0-9]*$ ]] || continue
        process=$(as_root readlink -f "/proc/$pid/exe" 2>/dev/null) || continue
        if [[ $process == "$binary" ]]; then matching+=("$unit"); fi
    done <<< "$units"
    if (( ${#matching[@]} != 1 )); then
        error 'Could not identify exactly one running native NetBird systemd service.'
        return 1
    fi
    backend_netbird_unit=${matching[0]}
}

deploy_backend() {
    local source_dir bundle go_binary builder build_path rules
    heading 'Go HTTPS service'
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd) || return 1
    if [[ ! -f $source_dir/server/go.mod || ! -f $source_dir/deploy/install-backend.sh ]]; then
        error 'Run install.sh from a complete Nexora repository checkout.'
        return 1
    fi
    go_binary=$(command -v go) || return 1
    find_backend_network || return 1
    bundle="$work_dir/backend"
    mkdir -m 0700 "$bundle" || return 1
    build_path="$bundle/nexora-server"
    printf 'Building the Nexora backend…\n'
    if (( EUID == 0 )); then
        builder=${SUDO_USER:-nobody}
        if [[ $builder == root ]]; then builder=nobody; fi
        [[ $(id -u "$builder") != 0 ]] || return 1
        mkdir -m 0700 "$work_dir/build" || return 1
        cp -R "$source_dir/server" "$work_dir/build/server" || return 1
        chmod 0711 "$work_dir" || return 1
        chown -R "$builder" "$work_dir/build" || return 1
        if ! (cd "$work_dir/build/server" && runuser -u "$builder" -- env \
            GOCACHE="$work_dir/build/cache" GOPATH="$work_dir/build/gopath" CGO_ENABLED=0 \
            "$go_binary" build -mod=readonly -trimpath -o "$work_dir/build/nexora-server" ./cmd/nexora) >"$work_dir/go-build" 2>&1; then
            log_build_failure "$work_dir/go-build"
            error 'Go compilation failed. Existing service files have been preserved.'
            return 1
        fi
        install -m 0700 "$work_dir/build/nexora-server" "$build_path" || return 1
    elif ! (cd "$source_dir/server" && CGO_ENABLED=0 "$go_binary" build -mod=readonly -trimpath -o "$build_path" ./cmd/nexora) >"$work_dir/go-build" 2>&1; then
        log_build_failure "$work_dir/go-build"
        error 'Go compilation failed. Existing service files have been preserved.'
        return 1
    fi
    cp "$source_dir/deploy/systemd/"nexora{,-firewall,-monitor}.service "$bundle/" || return 1

    if [[ $install_action == install ]] && confirm 'Allow paired administrators to request graceful restart and shutdown?'; then
        ensure_arch_packages pkcheck polkit busctl systemd || return 1
        cp "$source_dir/deploy/systemd/nexora-power.rules" "$bundle/" || return 1
    fi

    rules=$(as_root nft -j list ruleset) || { error 'Could not inspect the existing nftables firewall.'; return 1; }
    if command -v iptables-save >/dev/null; then
        as_root iptables-save > "$work_dir/iptables-before" ||
            { error 'Could not inspect the existing IPv4 iptables firewall.'; return 1; }
    fi
    log_step "Verified nftables inventory for NetBird interface $backend_interface"
    jq -e '.nftables | type == "array"' >/dev/null <<< "$rules" || return 1
    if [[ $install_action == install ]] || ! as_root test -f /etc/nexora/firewall.nft; then
        printf 'Nexora restricts its HTTPS port to NetBird and local checks. Keep a local console or LAN SSH session available.\n'
        if ! confirm 'Apply the Nexora firewall restriction?'; then
            error 'Firewall approval is required before starting the HTTPS service.'
            return 1
        fi
    fi
    if ! as_root bash "$source_dir/deploy/install-backend.sh" "$bundle" "$pairing_ip" "$backend_interface" "$backend_netbird_unit" "$server_name"; then
        log_step 'Backend activation failed. See the Nexora and monitoring service journals.'
        return 1
    fi
    if [[ $install_action == install ]] && confirm 'Install optional drive temperature and SMART monitoring?'; then
        if ! install_smart_collector "$source_dir" "$bundle" "$go_binary" "${builder:-}" ||
            ! ensure_arch_packages python3 python btrfs btrfs-progs ||
            ! as_root bash "$source_dir/deploy/drive-protection/install.sh"; then
            error 'Drive health setup did not complete. Nexora HTTPS remains available.'
        elif confirm 'Enable automatic protective shutdown for confirmed high-risk drive failures?'; then
            as_root /usr/bin/python3 -I -B /usr/local/libexec/nexora-drive-protection/drive-protection.py control enable ||
                error 'Drive Protection is monitoring, but automatic shutdown could not be enabled.'
        fi
    fi
}

install_smart_collector() {
    local source_dir=$1 bundle=$2 go_binary=$3 builder=$4
    local candidate="$bundle/nexora-smart"
    ensure_arch_packages smartctl smartmontools || return 1
    if (( EUID == 0 )); then
        (cd "$work_dir/build/server" && runuser -u "$builder" -- env \
            GOCACHE="$work_dir/build/cache" GOPATH="$work_dir/build/gopath" CGO_ENABLED=0 \
            "$go_binary" build -mod=readonly -trimpath -o "$work_dir/build/nexora-smart" ./cmd/nexora-smart) || return 1
        install -m 0700 "$work_dir/build/nexora-smart" "$candidate" || return 1
    else
        (cd "$source_dir/server" && CGO_ENABLED=0 "$go_binary" build -mod=readonly -trimpath \
            -o "$candidate" ./cmd/nexora-smart) || return 1
    fi
    as_root bash "$source_dir/deploy/hardware/install-smart.sh" "$candidate"
}

configure_storage() {
    local source_dir tool account
    local -a access_options=()
    heading 'Optional Btrfs storage'
    if ! confirm 'Inspect or configure a Btrfs storage pool at /Storage/main?'; then
        printf 'Storage skipped. Existing drives and mounts are unchanged.\n'
        return 0
    fi
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    [[ -f $source_dir/deploy/storage/stage.py ]] || { error 'Run from a complete Nexora checkout.'; return 1; }
    ensure_arch_packages python3 python mkfs.btrfs btrfs-progs btrfs btrfs-progs \
        lsblk util-linux findmnt util-linux blkid util-linux mount util-linux umount util-linux \
        wipefs util-linux swapon util-linux udevadm systemd systemctl systemd || return 1
    for tool in python3 mkfs.btrfs btrfs lsblk findmnt blkid mount umount wipefs swapon udevadm systemctl; do
        command -v "$tool" >/dev/null || { error "Storage requires $tool."; return 1; }
    done
    if [[ -n $pairing_ssh ]]; then
        account=$(jq -er '.username | select(type == "string" and length > 0)' <<< "$pairing_ssh") || return 1
        ensure_arch_packages getfacl acl setfacl acl || return 1
        access_options+=("$account")
    fi
    as_root /usr/bin/python3 -I -B "$source_dir/deploy/storage/stage.py" "${access_options[@]}" <&3 || return 1
}

configure_podman() {
    heading 'Optional Podman integration'
    if ! confirm 'Enable Nexora inventory and authorized management for Podman?'; then
        printf '%s\n' 'Podman setup skipped.'
        return 0
    fi

    local source_dir
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    [[ -f $source_dir/deploy/podman/install.sh ]] || { error 'Run from a complete Nexora checkout.'; return 1; }
    ensure_arch_packages podman podman || return 1
    as_root bash "$source_dir/deploy/podman/install.sh"
}

configure_storage_management() {
    local account
    [[ $root_is_btrfs == true && -n $pairing_ssh ]] || return 0
    confirm 'Enable Storage management for the paired account?' || return 0
    account=$(jq -er '.username' <<< "$pairing_ssh") || return 1
    ensure_arch_packages btrfs btrfs-progs python3 python runuser util-linux || return 1
    as_root bash "$installer_source/deploy/storage-provision/install.sh" "$account" <&3
}

configure_ssh_terminal() {
    local source_dir server choice
    local -a ssh_options=()
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    [[ -f $source_dir/deploy/ssh/nexora-setup ]] || { error 'Run from a complete Nexora checkout.'; return 1; }
    as_root install -o root -g root -m 0755 -T -- \
        "$source_dir/deploy/ssh/nexora-setup" /usr/local/bin/nexora-setup || return 1
    printf '\n========================================\n      NEXORA SSH TERMINAL SETUP\n========================================\n\n'
    printf '%s\n' 'Nexora includes a secure SSH terminal for managing your Arch Linux server.' \
        'Nexora Files uses the OpenSSH SFTP subsystem with the same device key.' \
        'SSH authentication uses device-generated public and private keys.' \
        'Password authentication is not required.'
    if ! confirm 'Would you like to configure SSH terminal and SFTP access now?'; then
        printf '%s\n' 'SSH setup skipped. Configure OpenSSH and SFTP and use sudo nexora-setup ssh-add-key later.'
        return 0
    fi
    if ! command -v sshd >/dev/null; then ssh_options+=(--fresh-openssh); fi
    if ! ensure_arch_packages python3 python sshd openssh ssh-keygen openssh ssh-keyscan openssh; then
        printf '%s\n' 'SSH dependencies could not be installed. Continuing with HTTPS pairing.' >&2
        return 0
    fi
    printf '%s\n' '1. Download Nexora for Android or install the APK built from this checkout.'
    if [[ -n ${NEXORA_ANDROID_DOWNLOAD_URL:-} ]]; then
        printf '   %s\n' "$NEXORA_ANDROID_DOWNLOAD_URL"
    else
        printf '%s\n' '   See android/README.md for instructions to build a local APK.'
    fi
    printf '%s\n' '2. Connect your Android phone to NetBird.' \
        '3. Open Nexora.' '4. Select SSH key setup.' '5. Press Generate SSH key.' \
        '6. Copy or share the generated public key.' '7. Paste the public key into this terminal.' \
        'Check that NetBird allows only the intended administrator peers to reach the SSH port.' \
        'Review overlapping NetBird policies and preserve existing PC access. This stage leaves those policies unchanged.'
    if ! confirm 'Have you verified the private NetBird SSH access policy?'; then
        return 0
    fi
    server=$(jq -er '.ip' <<< "$nb_status") || return 1
    if ! choice=$(as_root /usr/local/bin/nexora-setup ssh-add-key --netbird-address "$server" --pairing-json "${ssh_options[@]}" <&3); then
        printf '%s\n' 'SSH setup did not complete. Continue with HTTPS pairing and use sudo nexora-setup ssh-add-key after reviewing OpenSSH.' >&2
        return 0
    fi
    pairing_ssh=$choice
    if [[ -n $pairing_ssh ]]; then
        printf '%s\n' 'SSH terminal setup completed.'
    fi
}

configure_backup() {
    local source_dir
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    if ! as_root /usr/bin/bash "$source_dir/deploy/backup/install.sh" <&3; then
        printf '%s\n' 'System Backup setup did not complete. Nexora installation continues.' >&2
    fi
}

configure_backup_infrastructure() {
    local source_dir
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    if ! as_root /usr/bin/bash "$source_dir/deploy/backup/infra/install.sh" "$@" <&3; then
        printf '%s\n' 'Independent System Backup setup or startup was incomplete. Nexora installation continues.' >&2
    fi
}

enroll_backup_ssh() {
    [[ -n $pairing_ssh ]] || return 0
    local source_dir account
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    account=$(jq -er '.username | select(type == "string" and length > 0)' <<< "$pairing_ssh") || return 1
    if ! as_root /usr/bin/bash "$source_dir/deploy/backup/enroll.sh" "$account" <&3; then
        printf '%s\n' 'Interactive System Backup enrollment was incomplete. SSH and HTTPS setup continue.' >&2
    fi
}

configure_files_management() {
    local source_dir account
    [[ -n $pairing_ssh ]] || return 0
    if ! confirm 'Install same-user Files operations and resumable transfers?'; then
        return 0
    fi
    account=$(jq -er '.username | select(type == "string" and length > 0)' <<< "$pairing_ssh") || return 1
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    if ensure_arch_packages python3 python getfacl acl setfacl acl findmnt util-linux loginctl systemd systemd-run systemd &&
        as_root /usr/bin/bash "$source_dir/deploy/files-sftp/install.sh" "$account" --approved <&3; then
        return 0
    fi
    printf '%s\n' 'Files operation setup was incomplete. HTTPS and SSH setup continue.' >&2
}

configure_system_updates() {
    local source_dir account=''
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    if [[ -n $pairing_ssh ]]; then
        account=$(jq -er '.username | select(type == "string" and length > 0)' <<< "$pairing_ssh") || return 1
    else
        if ! confirm 'Configure System Updates for an existing paired SSH account?'; then
            return 0
        fi
        printf 'Paired Linux username: '
        IFS= read -r -u 3 account || return 1
    fi
    if ! as_root /usr/bin/bash "$source_dir/deploy/updates/install.sh" "$account" <&3; then
        printf '%s\n' 'System Updates setup was skipped or incomplete. HTTPS and SSH setup continue.' >&2
    fi
}

configure_certificates() {
    local source_dir owner=
    local -a owner_arg=()
    heading 'Optional application Certificate Manager'
    confirm 'Enable private HTTPS management for the rootless Podman account?' || return 0
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    if [[ -n $pairing_ssh ]]; then
        owner=$(jq -er '.username | select(type == "string" and length > 0)' <<< "$pairing_ssh") || return 1
        owner_arg=("$owner")
    fi
    ensure_arch_packages caddy caddy openssl openssl nft nftables jq jq podman podman python3 python || return 1
    as_root bash "$source_dir/deploy/certificates/install.sh" "${owner_arg[@]}" <&3
}

configure_discover() {
    local source_dir owner ip
    heading 'Optional Discover app deployment'
    if ! confirm 'Enable Immich deployment using rootless Podman Compose?'; then
        printf '%s\n' 'Discover deployment skipped.'
        return 0
    fi
    source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    [[ -f $source_dir/deploy/apps/install.sh ]] || { error 'Run from a complete Nexora checkout.'; return 1; }
    if [[ -n $pairing_ssh ]]; then
        owner=$(jq -er '.username | select(type == "string" and length > 0)' <<< "$pairing_ssh") || return 1
    else
        printf '%s' 'Existing paired rootless SSH username: '
        IFS= read -r -u 3 owner || return 1
    fi
    [[ $owner =~ ^[a-z_][a-z0-9_-]{0,31}$ && $owner != root && $owner != nexora ]] ||
        { error 'Discover requires a paired rootless SSH account.'; return 1; }
    ip=$(jq -er '.ip' <<< "$nb_status") || return 1
    ensure_arch_packages python3 python sshd openssh podman podman podman-compose podman-compose \
        /usr/lib/podman/aardvark-dns aardvark-dns systemd-run systemd findmnt util-linux newuidmap shadow || return 1
    if ! /usr/bin/python3 -I -c 'import yaml; from zoneinfo import ZoneInfo; ZoneInfo("Etc/UTC")' 2>/dev/null; then
        as_root pacman -S --needed python-yaml tzdata <&3 || return 1
    fi
    as_root /usr/bin/bash "$source_dir/deploy/apps/install.sh" "$owner" "$ip" <&3
}

refresh_discover() {
    local account
    if ! as_root test -e /etc/nexora-apps.json; then return 0; fi
    account=$(as_root jq -er '.owner | select(type == "string")' /etc/nexora-apps.json) || return 1
    [[ $account =~ ^[a-z_][a-z0-9_-]{0,31}$ && $account != root && $account != nexora ]] || return 1
    as_root /usr/bin/bash "$installer_source/deploy/apps/install.sh" "$account" "$pairing_ip" --refresh-only
}

main() {
    local optional_setup=false unit
    case "${1:-}" in
        -h|--help)
            printf 'Usage: bash install.sh\nInstall, update, repair, inspect or remove the Nexora backend on Arch Linux.\n'
            return 0
            ;;
        '') ;;
        *) error 'Unknown argument. Run bash install.sh --help.'; return 1 ;;
    esac
    if (( $# > 0 )); then error 'Unexpected installer arguments.'; return 1; fi

    if ! open_installer_terminal; then
        error 'An interactive terminal is required. Allocate a terminal when connecting over SSH.'
        return 1
    fi
    umask 077
    installer_source=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P) || return 1
    if (( EUID != 0 )) && ! sudo -v; then
        error 'Use a local account with sudo access.'
        return 1
    fi
    heading 'NEXORA'
    choose_install_action || return 1
    case "$install_action" in
        status) show_install_status; return ;;
        uninstall) uninstall_backend; return ;;
        exit) return 0 ;;
    esac
    open_installer_log || { error 'Could not create the private setup log.'; return 1; }
    work_dir=$(mktemp -d /tmp/nexora-install.XXXXXXXX) || return 1
    trap installer_exit EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP
    clear_netbird_overrides

    begin_stage '1. Checking your system'
    probe_host || return 1
    [[ -f $installer_source/server/go.mod && -f $installer_source/deploy/install-backend.sh ]] ||
        { error 'Run the installer from a complete Nexora checkout.'; return 1; }
    finish_stage

    begin_stage '2. Preparing your server'
    ensure_arch_packages flock util-linux jq jq curl curl openssl openssl qrencode qrencode \
        go go nft nftables ip iproute2 ss iproute2 || return 1
    verify_dependencies || return 1
    verify_tls_dependencies || return 1
    if [[ $root_is_btrfs == true ]]; then
        log_step 'Btrfs system layout detected; existing mounts and filesystems will be preserved'
    fi
    finish_stage

    begin_stage '3. Connecting your server'
    install_netbird || return 1
    authenticate_netbird || return 1
    if [[ $install_action == install ]] && confirm 'Configure optional NetBird Cloud peer settings?'; then
        configure_management || printf 'Cloud peer settings were skipped or could not be verified.\n' >&2
    fi
    if ! read_status || ! is_connected; then
        error 'The NetBird connection could not be verified. Finish sign-in and retry.'
        return 1
    fi
    finish_stage

    begin_stage '4. Creating your administrator account'
    select_server_name || return 1
    printf 'The backend setup prompts for the first administrator only when the existing database has none.\n'
    finish_stage

    begin_stage '5. Installing Nexora'
    setup_tls defer-qr || return 1
    if [[ $install_action == install ]]; then
        if confirm 'Set up optional server features now?'; then
            configure_ssh_terminal || printf 'SSH setup was unavailable.\n' >&2
            configure_files_management || printf 'Files setup was unavailable.\n' >&2
            configure_storage_management || printf 'Storage management setup was unavailable.\n' >&2
            if [[ $root_is_btrfs == true ]]; then
                configure_backup
                configure_backup_infrastructure
                enroll_backup_ssh || printf 'Backup SSH enrollment was unavailable.\n' >&2
            fi
            configure_system_updates || printf 'System Updates setup was unavailable.\n' >&2
            optional_setup=true
        fi
    fi
    deploy_backend || return 1
    if [[ $install_action != install ]] && ! refresh_discover; then
        error 'The backend was updated, but the installed Apps helper needs repair. Existing application data was preserved.'
        return 1
    fi
    if [[ $optional_setup == true ]]; then
        if [[ $root_is_btrfs == true ]]; then configure_backup_infrastructure --initial; fi
        configure_podman || printf 'Optional Podman setup did not complete.\n' >&2
        configure_discover || printf 'Optional rootless Compose setup did not complete.\n' >&2
        configure_certificates || printf 'Optional application HTTPS setup did not complete.\n' >&2
    fi
    finish_stage

    begin_stage '6. Verifying installation'
    for unit in nexora.service nexora-monitor.service nexora-firewall.service; do
        systemctl is-active --quiet "$unit" || { error 'The API, firewall or monitoring service did not start.'; return 1; }
    done
    for unit in nexora.service nexora-monitor.service; do
        systemctl is-enabled --quiet "$unit" || { error 'Nexora could not be enabled at boot.'; return 1; }
    done
    if ! read_status || ! is_connected; then
        error 'NetBird disconnected before verification completed.'
        return 1
    fi
    log_step 'Backend worker verified TLS, API binding, firewall, administrator record and fresh monitoring'
    finish_stage

    begin_stage '7. Connecting your phone'
    show_ready || return 1
    log_step 'Setup complete; verify phone access by pairing from an authorized NetBird peer'
    installer_stage=''
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    main "$@"
fi
