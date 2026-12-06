#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

here=$(cd -- "$(dirname -- "$0")" && pwd)
out=$(realpath -m "${1:?Usage: prepare.sh new-input-directory (Linux arm64)}")
[[ $(uname -s)-$(uname -m) == Linux-aarch64 ]] || { echo 'Guest preparation needs Linux arm64' >&2; exit 1; }
mkdir -- "$out"
cd "$out"
mkdir input rootfs apkhost images fixture
root=()
if (( EUID != 0 )); then root=(sudo -n); fi

fetch() {
    local url=$1 digest=$2 output=$3
    curl -fsSL --proto '=https' --max-time 90 "$url" -o "$output"
    printf '%s  %s\n' "$digest" "$output" | sha256sum --check
}

rvvm=abb3ace2cd5a8ed7be00394212551abd630745e1
base=https://dl-cdn.alpinelinux.org/alpine/v3.23
image=alpine-minirootfs-3.23.8-riscv64.tar.gz
fetch "https://codeload.github.com/LekKit/RVVM/tar.gz/$rvvm" \
    edcfecc27461ee1caf5058802939cdabc8d50e4d45438532631b67098509bbd4 rvvm.tar.gz
fetch "$base/releases/riscv64/$image" \
    8d811b1aff11a6e40433c219142e06496a4f92dd06d86eefca58f62602ce3f24 "input/$image"
fetch "$base/main/aarch64/apk-tools-static-3.0.9-r0.apk" \
    5297264f149a36560c404ac6d4428508c37ca2629140de91b2f832cfc2c98e21 input/apk-tools-static.apk
fetch "$base/main/riscv64/linux-lts-6.18.65-r0.apk" \
    b49f3c535c965f0c790bbdb2066e649447982d3ec97c6ba93bcae50d7ec9b63a input/linux-lts.apk
fetch "$base/main/riscv64/opensbi-1.7-r0.apk" \
    d0794002fd39d2fe3637e4448d0829e961ccfc2b50dd55280bcfb87536cad5b8 input/opensbi.apk

tar -xzf "input/$image" --no-same-owner -C rootfs
apktar=(tar --warning=no-unknown-keyword --ignore-zeros)
"${apktar[@]}" -xf input/apk-tools-static.apk -C apkhost sbin/apk.static
apk=$out/apkhost/sbin/apk.static
"$apk" --keys-dir "$out/rootfs/etc/apk/keys" verify input/linux-lts.apk input/opensbi.apk
"${root[@]}" "$apk" --root "$out/rootfs" --arch riscv64 --no-scripts --no-cache --repositories-file /dev/null \
    "-X$base/main" "-X$base/community" add nodejs=24.22.3-r0 npm=11.11.0-r0
"${apktar[@]}" -xOf input/linux-lts.apk boot/vmlinuz-lts | gzip -dc > images/kernel.bin
"${apktar[@]}" -xOf input/opensbi.apk usr/share/opensbi/generic/firmware/fw_jump.bin > images/firmware.bin

mkdir fixture/package
printf '%s\n' '{"name":"lumynoid-fixture","version":"1.0.0","main":"index.js"}' > fixture/package/package.json
printf '%s\n' 'module.exports = "lumynoid-offline-ok";' > fixture/package/index.js
tar --sort=name --mtime=@0 --numeric-owner --owner=0 --group=0 -C fixture -cf - package | gzip -n > fixture.tgz
"${root[@]}" install -D -m0755 "$here/guest-init" rootfs/init
"${root[@]}" install -D -m0444 "$here/../userland-spike/npm-fixture.sh" rootfs/probe/npm-fixture.sh
"${root[@]}" install -m0444 fixture.tgz rootfs/probe/lumynoid-fixture.tgz
(cd rootfs && "${root[@]}" find . -xdev -print0 | sort -z | "${root[@]}" cpio --quiet --null -o -H newc --owner=0:0 | gzip -n -1) \
    > images/initramfs.gz

{
    printf 'Component\tVersion\tCorresponding source and packaging recipe\n'
    printf 'RVVM\t%s\thttps://github.com/LekKit/RVVM/tree/%s\n' "$rvvm" "$rvvm"
    printf 'linux-lts\t6.18.65-r0\thttps://gitlab.alpinelinux.org/alpine/aports/-/tree/eb378b0757f36fcd639876eacb9315ef2cb9c075/main/linux-lts\n'
    printf 'opensbi\t1.7-r0\thttps://gitlab.alpinelinux.org/alpine/aports/-/tree/eec9e28336c49b027111785d50fed1a04fe01b02/main/opensbi\n'
    awk -F: '/^P:/{p=$2} /^V:/{v=$2} /^o:/{o=$2} /^c:/{c=$2} /^$/{
        if (p != "" && c != "") printf "%s\t%s\thttps://gitlab.alpinelinux.org/alpine/aports/-/tree/%s/%s/%s\n", p,v,c,(o == "npm" ? "community" : "main"),o
        p=v=o=c=""
    }' rootfs/lib/apk/db/installed
} > guest-sources.tsv
sha256sum rvvm.tar.gz images/*.bin images/initramfs.gz guest-sources.tsv > SHA256SUMS
