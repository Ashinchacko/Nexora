#!/usr/bin/env bash
set -euo pipefail
export PATH=/usr/bin LC_ALL=C
umask 077

fail() { printf 'Certificate Manager: %s\n' "$*" >&2; exit 1; }
confirm() {
    local answer
    printf '%s [y/N] ' "$1" >&2
    IFS= read -r answer && [[ ${answer,,} == y || ${answer,,} == yes ]]
}

[[ $EUID == 0 && ( $# -le 1 || ( $# == 2 && $2 == --wizard ) ) ]] || fail 'Run as root with an optional enrolled rootless Linux account.'
for program in caddy openssl nft ip jq podman python3; do
    [[ -x /usr/bin/$program ]] || fail "Install $program before running this stage."
done
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
base=/usr/local/libexec/nexora-certificates
settings=/etc/nexora-certificates
state=/var/lib/nexora-certificates
public=/run/nexora-certificates
backend=/etc/nexora/config.json
[[ -f $backend && ! -L $backend && $(stat -c %u "$backend") == 0 ]] ||
    fail 'The installed Nexora backend binding could not be verified.'
address=$(jq -er '.address' "$backend") || fail 'Missing Nexora NetBird address.'
interface=$(jq -er '.interface' "$backend") || fail 'Missing Nexora NetBird interface.'
[[ $interface =~ ^[A-Za-z0-9_.-]{1,15}$ && $interface != lo && $interface != -* ]] ||
    fail 'Invalid Nexora NetBird interface.'
python3 -I - "$address" <<'PY' || fail 'Use the verified NetBird IPv4 address.'
import ipaddress
import sys

address = ipaddress.IPv4Address(sys.argv[1])
sys.exit(address not in ipaddress.IPv4Network("100.64.0.0/10"))
PY
ip -j -4 address show dev "$interface" | jq -e --arg address "$address" \
    'any(.[]; any(.addr_info[]; .local == $address))' >/dev/null ||
    fail 'The configured NetBird address is unavailable on the configured interface.'

owner=${1:-}
discover=/etc/nexora-apps.json
if [[ -f $discover && ! -L $discover && $(stat -c %u:%a "$discover") == 0:644 ]]; then
    enrolled=$(jq -er '.owner' "$discover") || fail 'The Discover rootless account is unavailable.'
    [[ -z $owner || $enrolled == "$owner" ]] || fail 'Use the configured Discover Podman owner.'
    owner=$enrolled
fi
[[ $owner =~ ^[a-z_][a-z0-9_-]{0,31}$ && $owner != nexora && $owner != root ]] ||
    fail 'Specify the enrolled rootless Podman account.'
record=$(getent -s files passwd "$owner") || fail 'The configured Podman owner must be local.'
IFS=: read -r actual _ uid _ _ account_home _ <<<"$record"
[[ $actual == "$owner" && $uid =~ ^[0-9]+$ && $uid -ge 1000 && $uid -ne 65534 && $account_home == /* ]] ||
    fail 'Use an enrolled non-service Linux account.'
[[ $(runuser -u "$owner" -- env -i PATH=/usr/bin HOME="$account_home" USER="$owner" LOGNAME="$owner" \
    XDG_RUNTIME_DIR="/run/user/$uid" /usr/bin/podman info --format '{{.Host.Security.Rootless}}') == true ]] ||
    fail "Start the enrolled owner’s systemd user manager and verify rootless Podman."

if [[ ${2:-} != --wizard ]]; then
    confirm "Enable application certificates for $owner on $interface ($address)?" ||
        fail 'Certificate Manager setup was skipped.'
fi
for asset in nexora-certificates certificate_discovery.py nexora-certificate-proxy.service \
    nexora-certificate-firewall.service nexora-certificate-job@.service nexora-certificate-refresh.service \
    nexora-certificate-refresh.timer nexora-certificates.conf; do
    [[ -f "$here/$asset" ]] || fail "Missing certificate asset $asset."
done
getent -s files group nexora-cert-proxy >/dev/null || groupadd --system nexora-cert-proxy
getent -s files group nexora-certificates >/dev/null || groupadd --system nexora-certificates
getent -s files passwd nexora-cert-proxy >/dev/null || useradd --system --gid nexora-cert-proxy \
    --home-dir /var/lib/nexora-certificate-proxy --shell /usr/bin/nologin nexora-cert-proxy
proxy_account=$(getent -s files passwd nexora-cert-proxy)
IFS=: read -r _ _ proxy_uid proxy_gid _ proxy_home proxy_shell <<<"$proxy_account"
[[ $proxy_uid =~ ^[0-9]+$ && $proxy_uid -gt 0 && $proxy_uid -lt 1000 &&
    $proxy_gid == "$(getent -s files group nexora-cert-proxy | cut -d: -f3)" &&
    $proxy_home == /var/lib/nexora-certificate-proxy && $proxy_shell == /usr/bin/nologin ]] ||
    fail 'Review the existing certificate proxy account.'

directory() {
    local path=$1 group=$2 mode=$3
    if [[ ! -e $path && ! -L $path ]]; then install -d -o root -g "$group" -m "$mode" "$path"; fi
    [[ -d $path && ! -L $path && $(stat -c '%U:%G:%a' "$path") == "root:$group:$((10#$mode))" ]] ||
        fail "Review the owner and permissions on $path."
}
directory /usr/local/libexec root 0755
directory "$base" root 0755
directory "$settings" nexora-cert-proxy 0750
directory "$settings/leaves" nexora-cert-proxy 0750
directory "$state" root 0700
directory "$public" nexora-certificates 0750
install -o root -g root -m 0644 -T "$here/nexora-certificates.conf" /etc/tmpfiles.d/nexora-certificates.conf
systemd-tmpfiles --create /etc/tmpfiles.d/nexora-certificates.conf

policy="$settings/policy.json"
if [[ -e $policy || -L $policy ]]; then
    [[ -f $policy && ! -L $policy && $(stat -c '%u:%a' "$policy") == 0:600 ]] ||
        fail 'The existing certificate policy has unsafe permissions.'
    jq -e --arg owner "$owner" --argjson uid "$uid" --arg address "$address" --arg interface "$interface" \
        '. == {owner:$owner,uid:$uid,address:$address,interface:$interface}' "$policy" >/dev/null ||
        fail 'The existing CA is bound to a different owner or address. Review the migration locally.'
else
    jq -n --arg owner "$owner" --argjson uid "$uid" --arg address "$address" --arg interface "$interface" \
        '{owner:$owner,uid:$uid,address:$address,interface:$interface}' >"$policy"
fi
install -o root -g root -m 0755 -T "$here/nexora-certificates" "$base/nexora-certificates"
install -o root -g root -m 0644 -T "$here/certificate_discovery.py" "$base/certificate_discovery.py"

guard=$(mktemp "$settings/.firewall.XXXXXXXX")
trap 'unlink "$guard"' EXIT
cat >"$guard" <<EOF
destroy table inet nexora_certificate_proxy
table inet nexora_certificate_proxy {
    chain input {
        type filter hook input priority -10; policy accept;
        ip daddr $address tcp dport 18443-18542 iifname != { "lo", "$interface" } drop
    }
}
EOF
nft --check -f "$guard"
mv -fT "$guard" "$settings/firewall.nft"
trap - EXIT
for unit in nexora-certificate-proxy.service nexora-certificate-firewall.service nexora-certificate-job@.service \
    nexora-certificate-refresh.service nexora-certificate-refresh.timer; do
    target="/etc/systemd/system/$unit"
    if [[ -e $target || -L $target ]]; then
        [[ ! -L $target && -f $target && $(stat -c '%u:%a' "$target") == 0:644 ]] ||
            fail "Review the existing systemd unit at $target."
    fi
    install -o root -g root -m 0644 -T "$here/$unit" "$target"
done
if ! id -nG "$owner" | tr ' ' '\n' | grep -Fxq nexora-certificates; then gpasswd -a "$owner" nexora-certificates; fi
"$base/nexora-certificates" initialize
systemctl daemon-reload
systemctl enable --now nexora-certificate-proxy.service nexora-certificate-refresh.timer
systemctl --no-block start nexora-certificate-refresh.service
printf '%s\n' 'Certificate Manager is enabled. Refresh the app after reconnecting SSH.'
