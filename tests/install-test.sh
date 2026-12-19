#!/usr/bin/env bash
# Source the installer with local stand-ins for every external system/API action.
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
# shellcheck source-path=SCRIPTDIR/..
# shellcheck source=install.sh
source "$root/install.sh"
command -v jq >/dev/null || { printf 'Fixture tests require jq.\n' >&2; exit 1; }

fixtures=$(mktemp -d)
trap 'rm -rf -- "$fixtures"' EXIT
readonly fixture_token='fixture_only_token_54'
readonly fixture_status='{"daemonStatus":"Connected","management":{"connected":true,"url":"https://api.netbird.io:443"},"signal":{"connected":true},"netbirdIp":"100.64.7.8/16","fqdn":"server.fixture.netbird.cloud","sessionExpiresAt":"2030-01-02T03:04:05Z"}'
readonly fixture_peer='{"id":"test-peer","name":"Arch fixture","ip":"100.64.7.8","dns_label":"server.fixture.netbird.cloud","ssh_enabled":false,"login_expiration_enabled":true,"inactivity_expiration_enabled":true,"approval_required":true}'
readonly fixture_peers="[$fixture_peer]"
readonly fixture_input=$'y\nfixture_only_token_54\nn\ny'

fail() {
    printf 'Fixture failure: %s\n' "$*" >&2
    exit 1
}

audit() {
    printf '%s\n' "$*" >> "$case_dir/audit"
}

no_call() {
    if grep -Fq -- "$1" "$case_dir/audit"; then fail "unexpected call: $1"; fi
}

command() {
    if [[ $# == 2 && $1 == -v ]]; then
        case $2 in
            jq) [[ $scenario != missing-jq ]] || return 1 ;;
            netbird)
                [[ -f "$case_dir/installed" ]] || return 1
                printf '/fixture/bin/netbird\n'
                return 0
                ;;
        esac
    fi
    builtin command "$@"
}

sudo() {
    [[ $1 == -v ]] || fail 'unexpected sudo arguments'
    audit sudo-preflight
}

as_root() {
    case "$1:$2" in
        netbird:status) "$@" ;;
        bash:-c)
            [[ $# == 6 && $4 == nexora-save-credential && $5 == /etc/nexora/credentials ]] ||
                fail 'unexpected privileged file-writer arguments'
            audit credential-write
            PATH="$case_dir/bin:$PATH" bash -c "$3" "$4" "$case_dir/nexora/credentials" "$6"
            ;;
        *) fail 'unexpected privileged operation' ;;
    esac
}

netbird() {
    audit "netbird $*"
    case "$*" in
        'status --json')
            if [[ -f "$case_dir/connected" ]]; then
                printf '%s\n' "$fixture_status"
            else
                printf '%s\n' '{"daemonStatus":"NeedsLogin","management":{"connected":false},"signal":{"connected":false},"netbirdIp":"","fqdn":""}'
            fi
            ;;
        up) : > "$case_dir/connected" ;;
        *) fail 'unexpected NetBird command' ;;
    esac
}

sh() {
    if [[ $1 == -n ]]; then
        [[ -s $2 ]] || fail 'empty downloaded script'
        return
    fi
    [[ $1 == "$work_dir/netbird-install.sh" && ${USE_BIN_INSTALL:-} == true &&
       ${SKIP_UI_APP:-} == true && ${UPDATE_NETBIRD:-} == false ]] || fail 'unexpected installer invocation'
    audit official-installer
    [[ $scenario != install-failed ]] || return 1
    : > "$case_dir/installed"
}

