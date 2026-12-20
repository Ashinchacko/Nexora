#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
source "$root/install.sh"

ensure_arch_packages() { :; }
command() { [[ $1 == -v ]]; }
jq() {
    [[ $1 == -er && $2 == '.username | select(type == "string" and length > 0)' ]]
    local record
    IFS= read -r record
    [[ $record == '{"username":"paired-user"}' ]]
    printf 'paired-user\n'
}
as_root() {
    [[ $1 == /usr/bin/python3 && $2 == -I && $3 == -B && $4 == "$root/deploy/storage/stage.py" ]]
    shift 4
    [[ $* == "$expected" ]]
    (( $# == expected_count ))
    calls=$((calls + 1))
}

calls=0
expected=''
expected_count=0
configure_storage 3<<<'y'
[[ $calls == 1 ]]

pairing_ssh='{"username":"paired-user"}'
expected=paired-user
expected_count=1
configure_storage 3<<<'y'
[[ $calls == 2 ]]

configure_storage 3<<<'n'
[[ $calls == 2 ]]
printf 'Paired-account handoff and declined storage fixtures passed.\n'

checks=0
ensure_arch_packages() {
    [[ $* == 'python3 python getfacl acl setfacl acl findmnt util-linux loginctl systemd systemd-run systemd' ]]
    checks=$((checks + 1))
}
as_root() {
    [[ $# == 4 && $1 == /usr/bin/bash && $2 == "$root/deploy/files-sftp/install.sh" &&
        $3 == paired-user && $4 == --approved ]]
    calls=$((calls + 1))
}
pairing_ssh=''
configure_files_management 3<<<'y'
[[ $checks == 0 && $calls == 2 ]]
pairing_ssh='{"username":"paired-user"}'
configure_files_management 3<<<'n'
[[ $checks == 0 && $calls == 2 ]]
configure_files_management 3<<<'y'
[[ $checks == 1 && $calls == 3 ]]
printf 'Paired Files worker opt-in, dependency and skip fixtures passed.\n'
