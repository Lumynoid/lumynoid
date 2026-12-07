#!/usr/bin/env bash
# Build the glibc (Debian stable arm64 minbase) rootfs. Needs mmdebstrap, sudo (or root), curl and, off arm64, qemu-user-static.
# Usage: build-debian-rootfs.sh output-directory
# Set LUMYNOID_ROOTFS_UPDATE=1 to rewrite debian-packages.tsv and print the metadata for lumynoid-userland-glibc.properties.
set -euo pipefail
export LC_ALL=C
umask 022

here=$(cd -- "$(dirname -- "$0")" && pwd)
out=$(realpath -m "${1:?Usage: build-debian-rootfs.sh output-directory}")
metadata=$here/../../userland/src/main/assets/lumynoid-userland-glibc.properties
lock=$here/debian-inputs.lock
packages_lock=$here/debian-packages.tsv
property() { sed -n "s/^$2=//p" "$1"; }
asset=$(property "$metadata" asset)
snapshot=$(property "$lock" snapshot)
suite=$(property "$lock" suite)
epoch=$(property "$lock" epoch)
mkdir -p "$out"
as_root=()
if (( EUID != 0 )); then as_root=(sudo -n); fi
work=$(mktemp -d)
chmod 755 "$work" # mmdebstrap's apt runs as _apt and must read the keyring.
trap '"${as_root[@]}" rm -rf -- "$work"' EXIT

curl --fail --silent --show-error --location --output "$work/keyring.deb" "$(property "$lock" keyring_url)"
printf '%s  %s\n' "$(property "$lock" keyring_sha256)" "$work/keyring.deb" | sha256sum --check --status
dpkg-deb --fsys-tarfile "$work/keyring.deb" | tar --extract --directory "$work" ./usr/share/keyrings/debian-archive-keyring.pgp
cp -- "$work/usr/share/keyrings/debian-archive-keyring.pgp" "$work/keyring.gpg"
chmod 644 "$work/keyring.gpg"

# Smaller installs, and the same policy for packages added later: no documentation, manuals or translations.
dpkg_options=(
    force-unsafe-io
    'path-exclude=/usr/share/doc/*'
    'path-include=/usr/share/doc/*/copyright'
    'path-exclude=/usr/share/man/*'
    'path-exclude=/usr/share/info/*'
    'path-exclude=/usr/share/lintian/*'
    'path-exclude=/usr/share/locale/*'
    'path-include=/usr/share/locale/locale.alias'
)
mmdebstrap_dpkg=()
for option in "${dpkg_options[@]}"; do mmdebstrap_dpkg+=("--dpkgopt=$option"); done
printf '%s\n' "${dpkg_options[@]}" > "$work/dpkg-lumynoid"
# Run inside the chroot, before the package lists are cleaned: one line per installed package with the digest apt verified.
cat > "$work/provenance.sh" <<'HOOK'
#!/bin/sh
set -eu
dpkg-query -W -f '${Package}\t${Version}\t${Architecture}\n' | while IFS="$(printf '\t')" read -r name version arch; do
    digest=$(apt-cache show "$name:$arch=$version" | sed -n 's/^SHA256: //p' | head -n 1)
    printf '%s\t%s\t%s\n' "$name" "$version" "$digest"
done | sort > /tmp/lumynoid-packages.tsv
HOOK
chmod 755 "$work/provenance.sh"

export SOURCE_DATE_EPOCH=$epoch
"${as_root[@]}" env SOURCE_DATE_EPOCH="$epoch" mmdebstrap --mode=root --variant=minbase --architectures=arm64 \
    --format=directory --skip=output/dev \
    "${mmdebstrap_dpkg[@]}" \
    --customize-hook="upload $work/provenance.sh /tmp/lumynoid-provenance.sh" \
    --customize-hook='chroot "$1" sh /tmp/lumynoid-provenance.sh' \
    --customize-hook="download /tmp/lumynoid-packages.tsv $work/packages.tsv" \
    --customize-hook='rm -f "$1/tmp/lumynoid-provenance.sh" "$1/tmp/lumynoid-packages.tsv"' \
    "$suite" "$work/root" \
    "deb [signed-by=$work/keyring.gpg] https://snapshot.debian.org/archive/debian/$snapshot/ $suite main"

# Configuration that must not depend on the build host. Android has no resolv.conf, so the guest ships its own.
root=$work/root
"${as_root[@]}" bash -euo pipefail -c '
    root=$1
    rm -f -- "$root/etc/dpkg/dpkg.cfg.d/99mmdebstrap"
    install -m 644 "$3" "$root/etc/dpkg/dpkg.cfg.d/lumynoid"
    rm -f -- "$root/etc/apt/sources.list" "$root/etc/resolv.conf" "$root/etc/hostname" "$root/etc/hosts"
    rm -rf -- "$root/var/lib/apt/lists" "$root/var/cache/apt" "$root/tmp/"* "$root/var/tmp/"*
    mkdir -p "$root/var/lib/apt/lists/partial" "$root/var/cache/apt/archives/partial" "$root/workspace"
    cat > "$root/etc/apt/sources.list.d/debian.sources" <<SOURCES
Types: deb
URIs: http://deb.debian.org/debian
Suites: $2 $2-updates
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp

Types: deb
URIs: http://deb.debian.org/debian-security
Suites: $2-security
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp
SOURCES
    cat > "$root/etc/apt/apt.conf.d/99lumynoid" <<APT
APT::Sandbox::User "root";
APT::Install-Recommends "false";
APT::Install-Suggests "false";
Acquire::Languages "none";
Dpkg::Use-Pty "0";
APT
    printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > "$root/etc/resolv.conf"
    printf "lumynoid\n" > "$root/etc/hostname"
    printf "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n" > "$root/etc/hosts"
    chmod 644 "$root/etc/resolv.conf" "$root/etc/hostname" "$root/etc/hosts"
    chmod 1777 "$root/tmp" "$root/var/tmp"
' bash "$root" "$suite" "$work/dpkg-lumynoid"

# The same package set, versions and digests every time.
if [[ ${LUMYNOID_ROOTFS_UPDATE:-} == 1 ]]; then
    cp -- "$work/packages.tsv" "$packages_lock"
else
    diff -u "$packages_lock" "$work/packages.tsv"
fi

# The phone extracts with toybox tar: no device nodes and no hard links (Android may refuse link()).
"${as_root[@]}" tar --sort=name --format=gnu --mtime="@$epoch" --clamp-mtime --numeric-owner --owner=0 --group=0 \
    --hard-dereference --exclude=./dev/'*' --directory "$root" --create --file - . | gzip -n > "$work/$asset"
mv -- "$work/$asset" "$out/$asset"
cp -- "$lock" "$packages_lock" "$out/"
size=$(wc -c < "$out/$asset")
digest=$(sha256sum "$out/$asset" | cut -d' ' -f1)
echo "$digest  $out/$asset"
echo "$size bytes"
if [[ ${LUMYNOID_ROOTFS_UPDATE:-} == 1 ]]; then
    echo "size=$size"
    echo "sha256=$digest"
elif [[ $size != "$(property "$metadata" size)" || $digest != "$(property "$metadata" sha256)" ]]; then
    echo "The rootfs does not match $metadata. Rerun with LUMYNOID_ROOTFS_UPDATE=1 after reviewing the change." >&2
    exit 1
fi
