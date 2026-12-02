#!/usr/bin/env bash
set -euo pipefail

SDK="${ANDROID_HOME:-/opt/android-sdk}"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
D8="$SDK/build-tools/35.0.0/d8"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$SCRIPT_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes"

javac --release 17 -cp "$ANDROID_JAR" -d "$BUILD_DIR/classes" "$SCRIPT_DIR/com/minis/AndroidMcp.java"
"$D8" --min-api 29 --lib "$ANDROID_JAR" --output "$BUILD_DIR/android-mcp.jar" "$BUILD_DIR/classes/com/minis/"*.class

cp "$BUILD_DIR/android-mcp.jar" "$SCRIPT_DIR/../../android-mcp.jar"
ls -lh "$SCRIPT_DIR/../../android-mcp.jar"
stat -c '%s bytes' "$SCRIPT_DIR/../../android-mcp.jar"
