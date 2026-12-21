#!/usr/bin/env bash
set -euo pipefail
export PATH=/usr/bin

source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
policy_dir=/etc/nexora/podman
unit_dir=/etc/systemd/system
job_dir=/var/lib/nexora-podman-jobs

fail() { printf 'Podman setup: %s\n' "$*" >&2; exit 1; }
confirm() {
    local answer
    printf '%s [y/N] ' "$1" >&2
    IFS= read -r answer && [[ ${answer,,} == y || ${answer,,} == yes ]]
}

review_unit() {
    local unit=$1 source=$2 target=$3 actual
    [[ ! -e $target && ! -L $target ]] && return 0
    [[ -f $target && ! -L $target && $(stat -c %u:%a -- "$target") == 0:644 ]] || return 1
    cmp -s -- "$source" "$target" && return 0
    # The exact shipped pre-repair checker is the only replaceable revision.
    [[ $unit == nexora-podman-check.service ]] || return 1
    actual=$(sha256sum <"$target") || return 1
    [[ ${actual%% *} == d53a1b2d5f52895442b27fefaf279aeb91d1323997371222eb720a5752c04aa6 ]]
}

[[ ${BASH_SOURCE[0]} == "$0" ]] || return 0
[[ $EUID == 0 ]] || { printf '%s\n' 'Podman broker setup requires administrator privileges.' >&2; exit 1; }
[[ $# -le 1 ]] || fail 'Usage: install.sh [rootless Linux account | --repair]'
[[ -x /usr/bin/podman && -x /usr/local/bin/nexora-server ]] ||
    { printf '%s\n' 'Install Podman and deploy the Nexora HTTPS backend first.' >&2; exit 1; }

for directory in "$policy_dir" "$job_dir"; do
    if [[ ! -e $directory && ! -L $directory ]]; then
        install -d -o root -g root -m 0700 "$directory"
    fi
    [[ -d $directory && ! -L $directory && $(stat -c %u:%a -- "$directory") == 0:700 ]] ||
        fail "Review the ownership and mode of $directory."
done

policy="$policy_dir/contexts.json"
if [[ ${1:-} == --repair && ! -f $policy ]]; then
    fail 'Repair requires an existing owner policy. Enroll the rootless owner first.'
fi
if [[ ! -e $policy && ! -L $policy ]]; then
    (umask 077; set -o noclobber; printf '%s\n' '{"contexts":[]}' > "$policy")
fi
/usr/local/bin/nexora-server --mode=podman-policy-check

owner=${1:-}
repair=false
if [[ $owner == --repair ]]; then
    owner=
    repair=true
fi
discover=/etc/nexora-apps.json
if ! $repair && [[ -z $owner && -f $discover && ! -L $discover && $(stat -c %u:%a -- "$discover") == 0:644 ]]; then
    owner=$(jq -er '.owner | select(type == "string" and length > 0)' "$discover") ||
        fail 'The configured Discover account could not be read.'
fi
if [[ -n $owner ]] && confirm "Enroll $owner for rootless Podman inventory and registry checks?"; then
    [[ $owner =~ ^[a-z_][a-z0-9_-]{0,31}$ && $owner != nexora ]] || fail 'Use a local rootless Linux account.'
    row=$(getent -s files passwd "$owner") || fail 'The selected account is not local.'
    IFS=: read -r found _ uid _ _ user_home _ <<< "$row"
    [[ $found == "$owner" && $uid =~ ^[0-9]+$ && $uid -ge 1000 && $uid -ne 65534 &&
        $user_home == /* && -d $user_home ]] || fail 'Use a non-service account with a local home.'
    for program in skopeo curl python3 podman-compose newuidmap newgidmap; do
        [[ -x /usr/bin/$program ]] || fail "Install the $program dependency before enrolling the owner."
    done
    for mapping in /etc/subuid /etc/subgid; do
        awk -F: -v name="$owner" -v uid="$uid" \
            '($1 == name || $1 == uid) && $2 ~ /^[0-9]+$/ && $3 ~ /^[0-9]+$/ && $3 >= 65536 { found=1 }
             END { exit !found }' "$mapping" || fail "Configure a non-overlapping subordinate range for $owner in $mapping."
    done
    if [[ $(loginctl show-user "$owner" -p Linger --value 2>/dev/null || true) != yes ]]; then
        confirm "Keep $owner's rootless user manager available after logout and at boot?" ||
            fail 'Enrollment requires a persistent user manager.'
        loginctl enable-linger "$owner"
    fi
    systemctl start "user@$uid.service"
    run_owner() {
        runuser -u "$owner" -- env -i -C "$user_home" PATH=/usr/bin HOME="$user_home" USER="$owner" LOGNAME="$owner" \
            XDG_RUNTIME_DIR="/run/user/$uid" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$uid/bus" "$@"
    }
    run_owner /usr/bin/systemctl --user show-environment >/dev/null ||
        fail "The user manager is unavailable for $owner."
    [[ $(run_owner /usr/bin/podman info --format '{{.Host.Security.Rootless}}') == true ]] ||
        fail "Podman is not rootless for $owner."
    run_owner /usr/bin/env PODMAN_COMPOSE_PROVIDER=/usr/bin/podman-compose /usr/bin/podman compose version >/dev/null ||
        fail 'The configured rootless Compose provider failed verification.'
    manage=false
    if confirm "Allow Nexora administrators to manage independent resources under $owner?"; then
        manage=true
    fi
    temporary=$(mktemp "$policy_dir/.contexts.XXXXXXXX")
    trap 'unlink "$temporary"' EXIT
    jq -e --arg owner "$owner" --argjson uid "$uid" --argjson manage "$manage" '
        if any(.contexts[]; (.owner == $owner) != (.uid == $uid)) then
            error("owner and UID no longer match the configured context")
        elif any(.contexts[]; .uid == $uid) then
            if $manage then .contexts |= map(if .uid == $uid then .manage_resources = true else . end)
            else . end
        else .contexts += [{id: ("rootless-" + ($uid|tostring)), owner: $owner, uid: $uid, manage_resources: $manage}]
        end
    ' "$policy" >"$temporary" || fail 'Review the existing owner policy before enrolling this account.'
    /usr/local/bin/nexora-server --mode=podman-policy-check --podman-config="$temporary"
    mv -fT -- "$temporary" "$policy"
    trap - EXIT
fi
units=(nexora-podman.socket nexora-podman.service nexora-podman-check.service nexora-podman-check.timer)
unit_sources=()
for unit in "${units[@]}"; do unit_sources+=("$source_dir/$unit"); done
systemd-analyze verify "${unit_sources[@]}"

for unit in "${units[@]}"; do
    target="$unit_dir/$unit"
    review_unit "$unit" "$source_dir/$unit" "$target" ||
        fail "Review the existing systemd unit before replacing $target."
done

unit_backup=
for unit in "${units[@]}"; do
    target="$unit_dir/$unit"
    cmp -s -- "$source_dir/$unit" "$target" && continue
    temporary=$(mktemp "$unit_dir/.nexora-podman.XXXXXXXX")
    trap 'unlink "$temporary"' EXIT
    install -o root -g root -m 0644 "$source_dir/$unit" "$temporary"
    if [[ -e $target ]]; then
        review_unit "$unit" "$source_dir/$unit" "$target" ||
            fail "The systemd unit changed during setup. Review $target."
        if [[ -z $unit_backup ]]; then
            unit_backup=$(mktemp -d "$policy_dir/unit-backup.XXXXXXXX")
        fi
        install -o root -g root -m 0600 "$target" "$unit_backup/$unit"
        mv -fT -- "$temporary" "$target"
    else
        ln -- "$temporary" "$target"
        unlink "$temporary"
    fi
    trap - EXIT
done
if [[ -n $unit_backup ]]; then printf 'Previous Nexora units saved in %s.\n' "$unit_backup"; fi
systemctl daemon-reload
systemctl enable --now nexora-podman.socket
systemctl enable --now nexora-podman-check.timer
if systemctl is-active --quiet nexora-podman.service; then
    printf '%s\n' 'The existing broker is still running. Restart it after any active operations finish to reload its configuration and binary.'
fi
printf '%s\n' 'Nexora’s local Podman broker is enabled. Review enrolled owners in /etc/nexora/podman/contexts.json.'
