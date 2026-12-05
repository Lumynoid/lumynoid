#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

file_storage=false
if [[ ${1:-} == --file ]]; then
    file_storage=true
    shift
fi
if (( $# < 2 || $# > 3 )) || [[ $file_storage == true && $# -ne 2 ]]; then
    printf 'Usage: %s [--file] <native-jni-arm64-dir> <pinned-rootfs.tar.gz> [keyring-musl.tgz]\n' "$0" >&2
    exit 2
fi

here=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(cd -- "$here/../../.." && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
stage_flags=()
version_flags=()
script=probe.cjs
apk=lumynoid-6.10-keyring-spike-v2.apk
if [[ $file_storage == true ]]; then
    stage_flags=(--file-only)
    version_flags=(--replace-version --version-code 3 --version-name 0.3)
    script=file-probe.cjs
    apk=lumynoid-6.10-file-spike-v3.apk
fi
python3 "$here/stage_elf.py" "${stage_flags[@]}" "$repo/userland/src/main/assets/lumynoid-userland.properties" "$work" "$@"

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME or ANDROID_SDK_ROOT to the Android SDK directory}}
bt=$sdk/build-tools/37.0.0
platform=$sdk/platforms/android-37.0/android.jar
out=$repo/build/diagnostics/isolated-linux-keyring

mkdir -p "$work/classes"
cp -- "$here/$script" "$work/assets/probe.cjs"
printf 'package dev.lusalhi.lumynoid.keyringspike;\nfinal class ProbeBuild { static final boolean FILE_STORAGE = %s; }\n' \
    "$file_storage" > "$work/ProbeBuild.java"
javac --release 17 -encoding UTF-8 -cp "$platform" -d "$work/classes" \
    "$here/ProbeActivity.java" "$work/ProbeBuild.java"
shopt -s globstar nullglob
"$bt/d8" --lib "$platform" --min-api 29 --output "$work" "$work"/classes/**/*.class
"$bt/aapt2" link -I "$platform" --manifest "$here/AndroidManifest.xml" -A "$work/assets" \
    "${version_flags[@]}" -o "$work/unsigned.apk"
permissions=$("$bt/aapt2" dump permissions "$work/unsigned.apk")
if [[ $permissions != 'package: dev.lusalhi.lumynoid.keyringspike' ]]; then
    printf 'Unexpected diagnostic package or declared permissions:\n%s\n' "$permissions" >&2
    exit 1
fi
# The diagnostic extracts its native libraries at install time; compress the APK on disk.
(cd "$work" && zip -q -6 unsigned.apk classes.dex lib/arm64-v8a/*.so)
"$bt/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$bt/apksigner" sign --ks "$repo/app/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false \
    --out "$work/$apk" "$work/aligned.apk"
(cd "$work" && sha256sum "$apk" > "$apk.sha256")
mkdir -p "$out"
mv -- "$work/$apk" "$work/$apk.sha256" "$out/"
mv -- "$work/provenance.json" "$out/$apk.provenance.json"
printf '%s\n' "$out/$apk"
