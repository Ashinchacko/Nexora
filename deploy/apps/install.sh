#!/usr/bin/env bash
# Install the reviewed worker and admit exactly one existing unprivileged SSH account.
set -euo pipefail
umask 077

fail() { printf '%s\n' "$*" >&2; exit 1; }

[[ $EUID == 0 && ( $# == 2 || $# == 3 && ( $3 == --refresh-only || $3 == --wizard ) ) ]] ||
    fail 'Run as root with the paired Linux account and server NetBird IPv4 address.'
refresh_only=''
wizard=false
case "${3:-}" in
    --refresh-only) refresh_only=1 ;;
    --wizard) wizard=true ;;
esac
owner=$1
netbird_ip=$2
[[ $owner =~ ^[a-z_][a-z0-9_-]{0,31}$ && $owner != root && $owner != nexora ]] || fail 'Use an existing rootless SSH account.'
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
repo=$(cd -- "$source_dir/../.." && pwd -P)
entry=$(/usr/bin/getent -s files passwd "$owner") || fail 'The paired account does not exist.'
IFS=: read -r login _ uid gid _ user_home shell <<< "$entry"
[[ $login == "$owner" && $uid =~ ^[1-9][0-9]*$ && $uid -ge 1000 && $uid -ne 65534 &&
    $gid =~ ^[1-9][0-9]*$ && $user_home == /* && $user_home != / &&
    -d $user_home && ! -L $user_home && $(stat -c %u -- "$user_home") == "$uid" &&
    $shell != */nologin && $shell != */false ]] || fail 'The paired account or its home directory cannot be used.'
for file in /etc/subuid /etc/subgid; do
    awk -F: -v name="$owner" -v uid="$uid" '
        ($1 == name || $1 == uid) && $2 ~ /^[0-9]+$/ && $3 >= 65536 {found=1}
        END {exit !found}
    ' "$file" || fail "The rootless account needs a subordinate ID range in $file."
done
/usr/bin/python3 -I -c 'import ipaddress, sys, yaml; assert ipaddress.IPv4Address(sys.argv[1]) in ipaddress.IPv4Network("100.64.0.0/10")' "$netbird_ip" ||
    fail 'Discover needs Python YAML and a verified NetBird address.'

config_dir=/etc/nexora
config=/etc/nexora-apps.json
lib=/usr/local/lib/nexora/apps
bin=/usr/local/bin/nexora-apps
policy="$config_dir/podman/contexts.json"
[[ -z $refresh_only || -f $config ]] || fail 'Discover is not enrolled on this server.'
if [[ -e $config || -L $config ]]; then
    [[ -f $config && ! -L $config && $(stat -c %u:%a -- "$config") == 0:644 ]] ||
        fail 'Review the existing Discover configuration ownership and mode.'
    jq -e --arg owner "$owner" --arg ip "$netbird_ip" '.owner == $owner and .netbird_ip == $ip' "$config" > /dev/null ||
        fail 'The existing Discover account or NetBird address differs. Review the configuration locally.'
fi
as_owner() {
    /usr/bin/runuser -u "$owner" -- /usr/bin/env -i HOME="$user_home" USER="$owner" LOGNAME="$owner" PATH=/usr/bin         XDG_RUNTIME_DIR="/run/user/$uid" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$uid/bus" "$@"
}

[[ -x /usr/bin/podman && -x /usr/bin/podman-compose ]] || fail 'Rootless Podman Compose dependencies are missing.'
if [[ ! -f /var/lib/systemd/linger/$owner ]]; then
    [[ -z $refresh_only ]] || fail 'Enable lingering for the existing Discover account before repairing its helper.'
    if ! $wizard; then
        printf '%s\n' "Discover needs the systemd user manager for $owner to remain available after SSH logout and start at boot."
        printf '%s' "Enable lingering for $owner? [y/N] "
        IFS= read -r answer
        [[ ${answer,,} == y || ${answer,,} == yes ]] || fail 'Discover setup was skipped.'
    fi
    /usr/bin/loginctl enable-linger "$owner"
fi
/usr/bin/systemctl start "user@$uid.service"
for (( attempt = 0; attempt < 10; attempt++ )); do
    if as_owner /usr/bin/systemctl --user show-environment > /dev/null 2>&1; then break; fi
    sleep 1
done
as_owner /usr/bin/systemctl --user show-environment > /dev/null ||
    fail 'The rootless account user manager is not available.'
rootless=$(as_owner /usr/bin/podman info --format '{{.Host.Security.Rootless}}') ||
    fail 'Podman could not initialize for the paired account.'
[[ $rootless == true ]] || fail 'The paired account did not initialize rootless Podman.'
verify_namespace() {
    local map_file=$1 host_id=$2 table
    table=$(as_owner /usr/bin/podman unshare /usr/bin/cat "$map_file") || return 1
    awk -v host="$host_id" 'NF == 3 && $1 == 0 && $2 == host && $3 == 1 { owner=1 }
        NF == 3 && $1 > 0 && $2 > 0 && $3 > 0 { subordinate=1 }
        END { exit !(owner && subordinate) }' <<< "$table"
}
verify_namespace /proc/self/uid_map "$uid" && verify_namespace /proc/self/gid_map "$gid" ||
    fail 'Podman cannot map the enrolled account and subordinate UID and GID ranges.'
compose_version=$(as_owner /usr/bin/env PODMAN_COMPOSE_PROVIDER=/usr/bin/podman-compose /usr/bin/podman compose version) ||
    fail 'The rootless Podman Compose provider could not be verified.'
compose_pattern='^podman-compose version ([0-9]+)\.([0-9]+)\.([0-9]+)'
if $wizard; then
    grep -Eq "$compose_pattern" <<< "$compose_version" &&
        [[ $(printf '%s\n' "$(sed -nE "s/${compose_pattern}.*/\1.\2.\3/p" <<< "$compose_version")" 1.6.0 | sort -V | head -n 1) == 1.6.0 ]] ||
        fail 'Install podman-compose 1.6.0 or newer for Discover.'
fi

secure_directory() {
    local directory=$1
    if [[ ! -e $directory && ! -L $directory ]]; then
        install -d -o root -g root -m 0755 -- "$directory"
    fi
    [[ -d $directory && ! -L $directory && $(stat -c %u:%a -- "$directory") == 0:755 ]] ||
        fail "Review the existing directory $directory."
}

replace_file() {
    local source=$1 target=$2 mode=$3
    [[ ! -L $target && ( ! -e $target || ( -f $target && $(stat -c %u:%a -- "$target") == 0:"${mode#0}" ) ) ]] ||
        fail "Review the existing file $target."
    local stage
    stage=$(mktemp "${target%/*}/.nexora-apps.XXXXXXXX")
    if ! install -o root -g root -m "$mode" -T -- "$source" "$stage" || ! mv -fT -- "$stage" "$target"; then
        unlink -- "$stage"
        fail "Could not install $target."
    fi
}

for directory in /usr/local/lib/nexora "$lib" "$lib/catalog" "$lib/catalog/immich"; do
    secure_directory "$directory"
done
replace_file "$source_dir/nexora-deploy.conf" /etc/tmpfiles.d/nexora-deploy.conf 0644
/usr/bin/systemd-tmpfiles --create /etc/tmpfiles.d/nexora-deploy.conf
[[ -f /run/nexora-deploy.lock && ! -L /run/nexora-deploy.lock &&
    $(stat -c %u:%a /run/nexora-deploy.lock) == 0:644 ]] || fail 'Discover maintenance lock is unavailable.'
exec 9< /run/nexora-deploy.lock
flock -xn 9 || fail 'Another deployment or maintenance operation is active.'

retire_legacy_database_timer() {
    local timer=nexora-immich-backup.timer worker=nexora-immich-backup.service timer_path worker_path answer
    local base="$user_home/.config/systemd/user"
    local listed timer_state enablement
    listed=$(as_owner /usr/bin/systemctl --user list-unit-files --no-legend --no-pager "$timer")
    if [[ -z $listed ]]; then return 0; fi
    case $(as_owner /usr/bin/systemctl --user show -p ActiveState --value "$worker") in
        inactive|failed) ;;
        *) fail 'The earlier backup worker is still active. Let it finish before rerunning setup.' ;;
    esac
    timer_state=$(as_owner /usr/bin/systemctl --user show -p ActiveState --value "$timer")
    enablement=$(as_owner /usr/bin/systemctl --user show -p UnitFileState --value "$timer")
    if [[ $timer_state =~ ^(inactive|failed)$ && $enablement =~ ^(disabled|masked|masked-runtime)$ ]]; then return 0; fi
    timer_path=$(as_owner /usr/bin/systemctl --user show -p FragmentPath --value "$timer")
    worker_path=$(as_owner /usr/bin/systemctl --user show -p FragmentPath --value "$worker")
    [[ $timer_path == "$base/$timer" && $worker_path == "$base/$worker" &&
        -z $(as_owner /usr/bin/systemctl --user show -p DropInPaths --value "$timer") &&
        -z $(as_owner /usr/bin/systemctl --user show -p DropInPaths --value "$worker") ]] ||
        fail 'Review the existing Immich backup timer. It is outside the known Nexora configuration.'
    if ! as_owner /usr/bin/grep -Fxq 'Description=Nexora Immich database backup schedule' "$timer_path" ||
        ! as_owner /usr/bin/grep -Fxq 'ExecStart=/usr/local/bin/nexora-apps backup' "$worker_path"; then
        fail 'Review the existing Immich backup timer. It is outside the known Nexora configuration.'
    fi
    printf '%s\n' 'Nexora can retire its old Immich database backup schedule. Saved dumps and Immich settings are preserved.'
    printf '%s' 'Retire the Nexora-owned Immich backup timer? [y/N] '
    IFS= read -r answer
    [[ ${answer,,} == y || ${answer,,} == yes ]] || fail 'Discover upgrade skipped. The existing backup schedule is still active.'
    as_owner /usr/bin/systemctl --user disable --now "$timer"
    case $(as_owner /usr/bin/systemctl --user show -p ActiveState --value "$worker") in
        inactive|failed) ;;
        *) fail 'The earlier backup worker is still active. Let it finish before rerunning setup.' ;;
    esac
}