curl() {
    local method=GET output='' payload='' url='' header='' status=200 body='' arg
    for arg in "$@"; do
        [[ $arg != *"$fixture_token"* ]] || fail 'the token appeared in curl arguments'
    done
    [[ ! -v api_token || $(declare -p api_token) != 'declare -x '* ]] || fail 'the token was exported'
    while (($#)); do
        case $1 in
            --request) method=$2; shift 2 ;;
            --output) output=$2; shift 2 ;;
            --data-binary) payload=${2#@}; shift 2 ;;
            --header)
                if [[ $2 == @- ]]; then
                    IFS= read -r header || fail 'missing API header on stdin'
                    [[ $header == "Authorization: Token $fixture_token" ]] || fail 'incorrect API header'
                fi
                shift 2 ;;
            https://*) url=$1; shift ;;
            *) shift ;;
        esac
    done
    if [[ $url == https://pkgs.netbird.io/install.sh ]]; then
        audit download
        [[ $scenario != download-failed ]] || return 22
        printf '#!/bin/sh\nexit 0\n' > "$output"
        return
    fi
    [[ $header == "Authorization: Token $fixture_token" ]] || fail 'missing verified fixture header'
    audit "$method $url"
    case "$url" in
        https://api.netbird.io/api/groups)
            case $scenario in
                unauthorized) status=401 ;;
                forbidden) status=403 ;;
                network-error) return 6 ;;
                malformed-json) body='{}' ;;
                multiple-json) body='[] []' ;;
                *) body='[]' ;;
            esac
            ;;
        https://api.netbird.io/api/peers)
            case $scenario in
                ambiguous-peer) body="[$fixture_peer,$fixture_peer]" ;;
                mismatched-peer) body=${fixture_peers/server.fixture.netbird.cloud/wrong.fixture.netbird.cloud} ;;
                missing-peer) body='[]' ;;
                *) body=$fixture_peers ;;
            esac
            ;;
        https://api.netbird.io/api/peers/test-peer)
            if [[ $method == PUT ]]; then
                [[ -s $payload ]] || fail 'empty PUT body'
                cp -- "$payload" "$case_dir/put.json"
                if [[ $scenario == failed-put ]]; then
                    status=403
                else
                    jq -c --slurpfile updated "$payload" '. + $updated[0]' <<< "$fixture_peer" > "$case_dir/peer.json"
                fi
            fi
            body=$(<"$case_dir/peer.json")
            ;;
        *) fail 'unexpected API endpoint' ;;
    esac
    printf '%s\n' "$body" > "$output"
    printf '%s' "$status"
}

expect_failure() {
    if "$@"; then fail "expected $* to fail"; fi
}

fixture_preflight() {
    printf '%s\n' 'ID="arch"' > "$case_dir/os-release"
    arch_linux "$case_dir/os-release"
    printf '%s\n' 'ID=debian' > "$case_dir/os-release"
    expect_failure arch_linux "$case_dir/os-release"
    expect_failure verify_dependencies
    [[ ! -s $case_dir/audit ]] || fail 'preflight made an external call'
}

fixture_install() {
    install_netbird
    authenticate_netbird
    [[ -f "$case_dir/installed" ]] || fail 'CLI was not installed'
    is_connected
    grep -Fxq 'official-installer' "$case_dir/audit"
    grep -Fxq 'netbird up' "$case_dir/audit"
    [[ $(jq -r '.ip' <<< "$nb_status") == 100.64.7.8 ]]
}

fixture_install_failure() {
    expect_failure install_netbird
    no_call 'netbird up'
    [[ ! -e "$case_dir/installed" ]]
    if [[ $scenario == download-failed ]]; then no_call official-installer; fi
}

fixture_existing() {
    install_netbird
    authenticate_netbird
    no_call official-installer
    no_call 'netbird up'
    is_connected
}

fixture_update() {
    read_status
    configure_management
    [[ $expiration_result == 'Disabled on this server and verified' ]]
    jq -e '. == {name:"Arch fixture", ssh_enabled:false, login_expiration_enabled:false,
        inactivity_expiration_enabled:true, approval_required:true}' "$case_dir/put.json" >/dev/null
    [[ $(grep -c '^PUT ' "$case_dir/audit") -eq 1 ]]
    [[ $(grep -c '^GET .*\/peers\/test-peer$' "$case_dir/audit") -eq 3 ]]
}

