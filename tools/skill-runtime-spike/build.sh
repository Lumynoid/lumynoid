#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

here=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(cd -- "$here/../.." && pwd)
inputs=$(realpath "${1:?Usage: build.sh prepared-input-directory [output-directory]}")
out=$(realpath -m "${2:-$repo/build/diagnostics/skill-runtime-spike}")
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}
bt=$sdk/build-tools/37.0.0
platform=$sdk/platforms/android-37.0/android.jar
ndk=$sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64
apk=$out/lumynoid-6-2-offline-probe.apk
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$out" "$work/source" "$work/app/lib/arm64-v8a" "$work/app/assets" "$work/classes"

(cd "$inputs" && sha256sum --check SHA256SUMS)
tar -xzf "$inputs/rvvm.tar.gz" --no-same-owner --strip-components=1 -C "$work/source"
if [[ $(uname -m) == aarch64 ]]; then
    resource=$(realpath "$ndk"/lib/clang/*)
    clang=$(command -v clang)
    lld=$(command -v ld.lld || command -v "ld.lld-$(clang -dumpversion | cut -d. -f1)")
    printf '#!/usr/bin/env bash\nexec %q --target=aarch64-linux-android29 --sysroot=%q -resource-dir=%q --ld-path=%q -rtlib=compiler-rt "$@"\n' \
        "$clang" "$ndk/sysroot" "$resource" "$lld" > "$work/android-clang"
    chmod +x "$work/android-clang"
    cc=$work/android-clang
    ar=$(command -v llvm-ar)
else
    cc=$ndk/bin/aarch64-linux-android29-clang
    ar=$ndk/bin/llvm-ar
fi
src=$work/source
make -C "$src" -j"${JOBS:-8}" lib "BUILDDIR=$work/rvvm" "CC=$cc" "AR=$ar" \
    USE_LTO=0 USE_LIB=0 USE_LIB_STATIC=1 USE_JIT=0 USE_NET=0 USE_SDL=0 USE_GUI=0 \
    > "$out/native-build.log" 2>&1 || { tail -100 "$out/native-build.log"; exit 1; }
(cd "$inputs"/images && "$cc" -c "$here/boot.S" -o "$work/boot.o")
"$cc" -std=gnu11 -O2 -Wall -Wextra -Werror -fPIE -pie -Wl,-z,max-page-size=16384,-z,noexecstack \
    -I"$src/include" -I"$src/src/devices" -I"$src/src/util" "$here/guest.c" "$work/boot.o" \
    "$work/rvvm/librvvm_static.a" -lm -o "$work/app/lib/arm64-v8a/libskillprobe.so"

javac --release 17 -encoding UTF-8 -cp "$platform" -d "$work/classes" "$here/ProbeActivity.java"
mapfile -d '' classes < <(find "$work/classes" -type f -name '*.class' -print0)
"$bt/d8" --lib "$platform" --min-api 29 --output "$work/app" "${classes[@]}"
"$bt/aapt2" link -I "$platform" --manifest "$here/AndroidManifest.xml" -o "$work/app/unsigned.apk"
cp -- "$src/LICENSE-MPL" "$work/app/assets/RVVM-MPL.txt"
cp -- "$inputs/guest-sources.tsv" "$work/app/assets/guest-sources.tsv"
(cd "$work/app" && zip -q -0 unsigned.apk classes.dex lib/arm64-v8a/libskillprobe.so assets/*)
"$bt/zipalign" -P 16 -f 4 "$work/app/unsigned.apk" "$work/aligned.apk"
"$bt/apksigner" sign --ks "$repo/app/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false --out "$apk" "$work/aligned.apk"
{
    sha256sum -- "$apk"
    cat -- "$inputs/SHA256SUMS"
    "$bt/apksigner" verify --print-certs "$apk"
    "$bt/zipalign" -c -P 16 4 "$apk"
    "$bt/aapt2" dump permissions "$apk"
} | tee "$out/provenance.txt"