# Keep the existing backup schedule when upgrading through the wizard.
if [[ -z $refresh_only ]] && ! $wizard; then retire_legacy_database_timer; fi

shopt -s nullglob
modules=("$source_dir/"*.py)
catalog=("$repo/catalog/immich/"*.json)
(("${#modules[@]}" && "${#catalog[@]}")) || fail 'Run setup from the complete Nexora checkout.'
for module in "${modules[@]}"; do
    replace_file "$module" "$lib/${module##*/}" 0644
done
for asset in "${catalog[@]}"; do
    replace_file "$asset" "$lib/catalog/immich/${asset##*/}" 0644
done
replace_file "$source_dir/nexora-apps" "$bin" 0755
secure_directory /usr/local/libexec
replace_file "$repo/deploy/storage/storage_access.py" "$lib/app_mount_access.py" 0644
replace_file "$source_dir/nexora-app-storage" /usr/local/libexec/nexora-app-storage 0755
secure_directory /etc/systemd/user
for unit in nexora-app-cleanup-recovery.service nexora-app-cleanup-recovery.timer; do
    replace_file "$source_dir/$unit" "/etc/systemd/user/$unit" 0644
done
as_owner /usr/bin/systemctl --user daemon-reload
as_owner /usr/bin/systemctl --user enable --now nexora-app-cleanup-recovery.timer
as_owner /usr/bin/systemctl --user is-active --quiet nexora-app-cleanup-recovery.timer ||
    fail 'The Discover cleanup recovery timer did not start.'