fixture_no_update() {
    read_status
    configure_management
    no_call 'PUT '
    if [[ $scenario == already-disabled ]]; then
        [[ $expiration_result == 'Already disabled on this server' ]]
    fi
}

fixture_management_failure() {
    read_status
    expect_failure configure_management
    if [[ $scenario == failed-put ]]; then
        [[ $(grep -c '^PUT ' "$case_dir/audit") -eq 1 ]]
        [[ $expiration_result == 'Update not verified' ]]
    else
        no_call 'PUT '
    fi
    no_call credential-write
    case $scenario in
        invalid-token) no_call '/api/' ;;
        unauthorized) no_call '/api/peers' ;;
    esac
}

fixture_credential_writer() {
    mkdir "$case_dir/bin"
    cat > "$case_dir/bin/stat" <<'STAT'
#!/usr/bin/env bash
if [[ $1 == -c && $2 == '%u:%g' ]]; then
    printf '0:0\n'
else
    exec /usr/bin/stat "$@"
fi
STAT
    cat > "$case_dir/bin/mv" <<'MOVE'
#!/usr/bin/env bash
[[ ${FAIL_RENAME:-no} == no ]] || exit 1
exec /usr/bin/mv "$@"
MOVE
    chmod +x "$case_dir/bin/"*
    local api_token=fixture_original
    local path="$case_dir/nexora/credentials/netbird-api-token"
    save_credential
    [[ $(stat -c '%a' "$path") == 600 && $(stat -c '%a' "${path%/*}") == 700 ]]
    [[ $(<"$path") == fixture_original ]]
    export FAIL_RENAME=yes
    api_token=fixture_replacement
    expect_failure save_credential
    [[ $(<"$path") == fixture_original ]]
    if compgen -G "${path%/*}/.netbird-token.*" >/dev/null; then fail 'temporary credential was left behind'; fi
}

passed=0
run() {
    local scenario=$1 test=$2 answers=${3-} status
    local case_dir="$fixtures/$scenario"
    mkdir "$case_dir"
    : > "$case_dir/audit"
    set +e
    (
        set -e
        work_dir=$case_dir
        exec 3<<< "$answers"
        if [[ $scenario != fresh-install && $scenario != download-failed && $scenario != install-failed ]]; then
            : > "$case_dir/installed"
            : > "$case_dir/connected"
        fi
        if [[ $scenario == already-disabled ]]; then
            jq '.login_expiration_enabled = false' <<< "$fixture_peer" > "$case_dir/peer.json"
        else
            printf '%s\n' "$fixture_peer" > "$case_dir/peer.json"
        fi
        "$test"
    ) > "$case_dir/output" 2>&1
    status=$?
    set -e
    if grep -Fq "$fixture_token" "$case_dir/output" "$case_dir/audit"; then
        fail "$scenario exposed the fixture token"
    fi
    if ((status != 0)); then
        cat "$case_dir/output" >&2
        fail "$scenario (status $status)"
    fi
    printf 'PASS %s\n' "$scenario"
    passed=$((passed + 1))
}

run missing-jq fixture_preflight
run fresh-install fixture_install
run download-failed fixture_install_failure
run install-failed fixture_install_failure
run existing-connected fixture_existing
run approved-update fixture_update "$fixture_input"
run declined-update fixture_no_update $'y\nfixture_only_token_54\nn\nn'
run skipped-management fixture_no_update n
run already-disabled fixture_no_update $'y\nfixture_only_token_54\nn'
run invalid-token fixture_management_failure $'y\ninvalid:token'
for scenario in unauthorized forbidden network-error malformed-json multiple-json ambiguous-peer missing-peer mismatched-peer failed-put; do
    run "$scenario" fixture_management_failure "$fixture_input"
done
run credential-atomic-write fixture_credential_writer
printf '\n%d installer fixture scenarios passed.\n' "$passed"
