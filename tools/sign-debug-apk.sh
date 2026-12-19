#!/usr/bin/env bash
# Standalone probes use the same per-user Android debug identity as Gradle.
set -euo pipefail
signer=${1:?Usage: sign-debug-apk.sh apksigner aligned.apk output.apk}
input=${2:?Missing aligned APK}
output=${3:?Missing output APK}
android_home=${ANDROID_USER_HOME:-${ANDROID_SDK_HOME:-$HOME}/.android}
store=$android_home/debug.keystore

if [[ ! -f $store ]]; then
    repo=$(cd -- "$(dirname -- "$0")/.." && pwd)
    "$repo/gradlew" -p "$repo" -q :app:validateSigningDebug >&2
fi

exec "$signer" sign --ks "$store" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false \
    --out "$output" "$input"
