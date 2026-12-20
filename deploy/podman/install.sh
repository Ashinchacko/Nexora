#!/usr/bin/env bash
set -euo pipefail

source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
policy_dir=/etc/nexora/podman
unit_dir=/etc/systemd/system

[[ $EUID == 0 ]] || { printf '%s\n' 'Podman broker setup requires administrator privileges.' >&2; exit 1; }
[[ -x /usr/bin/podman && -x /usr/local/bin/nexora-server ]] ||
    { printf '%s\n' 'Install Podman and deploy the Nexora HTTPS backend first.' >&2; exit 1; }

if [[ ! -e $policy_dir ]]; then
    install -d -o root -g root -m 0700 "$policy_dir"
fi
[[ -d $policy_dir && ! -L $policy_dir && $(stat -c %u:%a -- "$policy_dir") == 0:700 ]] ||
    { printf '%s\n' 'Review the ownership and permissions of /etc/nexora/podman.' >&2; exit 1; }

if [[ ! -e $policy_dir/contexts.json && ! -L $policy_dir/contexts.json ]]; then
    (umask 077; set -o noclobber; printf '%s\n' '{"contexts":[]}' > "$policy_dir/contexts.json")
fi
/usr/local/bin/nexora-server --mode=podman-policy-check
systemd-analyze verify "$source_dir/nexora-podman.socket" "$source_dir/nexora-podman.service"

for unit in nexora-podman.socket nexora-podman.service; do
    target="$unit_dir/$unit"
    if [[ -e $target || -L $target ]]; then
        if [[ -L $target ]] || ! cmp -s -- "$source_dir/$unit" "$target"; then
            printf 'Review the existing systemd unit before replacing %s.\n' "$target" >&2
            exit 1
        fi
    fi
done

for unit in nexora-podman.socket nexora-podman.service; do
    target="$unit_dir/$unit"
    if [[ ! -e $target ]]; then
        temporary=$(mktemp "$unit_dir/.nexora-podman.XXXXXXXX")
        trap 'unlink "$temporary"' EXIT
        install -o root -g root -m 0644 "$source_dir/$unit" "$temporary"
        ln -- "$temporary" "$target"
        unlink "$temporary"
        trap - EXIT
    fi
done
systemctl daemon-reload
systemctl enable --now nexora-podman.socket
if systemctl is-active --quiet nexora-podman.service; then
    printf '%s\n' 'The existing broker is still running. Restart it after any active operations finish to reload its configuration and binary.'
fi
printf '%s\n' 'Nexora’s local Podman broker is enabled. Configure authorized owners in /etc/nexora/podman/contexts.json.'
