#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(cd -- "$here/../../.." && pwd)
payload=$(realpath "${1:?Usage: package.sh v0.3-runner.apk receipt-origin output-directory}")
origin=${2:?Pass a controlled HTTPS origin and fixture prefix}
out=$(realpath -m "${3:?Pass an output directory}")
[[ $origin =~ ^https://[a-z0-9-]+\.trycloudflare\.com/[a-f0-9]{32}$ ]] || exit 2
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}
bt=$sdk/build-tools/37.0.0
platform=$sdk/platforms/android-37.0/android.jar
printf '%s  %s\n' 2d9092564cc8f6f4cc7a52ca9149e11326f2b3963c98e279470967cf23f2352e "$payload" | sha256sum -c
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work"/{assets,classes} "$out"
(cd "$work" && unzip -q "$payload" 'lib/arm64-v8a/*.so' 'assets/rootfs.tar.gz')
install -m 0644 "$here/fixture.js" "$work/assets/fixture.js"
printf '%s' "$origin" > "$work/assets/receipt-origin.txt"
javac --release 17 -encoding UTF-8 -cp "$platform" -d "$work/classes" "$here/ApprovalActivity.java"
mapfile -d '' classes < <(find "$work/classes" -type f -name '*.class' -print0)
"$bt/d8" --lib "$platform" --min-api 29 --output "$work" "${classes[@]}"
"$bt/aapt2" link -I "$platform" --manifest "$here/AndroidManifest.xml" -A "$work/assets" -o "$work/unsigned.apk"
(cd "$work" && zip -q -0 unsigned.apk classes.dex lib/arm64-v8a/*.so)
"$bt/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
apk=$out/lumynoid-proot-approval.apk
"$bt/apksigner" sign --ks "$repo/app/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false --out "$apk" "$work/aligned.apk"
"$bt/apksigner" verify --print-certs "$apk"
"$bt/zipalign" -c -P 16 4 "$apk"
sha256sum "$apk"
