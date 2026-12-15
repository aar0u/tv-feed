#!/usr/bin/env bash
set -euo pipefail

usage() {
    printf 'Usage: %s [native|android]\n' "${0##*/}"
    printf 'Build into RAMDISK_DIR (default: current directory).\n'
}

if (( $# > 1 )); then
    usage >&2
    exit 2
fi

case "${1-native}" in
    native)
        target_os="$(go env GOHOSTOS)"
        target_arch="$(go env GOHOSTARCH)"
        name=tv
        ;;
    android)
        target_os=android
        target_arch=arm64
        name=tv-android-arm64
        ;;
    -h|--help)
        usage
        exit 0
        ;;
    *)
        usage >&2
        exit 2
        ;;
esac

out_dir="$(CDPATH= cd -- "${RAMDISK_DIR:-.}" && pwd)"
out="$out_dir/$name"
CDPATH= cd -- "$(dirname -- "$0")"
printf 'Building tv for %s/%s...\n' "$target_os" "$target_arch"
# -s -w drop the symbol table and DWARF info (30-50% smaller, only debugging is affected);
# -trimpath removes local file system paths from the binary.
GOOS="$target_os" GOARCH="$target_arch" CGO_ENABLED=0 \
    go build -ldflags="-s -w" -trimpath -o "$out" .
printf 'Build successful: %s\n' "$out"
if [[ "$target_os" == android ]]; then
    printf 'Upload to Termux: scp %q termux:/data/data/com.termux/files/home/tv\n' "$out"
fi
