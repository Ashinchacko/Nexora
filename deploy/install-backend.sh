#!/usr/bin/env bash
# Invoked by install.sh after the operator approves the firewall rules.
set +x
set +v
set -euo pipefail
umask 077

bin=/usr/local/bin/nexora-server
configuration=/etc/nexora
units=/etc/systemd/system
state=/var/lib/nexora-data

fail() { printf 'Error: %s\n' "$1" >&2; exit 1; }

lock_deployment() {
    local path=/run/nexora-deploy.lock
    if [[ ! -e $path && ! -L $path ]]; then
        (umask 022; set -o noclobber; : > "$path") 2>/dev/null || true
    fi
    [[ -f $path && ! -L $path && $(stat -c '%u:%a' "$path") =~ ^0:(600|644)$ ]] ||
        fail 'The shared Nexora deployment lock needs manual review.'
    chmod 0644 "$path"
    exec 9<"$path"
    flock -n 9 || fail 'A Nexora deployment is already running.'
}

if [[ ${1:-} == --uninstall ]]; then
    [[ $# == 1 && $EUID == 0 ]] || fail 'Administrator privileges are required.'
    lock_deployment
    [[ ! -L $bin && ( ! -e $bin || -f $bin && $(stat -c '%u' "$bin") == 0 ) ]] ||
        fail 'The Nexora binary needs manual review.'
    for unit in nexora.service nexora-monitor.service nexora-firewall.service; do
        fragment=$(systemctl show --property=FragmentPath --value "$unit")
        [[ -z $fragment || $fragment == "$units/$unit" ]] ||
            fail 'A custom Nexora systemd unit needs manual removal.'
        if [[ -n $fragment && ( ! -f $fragment || -L $fragment || $(stat -c '%u' "$fragment") != 0 ) ]]; then
            fail 'The existing Nexora unit is not a regular root-owned file.'
        fi
    done
    remove_firewall=no
    if nft list table inet nexora_api >/dev/null 2>&1; then
        if [[ ! -f $units/nexora-firewall.service ]] ||
            ! nft list chain inet nexora_api input | grep -Fq 'comment "nexora-netbird-only"'; then
            fail 'The Nexora firewall table was changed and needs manual review.'
        fi
        remove_firewall=yes
    fi
    for unit in nexora.service nexora-monitor.service; do
        if [[ -f $units/$unit ]]; then systemctl disable --now "$unit"; fi
    done
    if [[ -f $units/nexora-firewall.service ]]; then
        systemctl stop nexora-firewall.service
        if [[ $remove_firewall == yes ]]; then nft delete table inet nexora_api; fi
    fi
    rm -f -- "$bin" "$units/nexora.service" "$units/nexora-monitor.service" \
        "$units/nexora-firewall.service" "$units/nexora.service.d/10-netbird.conf"
    systemctl daemon-reload
    printf 'Nexora backend removed. Saved identity, configuration and data were kept.\n'
    exit 0
fi

[[ $# == 5 ]] || fail 'Invalid deployment parameters.'
bundle=$1
address=$2
interface=$3
netbird_unit=$4
name=$5

[[ $EUID == 0 && $interface =~ ^[A-Za-z0-9_.-]{1,15}$ && $interface != lo &&
    $address =~ ^100\.[0-9]{2,3}\.[0-9]{1,3}\.[0-9]{1,3}$ &&
    $netbird_unit =~ ^[A-Za-z0-9_.@-]+\.service$ ]] || fail 'Invalid deployment parameters.'
exec 3<>/dev/tty
lock_deployment

install -d -m 0755 /usr/local/bin
stage=$(mktemp -d /usr/local/bin/.nexora-deploy.XXXXXXXX)
chmod 0711 "$stage"
declare -a targets=() backups=()
changed=no
enabled_by_us=no
netbird_enabled_by_us=no
previously_active=no
monitor_changed=no
monitor_enabled_by_us=no
monitor_previously_active=no
existing_firewall=no
firewall_applied=no

finish() {
    local result=$? index target backup
    trap - EXIT HUP INT TERM
    set +e
    if ((result != 0)) && [[ $changed == yes ]]; then
        printf 'Deployment failed. Restoring the previous service and files.\n' >&2
        systemctl stop nexora.service nexora-firewall.service
        if [[ $monitor_changed == yes ]]; then systemctl stop nexora-monitor.service; fi
        if [[ $monitor_enabled_by_us == yes ]]; then systemctl disable nexora-monitor.service; fi
        if [[ $enabled_by_us == yes ]]; then systemctl disable nexora.service; fi
        if [[ $netbird_enabled_by_us == yes ]]; then systemctl disable "$netbird_unit"; fi
        for ((index = ${#targets[@]} - 1; index >= 0; index--)); do
            target=${targets[index]}
            backup=${backups[index]}
            if [[ -e $backup ]]; then
                install -p -m "$(stat -c '%a' "$backup")" "$backup" "$target.rollback" &&
                    mv -fT "$target.rollback" "$target" || printf 'Could not restore %s\n' "$target" >&2
            else
                rm -f -- "$target"
            fi
        done
        if [[ $firewall_applied == yes && $existing_firewall == no ]]; then
            nft delete table inet nexora_api
        fi
        systemctl daemon-reload
        if [[ $previously_active == yes ]]; then systemctl start nexora.service; fi
        if [[ $monitor_changed == yes && $monitor_previously_active == yes ]]; then
            systemctl start nexora-monitor.service
        fi
    fi
    rm -rf -- "$stage"
    exit "$result"
}
trap finish EXIT
trap 'exit 1' HUP INT TERM

install -m 0755 "$bundle/nexora-server" "$stage/candidate"
jq -n --arg address "$address" --arg interface "$interface" --arg name "$name" \
    '{address:$address,interface:$interface,name:$name}' > "$stage/config.json"
"$stage/candidate" --mode=check --config="$stage/config.json" --tls-dir="$configuration/tls"
if [[ -e $configuration/config.json || -L $configuration/config.json ]]; then
    [[ -f $configuration/config.json && ! -L $configuration/config.json &&
        $(stat -c '%u' "$configuration/config.json") == 0 ]] ||
        fail 'The saved Nexora configuration needs manual review.'
    jq -e --slurpfile wanted "$stage/config.json" '. == $wanted[0]' "$configuration/config.json" >/dev/null ||
        fail 'The NetBird address or interface changed. Repair connectivity before updating Nexora.'
    cp -- "$configuration/config.json" "$stage/config.json"
fi

previous_pid=$(systemctl show --property=MainPID --value nexora.service 2>/dev/null) || previous_pid=''
ss -H -ltnp 'sport = :8443' | awk -v endpoint="$address:8443" -v pid="$previous_pid" '
    $4 == endpoint || $4 == "0.0.0.0:8443" || $4 == "*:8443" || $4 == "[::]:8443" {
        if (pid !~ /^[1-9][0-9]*$/ || !index($0, "pid=" pid ",")) conflict=1
    }
    END {exit conflict}' || fail 'Another service is using the Nexora HTTPS port. Stop or move that service and retry.'

# Require a dedicated local account with exactly one group.
if ! getent passwd nexora >/dev/null; then
    useradd --system --user-group --home-dir "$state" --no-create-home --shell /usr/bin/nologin nexora
fi
IFS=: read -r _ _ uid _ _ home shell < <(getent passwd nexora)
IFS=: read -r _ locked_password _ < <(getent shadow nexora)
[[ $uid != 0 && $home == "$state" && $shell == /usr/bin/nologin &&
    ( $locked_password == '!'* || $locked_password == '*'* ) &&
    $(id -gn nexora) == nexora && $(id -Gn nexora) == nexora ]] ||
    fail 'The existing nexora account does not match the service account requirements.'
if command -v sudo >/dev/null; then
    # Some sudo versions report a successful policy lookup even when the
    # listed account cannot run any commands. Require an explicit denial.
    sudo_policy=$(LC_ALL=C sudo -n -l -U nexora 2>&1) || true
    denied_pattern='^User nexora is not allowed to run sudo on [^[:space:]]+\.$'
    [[ $sudo_policy =~ $denied_pattern ]] || fail 'Could not verify that the nexora account has no sudo permissions.'
fi
if [[ ! -e $state && ! -L $state ]]; then
    install -d -m 0700 -o nexora -g nexora "$state"
fi
[[ -d $state && ! -L $state && $(stat -c '%U:%G:%a' "$state") == nexora:nexora:700 ]] ||
    fail 'Unexpected Nexora data directory permissions.'
if [[ -e $state/nexora.db || -L $state/nexora.db ]]; then
    [[ -f $state/nexora.db && ! -L $state/nexora.db &&
        $(stat -c '%U:%G:%a' "$state/nexora.db") == nexora:nexora:600 ]] ||
        fail 'Unexpected Nexora database permissions.'
fi

admin_state=$(runuser -u nexora -- "$stage/candidate" --mode=admin-status)
verify_new_login=no
unset username password confirmation login_token
case "$admin_state" in
    existing) ;;
    missing)
        while true; do
            printf 'Administrator username [admin]: '
            IFS= read -ru 3 username || fail 'Administrator setup was cancelled.'
            username=${username:-admin}
            if [[ ${username,,} =~ ^[a-z0-9][a-z0-9_.-]{2,31}$ ]]; then break; fi
            printf 'Use 3–32 letters, numbers, dots, underscores or hyphens, starting with a letter or number.\n'
        done
        while true; do
            printf 'Choose a passphrase with at least 15 characters: '
            IFS= read -rsu 3 password || fail 'Administrator setup was cancelled.'
            printf '\nConfirm passphrase: '
            IFS= read -rsu 3 confirmation || fail 'Administrator setup was cancelled.'
            printf '\n'
            if [[ $password != "$confirmation" || ${#password} -lt 15 || $password =~ [[:cntrl:]] ]] ||
                ( LC_ALL=C; (( ${#password} > 512 )); ); then
                printf 'Use a matching passphrase of at least 15 characters and no control characters.\n'
            else
                break
            fi
        done
        admin_state=$(
            printf '%s\0%s\0' "$username" "$password" |
                jq -Rs 'split("\u0000") | {username:.[0], password:.[1]}' |
                runuser -u nexora -- "$stage/candidate" --mode=provision-admin
        )
        unset confirmation
        [[ $admin_state == created ]] || fail 'Administrator provisioning failed.'
        verify_new_login=yes
        ;;
    *) fail 'Unknown administrator provisioning status.' ;;
esac

nft -j list ruleset > "$stage/current-firewall.json"
if jq -e '.nftables[] | .table? | select(.family=="inet" and .name=="nexora_api")' "$stage/current-firewall.json" >/dev/null; then
    [[ -f $configuration/firewall.nft && ! -L $configuration/firewall.nft &&
        $(stat -c '%U:%G:%a' "$configuration/firewall.nft") == root:root:600 &&
        -f $units/nexora-firewall.service ]] || fail 'The nftables table inet nexora_api has an unknown owner.'
    existing_firewall=yes
fi

cat > "$stage/firewall.nft" <<EOF
add table inet nexora_api
delete table inet nexora_api
create table inet nexora_api
add chain inet nexora_api input { type filter hook input priority -5; policy accept; }
add rule inet nexora_api input ip daddr $address tcp dport 8443 iifname != "$interface" iifname != "lo" counter drop comment "nexora-netbird-only"
EOF
if [[ $existing_firewall == yes ]] && ! cmp -s "$stage/firewall.nft" "$configuration/firewall.nft"; then
    fail 'The deployed Nexora firewall rules differ. Resolve the difference before upgrading.'
fi
nft -c -f "$stage/firewall.nft" || fail 'Could not validate the Nexora firewall transaction.'

cp "$bundle/nexora.service" "$stage/nexora.service"
cp "$bundle/nexora-firewall.service" "$stage/nexora-firewall.service"
sed "s|^ExecStart=/usr/local/bin/nexora-server |ExecStart=$stage/candidate |" \
    "$bundle/nexora-monitor.service" > "$stage/nexora-monitor.service"
printf '[Unit]\nWants=%s\nAfter=%s\n\n[Service]\nRestrictNetworkInterfaces=lo %s\n' \
    "$netbird_unit" "$netbird_unit" "$interface" > "$stage/netbird.conf"
stage_exec=$(sed "s|^ExecStart=/usr/local/bin/nexora-server |ExecStart=$stage/candidate |" "$stage/nexora.service")
printf '%s\n' "$stage_exec" > "$stage/nexora.service"
# Preflight systemd syntax with the actual executable and the NetBird unit.
mkdir "$stage/nexora.service.d"
cp "$stage/netbird.conf" "$stage/nexora.service.d/"
systemd-analyze verify "$stage/nexora.service" "$stage/nexora-firewall.service" "$stage/nexora-monitor.service" "$netbird_unit"

publish() {
    local source=$1 target=$2 mode=$3 relative replacement backup
    relative=$(printf '%s' "$target" | tr '/' '_')
    backup="$stage/old$relative"
    [[ ! -L $target ]] || fail "Unexpected symbolic link at $target."
    if [[ -e $target ]]; then
        [[ -f $target && $(stat -c '%u' "$target") == 0 ]] || fail "Unexpected file at $target."
        cp -p -- "$target" "$backup"
    fi
    targets+=("$target")
    backups+=("$backup")
    replacement=$(mktemp "${target%/*}/.nexora.XXXXXXXX")
    if ! install -m "$mode" -- "$source" "$replacement" || ! mv -fT -- "$replacement" "$target"; then
        rm -f -- "$replacement"
        fail "Could not install $target."
    fi
}

verify_https() {
    local attempt body pid
    for ((attempt=0; attempt<15; attempt++)); do
        if systemctl is-active --quiet nexora.service && systemctl is-active --quiet nexora-firewall.service &&
            pid=$(systemctl show --property=MainPID --value nexora.service) &&
            ss -H -ltnp 'sport = :8443' | awk -v endpoint="$address:8443" -v marker="pid=$pid," '
                index($0, marker) { total++; if ($4 == endpoint) correct++ }
                END { exit !(total == 1 && correct == 1) }' &&
            body=$(curl -qfsS --noproxy '*' --connect-timeout 1 --max-time 2 \
                --cacert "$configuration/tls/ca.crt" "https://$address:8443/api/v1/health" 2>/dev/null) &&
            jq -e '.service=="nexora" and .status=="online"' >/dev/null <<< "$body"; then
            return 0
        fi
        sleep 1
    done
    fail 'HTTPS service health or certificate verification failed.'
}

verify_monitoring() {
    local since_ms=$1 attempt observed
    for ((attempt=0; attempt<12; attempt++)); do
        if systemctl is-active --quiet nexora-monitor.service &&
            observed=$(runuser -u nexora -- "$bin" --mode=monitor-status 2>/dev/null) &&
            [[ $observed =~ ^[0-9]{13}$ ]] && ((observed >= since_ms)); then
            return 0
        fi
        sleep 1
    done
    fail 'The monitoring collector did not record a fresh CPU sample.'
}

systemctl is-active --quiet nexora.service && previously_active=yes
changed=yes
install -d -m 0755 "$units/nexora.service.d"
publish "$stage/config.json" "$configuration/config.json" 0600
publish "$stage/firewall.nft" "$configuration/firewall.nft" 0600
publish "$stage/nexora-firewall.service" "$units/nexora-firewall.service" 0644
publish "$stage/netbird.conf" "$units/nexora.service.d/10-netbird.conf" 0644
publish "$stage/nexora.service" "$units/nexora.service" 0644

if [[ -f $bundle/nexora-power.rules ]]; then
    [[ -d /etc/polkit-1/rules.d && ! -L /etc/polkit-1/rules.d ]] ||
        fail 'The polkit rules directory is unavailable.'
    publish "$bundle/nexora-power.rules" /etc/polkit-1/rules.d/50-nexora-power.rules 0644
fi

systemctl daemon-reload
systemctl stop nexora.service
systemctl restart nexora-firewall.service
firewall_applied=yes
nft -j list chain inet nexora_api input | jq -e \
    'any(.nftables[]; .rule?.comment == "nexora-netbird-only" and any(.rule.expr[]; has("drop")))' >/dev/null ||
    fail 'The installed firewall drop rule could not be verified.'
systemctl start nexora.service
verify_https
if [[ $verify_new_login == yes ]]; then
    if ! login_token=$(
        printf '%s\0%s\0' "$username" "$password" |
            jq -Rs 'split("\u0000") | {username:.[0], password:.[1]}' |
            curl -qfsS --noproxy '*' --connect-timeout 2 --max-time 8 --cacert "$configuration/tls/ca.crt" \
                --header 'Content-Type: application/json' --data-binary @- "https://$address:8443/api/v1/auth/login" |
            jq -er '.token | select(test("^[a-zA-Z0-9_-]{43}$"))'
    ); then
        unset password
        fail 'The administrator account could not sign in over verified HTTPS.'
    fi
    unset password
    verified_storage=no
    for ((attempt=0; attempt<10; attempt++)); do
        if printf 'Authorization: Bearer %s\n' "$login_token" |
            curl -qfsS --noproxy '*' --connect-timeout 2 --max-time 4 --cacert "$configuration/tls/ca.crt" \
                --header @- "https://$address:8443/api/v1/storage/devices" 2>/dev/null |
            jq -e '(.timestamp_ms > 0) and ((.devices | type) == "array")' >/dev/null; then
            verified_storage=yes
            break
        fi
        sleep 1
    done
    printf 'Authorization: Bearer %s\n' "$login_token" |
        curl -qfsS --noproxy '*' --connect-timeout 2 --max-time 4 --cacert "$configuration/tls/ca.crt" \
            --request POST --header @- --output /dev/null "https://$address:8443/api/v1/auth/logout" ||
        fail 'Could not close the verification session.'
    unset login_token
    [[ $verified_storage == yes ]] || fail 'The authenticated storage inventory did not respond.'
fi

# Keep the previous binary in place until the candidate passes HTTPS verification.
publish "$stage/candidate" "$bin" 0755
# Replacing the candidate unit is covered by the previous unit backup.
install -m 0644 "$bundle/nexora.service" "$units/.nexora.service.new"
mv -fT "$units/.nexora.service.new" "$units/nexora.service"
systemctl daemon-reload
systemctl restart nexora.service
verify_https
if ! systemctl is-enabled --quiet nexora.service; then
    enabled_by_us=yes
    systemctl enable nexora.service
fi
systemctl is-enabled --quiet nexora.service
# A native NetBird unit can be static or independently enabled at boot.
netbird_startup=$(systemctl is-enabled "$netbird_unit" 2>/dev/null) || true
case "$netbird_startup" in
    disabled|enabled-runtime)
        netbird_enabled_by_us=yes
        systemctl enable "$netbird_unit"
        [[ $(systemctl is-enabled "$netbird_unit") == enabled ]] || fail 'Could not enable NetBird at boot.'
        ;;
    enabled|static|indirect|linked) ;;
    *) fail "Could not verify NetBird boot startup ($netbird_startup)." ;;
esac
# A running collector can continue sampling throughout HTTPS candidate validation.
# Its database and journal files stay in StateDirectory across upgrades and rollbacks.
systemctl is-active --quiet nexora-monitor.service && monitor_previously_active=yes
publish "$bundle/nexora-monitor.service" "$units/nexora-monitor.service" 0644
monitor_changed=yes
systemctl daemon-reload
monitor_restart_at=$(date +%s%3N)
systemctl restart nexora-monitor.service
verify_monitoring "$monitor_restart_at"
if ! systemctl is-enabled --quiet nexora-monitor.service; then
    monitor_enabled_by_us=yes
    systemctl enable nexora-monitor.service
fi
systemctl is-enabled --quiet nexora-monitor.service
printf 'Nexora service: active and enabled\nMonitoring collector: active and enabled\nHTTPS certificate: verified\nAdministrator: %s\n' "$admin_state"
