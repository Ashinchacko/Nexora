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
for pair in 1:update 2:repair 3:status 4:uninstall 5:exit; do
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

exercise_wizard() (
    local expected_action=$1 broken_unit=$2
    open_installer_terminal() { exec 3<<< ''; }
    sudo() { [[ $1 == -v ]]; }
    choose_install_action() { install_action=$expected_action; }
    open_installer_log() { installer_log="$fixture/wizard.log"; }
    probe_host() { root_is_btrfs=true; }
    ensure_arch_packages() { :; }
    verify_dependencies() { :; }
    verify_tls_dependencies() { :; }
    install_netbird() { :; }
    authenticate_netbird() { :; }
    read_status() { :; }
    is_connected() { :; }
    select_server_name() { server_name=Fixture; }
    setup_tls() { [[ $1 == defer-qr ]]; }
    deploy_backend() { printf 'Activated %s\n' "$install_action"; }
    # If the wizard starts calling this legacy stage, fail before any disk probes.
    # shellcheck disable=SC2329
    configure_storage() { fail 'normal setup invoked destructive provisioning'; }
    systemctl() { [[ $1 != is-active || $3 != "$broken_unit" ]]; }
    show_ready() { printf 'Fixture pairing screen\n'; }
    main
)
for mode in install update repair; do
    exercise_wizard "$mode" '' > "$fixture/$mode"
    grep -q "Activated $mode" "$fixture/$mode"
    grep -q 'Fixture pairing screen' "$fixture/$mode"
done
if exercise_wizard repair nexora-monitor.service >"$fixture/broken" 2>&1; then fail 'reported success with monitoring down'; fi
if grep -q 'Fixture pairing screen' "$fixture/broken"; then fail 'paired a partial installation'; fi
grep -q 'Stopped during 6. Verifying installation' "$fixture/wizard.log"

printf 'Interactive installer fixtures passed.\n'
