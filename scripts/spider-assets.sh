#!/usr/bin/env bash
set -euo pipefail

assets=$1
revision=15024e6dcbeab440743e389f3a3f01d844638e01
upstream="https://raw.githubusercontent.com/aar0u/CatVodSpiderJS/$revision"
while read -r hash source target; do
  file="$assets/$target"
  mkdir -p "$(dirname -- "$file")"
  if [[ -n ${CATVOD_SOURCE_DIR:-} ]]; then
    git -C "$CATVOD_SOURCE_DIR" show "$revision:$source" > "$file"
  else
    curl --fail --silent --show-error --location --connect-timeout 10 --max-time 60 --retry 2 \
      "$upstream/$source" -o "$file"
  fi
  if ! printf '%s  %s\n' "$hash" "$file" | sha256sum --check --status; then
    printf 'Unexpected contents in %s (%s)\n' "$source" "$revision" >&2
    exit 1
  fi
done <<'ASSETS'
b4716487a460dc8b8fbba47b0e8c63c0333435f81e908fa2a4a79c9a07e29105 js/9anime.js js/9anime.js
a2c1228643546008cfce37f4cff86421f320c6b4aab0a3f0d5dd4e5fd27f43e5 js/hongguo.js js/hongguo.js
0a47804a4664ac6e34e1c8819d67c489bc1a7049ef432799a7c3fc286bd5bd4e js/hongguo_gzip.js js/hongguo_gzip.js
59b0559ed349dc55dbebd14eb071b998cb68ef037eeee31a5aaee8ee7e73afdf proxy/src/config/sites.json sites.json
8b1ba204bb69a0ade2bfcf65ef294a920f6bb361b317dba43c7ef29d96332b9b LICENSE.md licenses/CatVodSpiderJS.md
ASSETS
cp -- "$(dirname -- "$0")/../defaults.json" "$assets/defaults.json"
