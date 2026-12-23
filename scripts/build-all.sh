#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$ROOT_DIR/dist"
JNI_DIR="$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a"

mkdir -p "$DIST_DIR" "$JNI_DIR"

echo "==> [1/4] Testing & building ard-host (release)..."
cd "$ROOT_DIR"
git submodule update --init --recursive
cargo test -p ard-proto
cargo build -p ard-host --release
cp "$ROOT_DIR/target/release/ard-host" "$DIST_DIR/ard-host.tmp"
mv -f "$DIST_DIR/ard-host.tmp" "$DIST_DIR/ard-host"
if [[ -d "$HOME/.local/bin" ]]; then
  cp "$DIST_DIR/ard-host" "$HOME/.local/bin/ard-host.tmp"
  mv -f "$HOME/.local/bin/ard-host.tmp" "$HOME/.local/bin/ard-host"
fi

echo "==> [2/4] Building ard-android-core for aarch64-linux-android..."
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d "$HOME/Android/Sdk/ndk"/* 2>/dev/null | sort -V | tail -n1)}"
if [[ -z "${NDK_DIR:-}" || ! -d "$NDK_DIR" ]]; then
  echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME." >&2
  exit 1
fi
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android29-clang"
export CC_aarch64_linux_android="$TOOLCHAIN/aarch64-linux-android29-clang"
export AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar"

cargo build -p ard-android-core --target aarch64-linux-android --release
cp "$ROOT_DIR/target/aarch64-linux-android/release/libard_core.so" "$JNI_DIR/libard_core.so"

echo "==> [3/4] Cleaning Rust target/ cache..."
cargo clean

echo "==> [4/4] Building Android APK..."
GRADLE_BIN="${GRADLE_BIN:-$(find "$HOME/.gradle/wrapper/dists" -maxdepth 5 -name "gradle" -type f 2>/dev/null | sort -V | tail -n1)}"
if [[ -z "${GRADLE_BIN:-}" ]]; then
  GRADLE_BIN="gradle"
fi
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
cd "$ROOT_DIR/android"
"$GRADLE_BIN" --no-daemon assembleRelease
APP_VER=$(grep -E 'versionName\s*=' "$ROOT_DIR/android/app/build.gradle.kts" | head -n1 | sed -E 's/.*"([^"]+)".*/\1/')
APK_NAME="ard-client-v${APP_VER:-0.5.1}.apk"
cp "$ROOT_DIR/android/app/build/outputs/apk/release/app-release.apk" "$DIST_DIR/$APK_NAME"
cp "$ROOT_DIR/android/app/build/outputs/apk/release/app-release.apk" "$DIST_DIR/ard-client.apk"

echo "==> Build complete!"
echo "    Host binary : $DIST_DIR/ard-host"
echo "    Android APK : $DIST_DIR/$APK_NAME"

if [[ "${1:-}" == "--install" ]]; then
  echo "==> Installing APK to connected ADB device..."
  adb install -r "$DIST_DIR/$APK_NAME"
elif [[ "${1:-}" == "--push" ]]; then
  echo "==> Pushing $APK_NAME to tablet Download/..."
  adb push "$DIST_DIR/$APK_NAME" "/sdcard/Download/$APK_NAME"
fi
