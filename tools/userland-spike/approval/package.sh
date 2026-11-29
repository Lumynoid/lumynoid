#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(cd -- "$here/../../.." && pwd)
payload=$(realpath "${1:?Usage: package.sh v0.3-runner.apk https-origin wss-origin undici.tgz output-directory}")
https_origin=${2:?Pass a controlled HTTPS origin and fixture prefix}
wss_origin=${3:?Pass a controlled WebSocket origin and fixture prefix using https://}
undici=$(realpath "${4:?Pass the pinned Undici tarball}")
out=$(realpath -m "${5:?Pass an output directory}")
for origin in "$https_origin" "$wss_origin"; do
    [[ $origin =~ ^https://[a-z0-9-]+\.trycloudflare\.com/[a-f0-9]{32}$ ]] || exit 2
done
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}
bt=$sdk/build-tools/37.0.0
platform=$sdk/platforms/android-37.0/android.jar
printf '%s  %s\n' 2d9092564cc8f6f4cc7a52ca9149e11326f2b3963c98e279470967cf23f2352e "$payload" | sha256sum -c
[[ $(openssl dgst -sha512 -binary "$undici" | base64 -w0) == \
    EvRlUt/QqAEvXdQeRMYUfwOQsfzpDztykrG2owGEE/rBOBoYv9uF39ZzsNDh4lTFHhTr2XOZjKkYgueD12ZmGA== ]]
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work"/{assets,classes} "$out"
(cd "$work" && unzip -q "$payload" 'lib/arm64-v8a/*.so' 'assets/rootfs.tar.gz')
mkdir -p "$work/transport/undici"
tar -xzf "$undici" --strip-components=1 --no-same-owner --no-same-permissions -C "$work/transport/undici"
install -m 0644 "$here/fixture.js" "$here/node-transport.js" "$work/transport/"
tar -C "$work/transport" -czf "$work/assets/transport.tar.gz" fixture.js node-transport.js undici
printf '%s\n%s\n' "$https_origin" "$wss_origin" > "$work/assets/receipt-origins.txt"
javac --release 17 -encoding UTF-8 -cp "$platform" -d "$work/classes" \
    "$here/ApprovalActivity.java" "$here/TransportBroker.java"
mapfile -d '' classes < <(find "$work/classes" -type f -name '*.class' -print0)
"$bt/d8" --lib "$platform" --min-api 29 --output "$work" "${classes[@]}"
"$bt/aapt2" link -I "$platform" --manifest "$here/AndroidManifest.xml" -A "$work/assets" -o "$work/unsigned.apk"
(cd "$work" && zip -q -0 unsigned.apk classes.dex lib/arm64-v8a/*.so)
"$bt/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
apk=$out/lumynoid-proot-transport.apk
"$bt/apksigner" sign --ks "$repo/app/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false --out "$apk" "$work/aligned.apk"
"$bt/apksigner" verify --print-certs "$apk"
"$bt/zipalign" -c -P 16 4 "$apk"
sha256sum "$apk"
