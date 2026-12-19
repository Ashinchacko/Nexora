#!/usr/bin/env bash
# Optional Btrfs integration checks. Every input is a fresh regular file.
set -euo pipefail
export LC_ALL=C
umask 077
(( $# == 0 )) || { printf 'This test accepts no paths or arguments.\n' >&2; exit 2; }
for tool in mktemp truncate mkfs.btrfs blkid btrfs awk grep; do
    command -v "$tool" >/dev/null || { printf 'Missing test tool %s\n' "$tool" >&2; exit 1; }
done

work=$(mktemp -d /tmp/nexora-storage-images.XXXXXXXXXX)
cleanup() {
    rm -f -- "$work"/member-*.img "$work"/super.txt "$work"/chunks.txt
    rmdir -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

check_pool() {
    local profile=$1 count=$2 i image uuid="" id label type
    local -a members=()
    local -A member_ids=()
    for ((i=1; i<=count; i++)); do
        image="$work/member-$i.img"
        [[ ! -e $image && ! -L $image ]]
        truncate -s 2G -- "$image"
        [[ -f $image && ! -L $image ]]
        members+=("$image")
    done
    # Fresh sparse images need neither force nor discard.
    mkfs.btrfs -K -L General_Storage -m "$profile" -d "$profile" "${members[@]}"
    for image in "${members[@]}"; do
        type=$(blkid -p -s TYPE -o value "$image")
        label=$(blkid -p -s LABEL -o value "$image")
        id=$(blkid -p -s UUID -o value "$image")
        [[ $type == btrfs && $label == General_Storage ]]
        [[ $id =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]
        if [[ -z $uuid ]]; then uuid=$id; fi
        [[ $id == "$uuid" ]]
        btrfs inspect-internal dump-super "$image" >"$work/super.txt"
        awk -v uuid="$uuid" -v count="$count" '
            $1 == "fsid" && $2 == uuid { fsid = 1 }
            $1 == "num_devices" && $2 == count { devices = 1 }
            $1 == "label" && $2 == "General_Storage" { label = 1 }
            END { exit !(fsid && devices && label) }
        ' "$work/super.txt"
        id=$(awk '$1 == "dev_item.uuid" { print $2 }' "$work/super.txt")
        [[ -n $id && $id != "$uuid" && ! -v 'member_ids[$id]' ]]
        member_ids[$id]=1
    done
    # Supply every member explicitly, with no automatic device discovery.
    btrfs inspect-internal dump-tree --noscan -t chunk "${members[@]}" >"$work/chunks.txt"
    for type in DATA METADATA; do
        grep -Eq "type[[:space:]]+${type}\\|${profile^^}([[:space:]]|$)" "$work/chunks.txt"
    done
    printf '%s with %d sparse members passed\n' "$profile" "$count"
    rm -f -- "${members[@]}"
}

check_pool raid1 2
check_pool raid1 3
check_pool raid10 4
