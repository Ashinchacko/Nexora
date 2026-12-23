#!/usr/bin/env bash
# Optional, standalone installation. The helper always runs as the SSH account.
set -euo pipefail
export PATH=/usr/bin
umask 077

fail() { printf 'Nexora Files: %s\n' "$*" >&2; exit 1; }

[[ $EUID == 0 && ( $# == 1 || ( $# == 2 && ( $2 == --approved || $2 == --wizard ) ) ) &&
    $1 =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] ||
    fail 'Run as root with the paired local Linux username.'
[[ -f /etc/arch-release ]] || fail 'This installer targets Arch Linux.'
account=$1
record=$(getent -s files passwd "$account") || fail 'No such local user.'
IFS=: read -r name _ uid _ _ home _ <<< "$record"
[[ $name == "$account" && $uid =~ ^[0-9]+$ && $uid -ge 1000 && $uid -ne 65534 &&
    $name != nexora && $home == /* && -d $home ]] || fail 'Choose an ordinary local user with a home.'
for binary in python3 getfacl setfacl findmnt loginctl systemd-run systemctl sudo; do
    [[ -x /usr/bin/$binary ]] || fail 'Install the Arch python, acl and systemd packages first.'
done

source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
[[ -f $source_dir/nexora-files && ! -L $source_dir/nexora-files ]] || fail 'Missing helper source.'
access_source=$source_dir/../storage/storage_access.py
[[ -f $access_source && ! -L $access_source ]] || fail 'Use a complete Nexora checkout including deploy/storage/storage_access.py.'
if [[ $# == 1 ]]; then
    printf 'Install the unprivileged Nexora Files helper in /usr/local/bin? [y/N] '
    read -r answer || exit 1
    [[ $answer == [yY] || $answer == [yY][eE][sS] ]] || fail 'No changes were made.'
fi
for directory in /usr/local /usr/local/bin; do
    if [[ ! -e $directory ]]; then
        install -d -o root -g root -m 0755 "$directory"
    fi
    [[ -d $directory && ! -L $directory && $(stat -c %u "$directory") == 0 ]] ||
        fail "Unsafe installation directory $directory."
    permissions=$(stat -c %a "$directory")
    (( (8#$permissions & 0022) == 0 )) || fail "$directory must not be group or world writable."
done
install_command() (
    local source=$1 name=$2 stage
    stage=$(mktemp /usr/local/bin/.nexora-files-XXXXXXXX)
    trap 'unlink "$stage" 2>/dev/null || true' EXIT
    install -o root -g root -m 0755 "$source" "$stage"
    mv -fT -- "$stage" "/usr/local/bin/$name"
)
install_command "$source_dir/nexora-files" nexora-files
install_command "$access_source" nexora-files-storage-access
printf 'Installed nexora-files and nexora-files-storage-access in /usr/local/bin. Storage and SSH access are unchanged.\n'
if [[ $(loginctl show-user "$account" -p Linger --value 2>/dev/null || true) != yes ]]; then
    answer=y
    if [[ ${2:-} != --wizard ]]; then
        printf 'Keep the systemd user manager for %s running after logout for background transfers? [y/N] ' "$account"
        read -r answer || exit 0
    fi
    if [[ $answer == [yY] || $answer == [yY][eE][sS] ]]; then
        loginctl enable-linger "$account"
        [[ $(loginctl show-user "$account" -p Linger --value) == yes ]] || fail 'Linger could not be verified.'
    else
        printf 'Same-user background jobs require lingering. You can rerun this installer later.\n'
    fi
fi

answer=y
if [[ ${2:-} != --wizard ]]; then
    printf 'Enable administrator-authorized Files operations for %s through interactive sudo? [y/N] ' "$account"
    read -r answer || exit 0
fi
if [[ $answer == [yY] || $answer == [yY][eE][sS] ]]; then
    [[ -f $source_dir/nexora-files-admin && ! -L $source_dir/nexora-files-admin ]] ||
        fail 'The administrator Files helper is missing.'
    install_command "$source_dir/nexora-files-admin" nexora-files-admin
    /usr/local/bin/nexora-files-admin enroll "$account" || fail 'Administrator Files enrollment could not be verified.'
    printf 'Administrator Files is enrolled. Existing sudo authorization is required for every privileged request.\n'
fi
