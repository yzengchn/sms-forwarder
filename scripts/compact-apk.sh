#!/usr/bin/env bash
# Build a minified personal APK compatible with the local debug signing key.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$(sed -n 's/^sdk.dir=//p' local.properties)}}
tools="$sdk/build-tools/${BUILD_TOOLS_VERSION:-34.0.0}"
out=app/build/outputs/apk/compact
key="${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore"
./gradlew :app:assembleRelease :app:validateSigningDebug "$@"
mkdir -p "$out"
work=$(mktemp -d)
trap 'rm -f "$work/optimized.apk" "$work/aligned.apk"; rmdir "$work"' EXIT
"$tools/aapt2" optimize --collapse-resource-names --deduplicate-entry-values \
    --enable-sparse-encoding -o "$work/optimized.apk" \
    app/build/outputs/apk/release/app-release-unsigned.apk
"$tools/zipalign" -f 4 "$work/optimized.apk" "$work/aligned.apk"
apk="$out/sms-forwarder-compact.apk"
"$tools/apksigner" sign --ks "$key" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v1-signing-enabled false --v4-signing-enabled false \
    --out "$apk" "$work/aligned.apk"
"$tools/apksigner" verify "$apk"
"$tools/zipalign" -c 4 "$apk"
wc -c "$apk"
