#!/usr/bin/env bash
# Exercise the actual wizard functions with disposable, non-privileged fixtures.
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
source "$root/install.sh"

fixture=$(mktemp -d)
trap 'rm -rf -- "$fixture"' EXIT
installer_log="$fixture/install.log"
installer_source=$root

fail() { printf 'Fixture failed: %s\n' "$*" >&2; exit 1; }
assert_equal() { [[ $1 == "$2" ]] || fail "expected '$2', received '$1'"; }

installed_nexora() { [[ -e $fixture/installed ]]; }
choose_install_action
assert_equal "$install_action" install
touch "$fixture/installed"
for pair in 1:update 2:repair 3:invite_admin 4:manage_admins 5:status 6:uninstall 7:ssh_add_key 8:exit; do
    choose_install_action 3<<<"${pair%:*}" >/dev/null
    assert_equal "$install_action" "${pair#*:}"
done
choose_install_action 3<<<$'invalid\n' >/dev/null
assert_equal "$install_action" exit

hostname() { printf 'fixture-host\n'; }
as_root() {
    if [[ $1 == test ]]; then [[ -e $fixture/config.json ]]; return; fi
    if [[ $1 == jq ]]; then shift; jq "$1" "$2" "$fixture/config.json"; return; fi
    printf '%s\n' "$*" >> "$fixture/privileged"
}
select_server_name 3<<<'' >/dev/null
assert_equal "$server_name" fixture-host
select_server_name 3<<<$'   \nMy Home Server' >/dev/null
assert_equal "$server_name" 'My Home Server'
printf '{"name":"Existing name"}\n' > "$fixture/config.json"
select_server_name
assert_equal "$server_name" 'Existing name'

uninstall_backend 3<<<n >/dev/null
[[ ! -e $fixture/privileged ]] || fail 'declined uninstall invoked root worker'
uninstall_backend 3<<<y >/dev/null
assert_equal "$(cat "$fixture/privileged")" "bash $root/deploy/install-backend.sh --uninstall"

begin_stage 'Fixture stage' >/dev/null
finish_stage >/dev/null
grep -q 'Completed Fixture stage' "$installer_log" || fail 'stage was not recorded'

qrencode() { cat > "$fixture/payload"; printf 'QR\n'; }
server_name=Fixture
pairing_ip=100.64.9.10
printf -v pairing_fingerprint '%064d' 0
show_ready 3<<<n > "$fixture/ready"
grep -Fq 'Your Nexora server is ready.' "$fixture/ready"
if grep -Fq 'fingerprint' "$fixture/ready"; then fail 'fingerprint leaked into default completion output'; fi
jq -e '(keys == ["address","ca_fingerprint","version"]) and .address == "https://100.64.9.10:8443"' "$fixture/payload" >/dev/null
show_ready 3<<<y > "$fixture/ready"
grep -Fq 'CA fingerprint: SHA256:' "$fixture/ready"

printf 'ID=arch\n' > "$fixture/os-release"
printf 'MemTotal: 2048000 kB\n' > "$fixture/meminfo"
systemctl() { return 0; }
uname() { printf '%s\n' "$fixture_arch"; }
getconf() { printf '2\n'; }
df() { printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\nroot 100 1 %s 1%% /\n' "$fixture_space"; }
ip() { printf '1: lo: <LOOPBACK>\n2: ethernet-test: <UP>\n3: overlay-test: <UP>\n'; }
findmnt() {
    case "$*" in
        *FSTYPE*) printf 'btrfs\n' ;;
        *'--target /'*) printf '%s\n' "$fixture_subvol" ;;
        *) printf '/ %s\n/data /archive-custom\n' "$fixture_subvol" ;;
    esac
}
fixture_space=2097152
for fixture_arch in x86_64 aarch64; do
    for fixture_subvol in / /nexora-fixture/root; do
        probe_host "$fixture/os-release" "$fixture" "$fixture/meminfo" > "$fixture/probe"
        [[ $root_is_btrfs == true ]] || fail 'Btrfs fixture did not enable backup eligibility'
        grep -Fq '2 network interfaces' "$fixture/probe"
    done
