#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
# shellcheck source-path=SCRIPTDIR/..
# shellcheck source=install.sh
source "$root/install.sh"

for tool in openssl qrencode jq; do
    command -v "$tool" >/dev/null || { printf 'TLS tests require %s.\n' "$tool" >&2; exit 1; }
done
fixtures=$(mktemp -d)
trap 'rm -rf -- "$fixtures"' EXIT
readonly fixture_ip='100.64.27.6'
readonly fixture_fqdn='server.fixture.netbird.cloud'

fail() {
    printf 'TLS fixture failure: %s\n' "$1" >&2
    exit 1
}

expect_failure() {
    if "$@"; then fail "expected $* to fail"; fi
}

issue() {
    prepare_tls_material "$fixture_ip" "${1-$fixture_fqdn}" "$fixture_tls_dir" "$fixture_pki_dir"
}

snapshot() {
    sha256sum "$fixture_tls_dir/"{ca.crt,server.crt,server.key} "$fixture_pki_dir/"{ca.key,ca.srl}
}

certificate_days() {
    local dates start end
    dates=$(openssl x509 -in "$1" -noout -dates)
    start=${dates%$'\n'*}
    end=${dates#*$'\n'}
    printf '%s\n' "$(( ($(date -ud "${end#*=}" +%s) - $(date -ud "${start#*=}" +%s)) / 86400 ))"
}

fixture_generate_and_rerun() {
    local generated reused before ca_state ca_expiry server_expiry fingerprint actual
    generated=$(issue)
    IFS=$'\t' read -r ca_state ca_expiry server_expiry fingerprint <<< "$generated"
    [[ $ca_state == Generated && -n $ca_expiry && -n $server_expiry && $fingerprint =~ ^[0-9A-F]{64}$ ]]
    actual=$(openssl x509 -in "$fixture_tls_dir/ca.crt" -noout -fingerprint -sha256 | cut -d= -f2 | tr -d ':')
    [[ $fingerprint == "${actual^^}" ]]
    [[ $(certificate_days "$fixture_tls_dir/ca.crt") == 1825 && $(certificate_days "$fixture_tls_dir/server.crt") == 90 ]]
    [[ $(stat -c '%a' "$fixture_pki_dir") == 700 ]]
    [[ $(stat -c '%a' "$fixture_pki_dir/ca.key") == 600 && $(stat -c '%a' "$fixture_tls_dir/server.key") == 600 ]]
    openssl verify -CAfile "$fixture_tls_dir/ca.crt" -purpose sslserver -verify_ip "$fixture_ip" \
        -verify_hostname "$fixture_fqdn" "$fixture_tls_dir/server.crt" >/dev/null
    before=$(snapshot)
    reused=$(issue)
    [[ $reused == "Reused"$'\t'"${generated#*$'\t'}" ]]
    [[ $(snapshot) == "$before" ]]
}

fixture_ip_only() {
    local san
    issue '' >/dev/null
    san=$(openssl x509 -in "$fixture_tls_dir/server.crt" -noout -ext subjectAltName)
    [[ $san == *"IP Address:$fixture_ip"* && $san != *DNS:* ]]
    openssl verify -CAfile "$fixture_tls_dir/ca.crt" -purpose sslserver -verify_ip "$fixture_ip" "$fixture_tls_dir/server.crt" >/dev/null
}

fixture_long_fqdn() {
    local long_host
    printf -v long_host '%063d.fixture.invalid' 1
    issue "$long_host" >/dev/null
    openssl verify -CAfile "$fixture_tls_dir/ca.crt" -purpose sslserver -verify_ip "$fixture_ip" \
        -verify_hostname "$long_host" "$fixture_tls_dir/server.crt" >/dev/null
}

fixture_mismatched_address() {
    local before
    issue >/dev/null
    before=$(snapshot)
    expect_failure prepare_tls_material 100.64.27.7 "$fixture_fqdn" "$fixture_tls_dir" "$fixture_pki_dir"
    expect_failure issue other.fixture.netbird.cloud
    [[ $(snapshot) == "$before" ]]
}

fixture_incomplete_ca() {
    local before
    issue >/dev/null
    before=$(sha256sum "$fixture_pki_dir/ca.key")
    mv -- "$fixture_tls_dir/ca.crt" "$case_dir/original-ca.crt"
    expect_failure issue
    [[ ! -e $fixture_tls_dir/ca.crt && $(sha256sum "$fixture_pki_dir/ca.key") == "$before" ]]
    mv -- "$case_dir/original-ca.crt" "$fixture_tls_dir/ca.crt"
    cat "$fixture_tls_dir/server.crt" >> "$fixture_tls_dir/ca.crt"
    expect_failure issue
    [[ $(sha256sum "$fixture_pki_dir/ca.key") == "$before" ]]
}

fixture_bad_key() {
    local before
    issue >/dev/null
    umask 077
    openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$fixture_tls_dir/server.key"
    before=$(snapshot)
    expect_failure issue
    [[ $(snapshot) == "$before" ]]
    chmod 644 -- "$fixture_tls_dir/server.key"
    expect_failure issue
    [[ $(stat -c '%a' "$fixture_tls_dir/server.key") == 644 ]]
}

fixture_unsafe_path() {
    issue >/dev/null
    mv -- "$fixture_pki_dir/ca.key" "$case_dir/saved.key"
    ln -s -- "$case_dir/saved.key" "$fixture_pki_dir/ca.key"
    expect_failure issue
    [[ -L $fixture_pki_dir/ca.key && -f $case_dir/saved.key ]]
}

fixture_dependency_handling() {
    # The installer calls this fixture override indirectly.
    # shellcheck disable=SC2329
    command() {
        if [[ $1 == -v && $2 == pacman ]]; then printf '/fixture/pacman\n'; return; fi
        if [[ $1 == -v && $2 == qrencode && ! -e $case_dir/installed ]]; then
            return 1
        fi
        builtin command "$@"
    }
    as_root() {
        [[ $# == 4 && $1 == pacman && $2 == -S && $3 == --needed && $4 == qrencode ]] ||
            fail 'unexpected package installation command'
        [[ ! -e $case_dir/pacman-failure ]] || return 1
        : > "$case_dir/installed"
    }
    if command -v qrencode >/dev/null; then fail 'dependency fixture did not hide qrencode'; fi
    exec 3<<< n
    expect_failure verify_tls_dependencies
    [[ ! -e $case_dir/installed ]]
    : > "$case_dir/pacman-failure"
    exec 3<<< y
    expect_failure verify_tls_dependencies
    [[ ! -e $case_dir/installed ]]
    rm -- "$case_dir/pacman-failure"
    exec 3<<< y
    verify_tls_dependencies
    [[ -e $case_dir/installed ]]
}

fixture_terminal_pairing() {
    local fingerprint
    nb_status=$(jq -nc --arg ip "$fixture_ip" --arg fqdn "$fixture_fqdn" '{ip:$ip, fqdn:$fqdn}')
    as_root() {
        [[ $# == 8 && $1 == bash && $2 == -c && $4 == nexora-tls &&
           $7 == /etc/nexora/tls && $8 == /var/lib/nexora/pki ]] ||
            fail 'unexpected root worker invocation'
        bash -c "$3" "$4" "$5" "$6" "$fixture_tls_dir" "$fixture_pki_dir"
    }
    qrencode() {
        printf '%s\n' "$2" >> "$case_dir/format"
        if [[ $2 == ANSIUTF8 && -e $case_dir/force-fallback ]]; then
            printf 'discard this partial QR'
            return 1
        fi
        cat > "$case_dir/payload"
        command qrencode "$@" < "$case_dir/payload"
    }
    unset NO_COLOR NEXORA_QR_FORMAT
    TERM=xterm setup_tls > "$case_dir/completion"
    fingerprint=$(openssl x509 -in "$fixture_tls_dir/ca.crt" -noout -fingerprint -sha256 | cut -d= -f2 | tr -d ':')
    jq -e --arg address "https://$fixture_ip:8443" --arg fp "SHA256:${fingerprint^^}" \
        '. == {version:1, address:$address, ca_fingerprint:$fp}' "$case_dir/payload" >/dev/null
    grep -Fxq 'ANSIUTF8' "$case_dir/format"
    grep -Fq 'server.crt: OK' "$case_dir/completion"
    grep -Fq "CA fingerprint: SHA256:${fingerprint^^}" "$case_dir/completion"
    : > "$case_dir/force-fallback"
    TERM=xterm setup_tls > "$case_dir/utf8"
    [[ $(tail -n 2 "$case_dir/format") == $'ANSIUTF8\nUTF8' ]]
    if grep -Fq 'discard this partial QR' "$case_dir/utf8"; then fail 'partial ANSI QR was shown'; fi
    nb_status='{"ip":"100.64.99.999","fqdn":"server.fixture.netbird.cloud"}'
    expect_failure setup_tls
    nb_status='{"ip":"100.64.27.6","fqdn":"invalid/name.fixture.netbird.cloud"}'
    expect_failure setup_tls
    [[ $(wc -l < "$case_dir/format") == 3 ]]
}

passed=0
run() {
    local scenario=$1 test=$2 status
    local case_dir="$fixtures/$scenario"
    local fixture_tls_dir="$case_dir/etc/nexora/tls" fixture_pki_dir="$case_dir/var/nexora/pki"
    mkdir -p "$case_dir/etc" "$case_dir/var"
    set +e
    (set -e; "$test") > "$case_dir/output" 2>&1
    status=$?
    set -e
    if ((status != 0)); then
        cat "$case_dir/output" >&2
        fail "$scenario (status $status)"
    fi
    printf 'PASS %s\n' "$scenario"
    passed=$((passed + 1))
}

run generate-and-rerun fixture_generate_and_rerun
run ip-only fixture_ip_only
run long-fqdn fixture_long_fqdn
run mismatched-address fixture_mismatched_address
run incomplete-ca fixture_incomplete_ca
run bad-key fixture_bad_key
run unsafe-path fixture_unsafe_path
run dependencies fixture_dependency_handling
run terminal-pairing fixture_terminal_pairing
printf '\n%d TLS installer fixture scenarios passed.\n' "$passed"
