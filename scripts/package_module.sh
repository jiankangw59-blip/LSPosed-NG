#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$(cd "${1:-$ROOT_DIR/dist}" && pwd)"
STAGE_DIR="$DIST_DIR/stage"
ZIP_OUT="$DIST_DIR/LSPosed-NG-v3.0.0-arm64-v8a-release.zip"

rm -rf "$STAGE_DIR" "$ZIP_OUT"
mkdir -p "$STAGE_DIR/webroot" "$STAGE_DIR/bin/arm64-v8a" "$STAGE_DIR/lib/arm64-v8a"

# Module scripts & metadata
cp -r "$ROOT_DIR/module/"* "$STAGE_DIR/"
# KernelSU / APatch WebUI
cp -r "$ROOT_DIR/webui/"* "$STAGE_DIR/webroot/"
# Decoupled DEXes (Core + API 82 + API 100 + API 101/102)
cp "$DIST_DIR/dex/framework-core.dex" "$STAGE_DIR/"
cp "$DIST_DIR/dex/framework-api82.dex" "$STAGE_DIR/"
cp "$DIST_DIR/dex/framework-api100.dex" "$STAGE_DIR/"
cp "$DIST_DIR/dex/framework-api102.dex" "$STAGE_DIR/"
# Pure-native Rust binaries
cp "$DIST_DIR/rust/arm64-v8a/lspd" "$STAGE_DIR/bin/arm64-v8a/"
cp "$DIST_DIR/rust/arm64-v8a/lspctl" "$STAGE_DIR/bin/arm64-v8a/"
# Slim C++ native libraries & dex2oat wrapper
cp "$DIST_DIR/native/arm64-v8a/libzygisk_loader.so" "$STAGE_DIR/lib/arm64-v8a/"
cp "$DIST_DIR/native/arm64-v8a/liblspd_bridge.so" "$STAGE_DIR/lib/arm64-v8a/"
cp "$DIST_DIR/native/arm64-v8a/libpreload.so" "$STAGE_DIR/lib/arm64-v8a/"
cp "$DIST_DIR/native/arm64-v8a/dex2oat_wrapper" "$STAGE_DIR/bin/arm64-v8a/"

(
  cd "$STAGE_DIR"
  find . -type f ! -name "*.sha256" -print0 | sort -z | while IFS= read -r -d '' f; do
    sha256sum "${f#./}" | awk '{print $1}' > "${f}.sha256"
  done
  zip -r9 "$ZIP_OUT" .
)

echo "Packaged flashable module: $ZIP_OUT"
ls -lh "$ZIP_OUT"