done
fixture_arch=i686
if probe_host "$fixture/os-release" "$fixture" "$fixture/meminfo" >/dev/null 2>&1; then fail 'accepted 32-bit architecture'; fi
fixture_arch=x86_64
fixture_space=100
if probe_host "$fixture/os-release" "$fixture" "$fixture/meminfo" >/dev/null 2>&1; then fail 'accepted insufficient free space'; fi

pacman() { fail 'fixture attempted real package management'; }
as_root() {
    printf '%s\n' "$*" >> "$fixture/packages"
    [[ $2 == -Syu ]]
}
if ensure_arch_packages fixture_tool fixture-package 3<<<n >/dev/null; then fail 'accepted declined full upgrade'; fi
assert_equal "$(cat "$fixture/packages")" 'pacman -S --needed fixture-package'
ensure_arch_packages fixture_tool fixture-package 3<<<y >/dev/null
assert_equal "$(tail -n1 "$fixture/packages")" 'pacman -Syu --needed --noprogressbar fixture-package'

exercise_packages() (
    local mode=$1 fixture_go_missing=true
    pacman() {
        case "$1:$2" in
            -Q:arch-audit|-Si:arch-audit) return 1 ;;
            -Q:go) [[ $fixture_go_missing == false ]] ;;
            -Q:*) return 0 ;;
            -Sp:--needed)
                if [[ $mode == cached ]]; then printf 'go\n'; else printf 'go\nopenssl\n'; fi ;;
            *) return 1 ;;
        esac
    }
    as_root() {
        printf '%s\n' "$*" >>"$fixture/package-$mode"
        fixture_go_missing=false
    }
    install_required_software
)
exercise_packages cached 3<<<'' >/dev/null
assert_equal "$(cat "$fixture/package-cached")" 'pacman -S --needed --noconfirm --noprogressbar go'
exercise_packages full 3<<<y >/dev/null
assert_equal "$(cat "$fixture/package-full")" 'pacman -Syu --needed --noprogressbar go'
if exercise_packages declined 3<<<n >/dev/null 2>&1; then fail 'accepted a declined whole-system upgrade'; fi
[[ ! -e $fixture/package-declined ]] || fail 'ran a package mutation after the upgrade was declined'

exercise_wizard() (
    local expected_action=$1 broken_unit=$2 root_subvolume=$3
    local audit="$fixture/$expected_action.steps"
    : > "$audit"
    open_installer_terminal() { exec 3<<< ''; }
    sudo() { [[ $1 == -v ]]; }
    choose_install_action() { install_action=$expected_action; }
    open_installer_log() { installer_log="$fixture/wizard.log"; }
    probe_host() { root_is_btrfs=true; }
    install_required_software() { :; }
    choose_owner() { owner='fixture-owner'; }
    findmnt() {
        case "$*" in
            *FSROOT*) printf '%s\n' "$root_subvolume" ;;
            *OPTIONS*) printf '%s\n' 'rw,relatime' ;;
            *) return 1 ;;
        esac
    }
    install_netbird() { :; }
    authenticate_netbird() { :; }
    read_status() { :; }
    is_connected() { :; }
    select_server_name() { server_name=Fixture; }
    setup_tls() { [[ $1 == defer-qr ]]; pairing_ip=100.64.9.10; }
    deploy_backend() { printf 'Activated %s\n' "$install_action"; }
    configure_wizard_ssh() { printf 'verified SSH\n' >> "$audit"; }
    # Fail if the wizard ever calls the legacy destructive storage setup.
    # shellcheck disable=SC2329
    configure_storage() { fail 'normal setup invoked destructive provisioning'; }
    as_root() {
        printf '%s\n' "$*" >> "$audit"
        if [[ $1 == curl ]]; then printf '%s' "${NEXORA_FIXTURE_AUTH_STATUS:-401}"; fi
        if [[ $2 == *apps/install.sh && ${NEXORA_FIXTURE_BREAK_APPS:-false} == true ]]; then return 1; fi
    }
    systemctl() {
        case "$1" in
            is-active) [[ -z $broken_unit || ${3:-$2} != "$broken_unit" ]] && printf 'active\n' ;;
            is-enabled) printf 'enabled\n' ;;
            show) printf 'nexora\n' ;;
            *) return 1 ;;
        esac
    }
    loginctl() { printf 'yes\n'; }
    show_ready() { printf 'Fixture pairing screen\n'; }
    main
)
for mode in install update repair update; do
    exercise_wizard "$mode" '' /fixture/root > "$fixture/$mode"
    grep -q "Activated $mode" "$fixture/$mode"
    grep -q 'Fixture pairing screen' "$fixture/$mode"
    grep -Fq 'storage-provision/install.sh fixture-owner --wizard' "$fixture/$mode.steps"
    grep -Fq 'updates/install.sh fixture-owner --wizard' "$fixture/$mode.steps"
    grep -Fq 'apps/install.sh fixture-owner 100.64.9.10 --wizard' "$fixture/$mode.steps"
    grep -Fq 'backup/install.sh --is-configured' "$fixture/$mode.steps"
    grep -Fq 'files-sftp/install.sh fixture-owner --wizard' "$fixture/$mode.steps"
    grep -Fq 'certificates/install.sh fixture-owner --wizard' "$fixture/$mode.steps"