repair_saved_ports() {
    # The worker acquires admission and deployment locks in that order.
    flock -u 9 || return 1
    # A control-group stop also kills Podman's detached host-port forwarder.
    local -a repair_command=(
        /usr/bin/systemd-run --user --wait --collect --quiet
        --unit=nexora-immich-port-repair.service --property=KillMode=process
        --property=RuntimeMaxSec=8min "$bin" repair-ports
    )
    as_owner "${repair_command[@]}"
}

if [[ -n $refresh_only ]]; then
    repair_saved_ports || fail 'Discover recovery failed. Check the nexora-immich-port-repair user journal.'
    printf '%s\n' 'Updated the Discover worker while keeping the existing app and HTTPS configuration.'
    exit 0
fi

if [[ ! -e $config ]]; then
    stage=$(mktemp "/etc/.nexora-apps.XXXXXXXX")
    trap 'unlink -- "$stage"' EXIT
    jq -n --arg owner "$owner" --arg netbird_ip "$netbird_ip" \
        '{owner:$owner,netbird_ip:$netbird_ip,url:"",first_run_restricted:false,mounts:[]}' > "$stage"
    chmod 0644 "$stage"
    ln -T -- "$stage" "$config"
    unlink -- "$stage"
    trap - EXIT
fi

if ! $wizard && jq -e '.url == ""' "$config" > /dev/null; then
    printf '%s\n' 'Immich listens on localhost. Discover can open it remotely only through an existing trusted HTTPS proxy on this NetBird address.'
    printf '%s' 'Configure an existing private HTTPS Immich address now? [y/N] '
    IFS= read -r answer
    if [[ ${answer,,} == y || ${answer,,} == yes ]]; then
        printf '%s' 'Trusted HTTPS origin for Immich: '
        IFS= read -r url
        if /usr/bin/timeout 10 /usr/bin/python3 -I - "$url" "$netbird_ip" <<'PYTHON'
