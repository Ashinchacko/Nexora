#!/usr/bin/env bash
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
# shellcheck source-path=SCRIPTDIR/../..
# shellcheck source=install.sh
source "$root/install.sh"

owner=fixture-admin
pairing_ip=100.72.13.4
installer_source=$root
installer_log=$(mktemp)
trap 'rm -f -- "$installer_log"' EXIT
fingerprint="SHA256:$(printf '%043d' 1)"
device_fingerprint="SHA256:$(printf '%043d' 2)"
public=$(jq -cn --arg user "$owner" --arg host "$fingerprint" \
    '{username:$user,host_key_algorithm:"ssh-ed25519",host_key_fingerprint:$host,port:22}')
retained=$(jq -c --arg addr "$pairing_ip" --arg device "$device_fingerprint" \
    '. + {address:$addr,peer:"100.72.13.5",device_fingerprint:$device}' <<<"$public")
enrolled=false
mismatched=false

as_root() {
    case "$1" in
        install) [[ "${*: -1}" == /usr/local/bin/nexora-setup ]] ;;
        test)
            if [[ $3 == "$SSH_ENROLLMENT" && $2 != -L ]]; then "$enrolled"; else return 1; fi ;;
        stat) printf '0:600\n' ;;
        cat) printf '%s\n' "$retained" ;;
        /usr/local/bin/nexora-setup)
            case "$2" in
                ssh-add-key)
                    [[ $enrolled == false && $* == *'--account fixture-admin --netbird-address 100.72.13.4 --enrollment-json --fresh-openssh' ]] || return 1
                    printf '%s\n' "$retained" ;;
                ssh-verify)
                    [[ $* == *'--peer-address 100.72.13.5 --port 22 --device-fingerprint '* ]] || return 1
                    if $mismatched; then jq -c '.host_key_fingerprint = "changed"' <<<"$public"
                    else printf '%s\n' "$public"; fi ;;
                *) return 1 ;;
            esac ;;
        /usr/bin/bash) [[ $(cat) == "$retained" ]] ;;
        *) return 1 ;;
    esac
}

systemctl() { return 1; }
configure_wizard_ssh 3</dev/null >/dev/null
[[ $pairing_ssh == "$public" ]]
enrolled=true
configure_wizard_ssh 3</dev/null >/dev/null
[[ $pairing_ssh == "$public" ]]
mismatched=true
if configure_wizard_ssh 3</dev/null >/dev/null 2>&1; then exit 1; fi
printf '%s\n' 'Fresh pairing, credential-free repair and changed SSH host-key rejection passed.'

# The maintenance path installs only the key utility and pins the existing server.
(
    open_installer_terminal() { exec 3</dev/null; }
    sudo() { [[ $1 == -v ]]; }
    read_status() { nb_status=$(jq -nc --arg ip "$current_address" '{ip:$ip}'); }
    is_connected() { return 0; }
    as_root() {
        case "$1" in
            jq) printf '%s\n' "$pairing_ip" ;;
            test) [[ $2 == -e && $enrolled == true ]] ;;
            cat) printf '%s\n' "$retained" ;;
            install) [[ ${*: -1} == /usr/local/bin/nexora-setup ]] ;;
            /usr/local/bin/nexora-setup)
                [[ $2 == ssh-add-key && $3 == --netbird-address && $4 == "$pairing_ip" ]] || return 1
                if $enrolled; then
                    [[ ${*:5} == "--account $owner --port 22 --expected-host $fingerprint" ]]
                else
                    [[ $# == 4 ]]
                fi ;;
            *) return 1 ;;
        esac
    }
    protected_metadata() { [[ $1 == "$SSH_ENROLLMENT" && $2 == 600 ]]; }
    current_address=$pairing_ip
    enrolled=false
    main --ssh-add-key >/dev/null
    enrolled=true
    main --ssh-add-key >/dev/null
    current_address=100.72.13.8
    if main --ssh-add-key >/dev/null 2>&1; then exit 1; fi
)
printf '%s\n' 'Phone key maintenance and address mismatch checks passed.'