done
exercise_wizard repair '' / >"$fixture/top"
grep -Fq 'backup/install.sh --collector-only' "$fixture/repair.steps"
grep -Fq 'not a dedicated Btrfs subvolume' "$fixture/top"
if exercise_wizard repair nexora-monitor.service /fixture/root >"$fixture/broken" 2>&1; then
    fail 'reported success with monitoring down'
fi
if grep -q 'Fixture pairing screen' "$fixture/broken"; then fail 'paired a partial installation'; fi
grep -q 'Stopped during 7. Verifying everything' "$fixture/wizard.log"
if NEXORA_FIXTURE_AUTH_STATUS=200 exercise_wizard repair '' /fixture/root >"$fixture/bad-auth" 2>&1; then
    fail 'accepted an unprotected storage endpoint'
fi
if NEXORA_FIXTURE_BREAK_APPS=true exercise_wizard repair '' /fixture/root >"$fixture/bad-apps" 2>&1; then
    fail 'reported success after Apps enrollment failed'
fi
if grep -q 'Fixture pairing screen' "$fixture/bad-auth" "$fixture/bad-apps"; then fail 'paired a partial installation'; fi

(
    nb_status='{"ip":"100.64.9.10"}'
    read_status() { :; }
    is_connected() { :; }
    printf -v token '%043d' 0
    printf -v ca '%064d' 0
    as_root() {
        case "$1" in
            jq) jq -er '.address' <<<'{"address":"100.64.9.10"}' ;;
            openssl) printf 'sha256 Fingerprint=%s\n' "$ca" ;;
            systemctl) return 0 ;;
            *) return 1 ;;
        esac
    }
    installed_admin_command() {
        [[ "$*" == '--mode=invite-admin --username fixture-admin' ]] || return 1
        jq -cn --arg token "$token" '{token:$token}'
    }
    qrencode() { cat > "$fixture/admin-qr"; }
    invite_administrator 3<<<fixture-admin >"$fixture/admin-instructions"
    jq -e --arg token "$token" --arg ca "SHA256:$ca" 'keys ==
        ["address","ca_fingerprint","enrollment_token","version"] and
        .address == "https://100.64.9.10:8443" and .enrollment_token == $token and .ca_fingerprint == $ca' \
        "$fixture/admin-qr" >/dev/null
    if grep -Fq "$token" "$fixture/admin-instructions"; then fail 'invitation token was printed as plain text'; fi
)

printf 'Interactive installer fixtures passed.\n'
