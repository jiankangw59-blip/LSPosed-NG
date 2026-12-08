#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${1:-$ROOT_DIR/dist/dex}"
BUILD_DIR="$ROOT_DIR/java/build"

ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$ANDROID_SDK" ]]; then
  echo "ANDROID_HOME / ANDROID_SDK_ROOT is not set" >&2
  exit 1
fi

ANDROID_JAR="$(ls -1 "$ANDROID_SDK"/platforms/android-*/android.jar | sort -V | tail -n 1)"
D8_BIN="$(ls -1 "$ANDROID_SDK"/build-tools/*/d8 | sort -V | tail -n 1)"

echo "Using android.jar: $ANDROID_JAR"
echo "Using d8:          $D8_BIN"

rm -rf "$BUILD_DIR"
mkdir -p \
  "$BUILD_DIR/core" "$BUILD_DIR/dex_core" \
  "$BUILD_DIR/api82" "$BUILD_DIR/dex_api82" \
  "$BUILD_DIR/api100" "$BUILD_DIR/dex_api100" \
  "$BUILD_DIR/api102" "$BUILD_DIR/dex_api102" \
  "$OUT_DIR"

# 1. framework-core.dex (shared base)
find "$ROOT_DIR/java/core" -name "*.java" > "$BUILD_DIR/core.sources"
javac --release 11 -classpath "$ANDROID_JAR" -d "$BUILD_DIR/core" @"$BUILD_DIR/core.sources"
jar cf "$BUILD_DIR/core.jar" -C "$BUILD_DIR/core" .
"$D8_BIN" --release --min-api 28 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex_core" "$BUILD_DIR/core.jar"
mv "$BUILD_DIR/dex_core/classes.dex" "$OUT_DIR/framework-core.dex"

# 2. framework-api82.dex (Legacy Xposed API 82)
find "$ROOT_DIR/java/api82" -name "*.java" > "$BUILD_DIR/api82.sources"
javac --release 11 -classpath "$ANDROID_JAR:$BUILD_DIR/core" -d "$BUILD_DIR/api82" @"$BUILD_DIR/api82.sources"
jar cf "$BUILD_DIR/api82.jar" -C "$BUILD_DIR/api82" .
"$D8_BIN" --release --min-api 28 --lib "$ANDROID_JAR" --classpath "$BUILD_DIR/core.jar" \
  --output "$BUILD_DIR/dex_api82" "$BUILD_DIR/api82.jar"
mv "$BUILD_DIR/dex_api82/classes.dex" "$OUT_DIR/framework-api82.dex"

# 3. framework-api100.dex (Modern Xposed API 100 — isolated child CL)
find "$ROOT_DIR/java/api100" -name "*.java" > "$BUILD_DIR/api100.sources"
javac --release 11 -classpath "$ANDROID_JAR:$BUILD_DIR/core" -d "$BUILD_DIR/api100" @"$BUILD_DIR/api100.sources"
jar cf "$BUILD_DIR/api100.jar" -C "$BUILD_DIR/api100" .
"$D8_BIN" --release --min-api 28 --lib "$ANDROID_JAR" --classpath "$BUILD_DIR/core.jar" \
  --output "$BUILD_DIR/dex_api100" "$BUILD_DIR/api100.jar"
mv "$BUILD_DIR/dex_api100/classes.dex" "$OUT_DIR/framework-api100.dex"

# 4. framework-api102.dex (Modern Xposed API 101 & 102 — isolated child CL)
find "$ROOT_DIR/java/api102" -name "*.java" > "$BUILD_DIR/api102.sources"
javac --release 11 -classpath "$ANDROID_JAR:$BUILD_DIR/core" -d "$BUILD_DIR/api102" @"$BUILD_DIR/api102.sources"
jar cf "$BUILD_DIR/api102.jar" -C "$BUILD_DIR/api102" .
"$D8_BIN" --release --min-api 28 --lib "$ANDROID_JAR" --classpath "$BUILD_DIR/core.jar" \
  --output "$BUILD_DIR/dex_api102" "$BUILD_DIR/api102.jar"
mv "$BUILD_DIR/dex_api102/classes.dex" "$OUT_DIR/framework-api102.dex"

ls -lh "$OUT_DIR"/framework-*.dex
