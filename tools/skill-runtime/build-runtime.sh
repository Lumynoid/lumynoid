#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
export LC_ALL=C
umask 022

here=$(cd -- "$(dirname -- "$0")" && pwd)
mkdir -p -- "${1:?Usage: build-runtime.sh output-directory android-sdk-directory}"
out=$(cd -- "$1" && pwd -P)
sdk=${2:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}}
ndk=${sdk:?Pass the Android SDK directory}/ndk/28.2.13676358
case "$(uname -s)" in
    Linux) host=linux-x86_64; checksum=(sha256sum) ;;
    Darwin) host=darwin-x86_64; checksum=(shasum -a 256) ;;
    *) printf 'Unsupported native build host: %s\n' "$(uname -s)" >&2; exit 1 ;;
esac
bin=$ndk/toolchains/llvm/prebuilt/$host/bin
if [[ $host == linux-x86_64 && $(uname -m) == aarch64 ]]; then
    # Reuse the pinned Android sysroot and compiler runtime with native host LLVM.
    lld=$(command -v ld.lld || command -v "ld.lld-$(clang -dumpversion | cut -d. -f1)")
    cc=(clang --target=aarch64-linux-android29 --sysroot="$bin/../sysroot"
        -resource-dir="$(realpath "$bin"/../lib/clang/*)" --ld-path="$lld" -rtlib=compiler-rt)
    readelf=$(command -v llvm-readelf || command -v readelf)
else
    cc=("$bin/aarch64-linux-android29-clang")
    readelf=$bin/llvm-readelf
fi
patch=${PATCHELF:-patchelf}
if ! command -v "$patch" >/dev/null || [[ $("$patch" --version) != 'patchelf 0.18.0' ]]; then
    printf 'The Android skill runtime requires patchelf 0.18.0 (set PATCHELF to its path if needed).\n' >&2
    exit 1
fi

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
prefix=$work/termux/data/data/com.termux/files/usr
jni=$work/jni/arm64-v8a
assets=$work/assets/skill-runtime
mkdir -p -- "$work/termux" "$jni" "$assets/notices"

while IFS=$'\t' read -r kind name digest url; do
    file=$work/${url##*/}
    curl -fsSL --proto '=https' --retry 3 --max-time 120 "$url" -o "$file"
    printf '%s  %s\n' "$digest" "$file" | "${checksum[@]}" --check
    case $kind in
        termux) ar p "$file" data.tar.xz | tar -xJf - --no-same-owner --no-same-permissions -C "$work/termux" ;;
        npm) npm_archive=$file ;;
        notice) install -m 0644 "$file" "$assets/notices/$name" ;;
        *) printf 'Unknown runtime input: %s\n' "$kind" >&2; exit 1 ;;
    esac
done < "$here/runtime-inputs.tsv"

stage_elf() {
    local source=$1 name=$2 needed old replacement
    local options=(--page-size 16384 --set-rpath '$ORIGIN')
    if [[ $name == libskill_node.so ]]; then
        options+=(--add-needed libskill_guard.so)
    else
        options+=(--set-soname "$name")
    fi
    needed=$("$readelf" -dW "$source" | awk -F '[][]' '/\(NEEDED\)/ { print $2 }')
    while IFS= read -r old; do
        case $old in ''|libc.so|libm.so|libdl.so) continue ;; esac
        replacement=$(awk -F '\t' -v old="$old" '$1 == old { print $2 }' "$here/runtime-libs.tsv")
        if [[ -z $replacement ]]; then
            printf 'Unexpected Android runtime dependency: %s (%s)\n' "$old" "$source" >&2
            return 1
        fi
        options+=(--replace-needed "$old" "$replacement")
    done <<< "$needed"
    install -m 0755 "$source" "$jni/$name"
    "$patch" "${options[@]}" "$jni/$name"
}
while IFS=$'\t' read -r old name; do
    stage_elf "$prefix/lib/$old" "$name"
done < "$here/runtime-libs.tsv"
stage_elf "$prefix/bin/node" libskill_node.so

flags=(-std=c11 -D_GNU_SOURCE -D_FORTIFY_SOURCE=2 -Wall -Wextra -Werror -O2
    -fPIC -shared -fvisibility=hidden -fstack-protector-strong -Wl,--no-undefined,--strip-all
    -Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384,-z,common-page-size=16384)
for component in launcher guard; do
    "${cc[@]}" "${flags[@]}" -Wl,-soname,"libskill_$component.so" "$here/$component.c" -ldl \
        -o "$jni/libskill_$component.so"
done

for name in c-ares nodejs-lts zlib; do
    install -m 0644 "$prefix/share/doc/$name/copyright" "$assets/notices/$name-LICENSE.txt"
done
install -m 0644 "$prefix/share/icu/79.1/LICENSE" "$assets/notices/libicu-LICENSE.txt"
install -m 0644 "$here/../../LICENSE" "$assets/notices/lumynoid-LICENSE.txt"
install -m 0644 "$here/native-sources.tsv" "$here/runtime-inputs.tsv" "$here/npm-bundler-lock.json" "$assets/notices/"
install -m 0644 "$here/bootstrap.cjs" "$assets/bootstrap.cjs"
python3 "$here/pack-assets.py" "$work" "$npm_archive" "$assets"
(
    cd "$assets"
    "${checksum[@]}" bootstrap.cjs npm-tree.bin > asset-digests.sha256
)

rm -rf -- "$out/jni" "$out/assets"
mv -- "$work/jni" "$work/assets" "$out/"