import ipaddress
import socket
import sys
from urllib.parse import urlsplit

value, expected = sys.argv[1:]
try:
    assert len(value) <= 512 and not any(ord(character) <= 32 or ord(character) >= 127 for character in value)
    origin = urlsplit(value)
    assert origin.scheme == "https" and origin.hostname and origin.username is None and origin.password is None
    assert origin.path in ("", "/") and not origin.query and not origin.fragment and chr(92) not in value
    port = origin.port or 443
    assert 0 < port <= 65535
    addresses = {ipaddress.ip_address(row[4][0]) for row in socket.getaddrinfo(origin.hostname, port, type=socket.SOCK_STREAM)}
    assert addresses == {ipaddress.ip_address(expected)}
except (AssertionError, OSError, ValueError):
    sys.exit(1)
PYTHON
        then
            printf '%s\n' 'Confirm your proxy and NetBird policy restrict first-run registration to authorized administrator devices.'
            printf '%s' 'Type PRIVATE IMMICH to confirm: '
            IFS= read -r approval
            if [[ $approval == 'PRIVATE IMMICH' ]]; then
                stage=$(mktemp /etc/.nexora-apps.XXXXXXXX)
                trap 'unlink -- "$stage"' EXIT
                jq --arg url "${url%/}" '.url=$url | .first_run_restricted=true' "$config" > "$stage"
                chmod 0644 "$stage"
                mv -fT -- "$stage" "$config"
                trap - EXIT
            fi
        else
            printf '%s\n' 'The HTTPS origin could not be verified for this NetBird address. Access remains unconfigured.' >&2
        fi
    fi
fi

if [[ -f $policy && ! -L $policy && $(stat -c %u:%a -- "$policy") == 0:600 ]]; then
    if jq -e --arg owner "$owner" --argjson uid "$uid" '.contexts | any(.owner == $owner and .uid == $uid)' "$policy" > /dev/null; then
        printf '%s\n' 'Keeping the existing Podman inventory policy for the Discover account.'
    elif jq -e '.contexts | length < 8 and all(.id != "nexora-discover")' "$policy" > /dev/null; then
        answer=y
        if ! $wizard; then
            printf '%s' 'Add read-only Podman inventory for the Discover account? [y/N] '
            IFS= read -r answer
        fi
        if [[ ${answer,,} == y || ${answer,,} == yes ]]; then
            stage=$(mktemp "${policy%/*}/.nexora-apps.XXXXXXXX")
            trap 'unlink -- "$stage"' EXIT
            jq --arg owner "$owner" --argjson uid "$uid" \
                '.contexts += [{id:"nexora-discover",owner:$owner,uid:$uid}]' "$policy" > "$stage"
            /usr/local/bin/nexora-server --mode=podman-policy-check --podman-config="$stage"
            mv -fT -- "$stage" "$policy"
            trap - EXIT
        fi
    elif $wizard; then
        fail 'The existing Podman policy has no available inventory context for this account.'
    fi
elif $wizard; then
    fail 'The installed Podman inventory policy could not be verified.'
fi
if $wizard; then
    repair_saved_ports || fail 'Discover recovery failed. Check the nexora-immich-port-repair user journal.'
fi
printf '%s\n' 'Discover is enabled for the paired rootless account.' \
    'Immich binds to loopback. See docs/immich.md to configure an existing private trusted HTTPS proxy.'
