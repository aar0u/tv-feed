#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

out=$(mktemp -d "${TMPDIR:-/tmp}/tvfeed-jar.XXXXXXXX")
mkdir -p "$out/classes"
json="$out/json.jar"
if [[ -n ${JSON_JAR:-} ]]; then
  cp -- "$JSON_JAR" "$json"
else
  curl --fail --silent --show-error --location --connect-timeout 10 --max-time 45 --retry 2 \
    https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar -o "$json"
fi
printf '%s  %s\n' 3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796 "$json" \
  | sha256sum --check --status
bash scripts/spider-assets.sh "$out/assets"

javac --release 8 -cp "$json" -d "$out/classes" src/io/github/tvfeed/*.java cli/io/github/tvfeed/*.java
(cd "$out/classes" && jar xf "$json" org)
jar cfe "$out/tv-feed.jar" io.github.tvfeed.Main -C "$out/classes" . -C "$out/assets" .
printf '%s\n' "$out/tv-feed.jar"
