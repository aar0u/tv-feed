#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
: "${sdk:?Set ANDROID_HOME to an Android SDK}"
platform=${ANDROID_PLATFORM:-$(printf '%s\n' "$sdk"/platforms/android-* | sort -V | tail -1)}
tools=${ANDROID_BUILD_TOOLS:-$(printf '%s\n' "$sdk"/build-tools/* | sort -V | tail -1)}
out=$(mktemp -d "${TMPDIR:-/tmp}/tvfeed-build.XXXXXXXX")
mkdir -p "$out/classes" "$out/dex"
cp -R assets "$out/assets"
cp -- defaults.json "$out/assets/"

"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -cp "$platform/android.jar" \
  -d "$out/classes" src/io/github/tvfeed/*.java android/io/github/tvfeed/*.java
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" cf "$out/classes.jar" -C "$out/classes" .
"$tools/d8" --min-api 26 --lib "$platform/android.jar" --output "$out/dex" "$out/classes.jar"
"$tools/aapt2" link -I "$platform/android.jar" --manifest "${ANDROID_MANIFEST:-AndroidManifest.xml}" \
  -A "$out/assets" -o "$out/unaligned.apk"
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" uf "$out/unaligned.apk" -C "$out/dex" classes.dex
"$tools/zipalign" -f 4 "$out/unaligned.apk" "$out/tvfeed-unsigned.apk"
printf '%s\n' "$out/tvfeed-unsigned.apk"
