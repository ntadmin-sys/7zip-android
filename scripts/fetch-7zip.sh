#!/bin/bash
# Downloads the exact 7-Zip source release this port is built against, verifies it and
# unpacks it to native/src (which native/build_native.sh expects).
set -e

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="${1:-$ROOT/native/src}"
VER=2501
URL="https://www.7-zip.org/a/7z${VER}-src.7z"
SHA256="2aed39b8f1238464475e9de7dda169a5e873a1dc8bbf4f664b943eaba5620181"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "== downloading $URL"
curl -fL --retry 3 -o "$TMP/src.7z" "$URL"

echo "== verifying checksum"
echo "$SHA256  $TMP/src.7z" | sha256sum -c -

echo "== unpacking to $DEST"
mkdir -p "$DEST"
if command -v 7z >/dev/null 2>&1; then
    7z x -y -o"$DEST" "$TMP/src.7z" >/dev/null
elif command -v 7za >/dev/null 2>&1; then
    7za x -y -o"$DEST" "$TMP/src.7z" >/dev/null
else
    echo "需要 7z/7za 才能解压；也可以手动解压到 $DEST" >&2
    exit 1
fi

# 7z2501-src.7z 内是裸目录结构（C/ CPP/ DOC/ ...），直接落在 DEST 下
echo "== done: $DEST"
ls "$DEST" | head
