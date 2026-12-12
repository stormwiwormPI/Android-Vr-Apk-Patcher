#!/usr/bin/env bash
# Rebuilds the two prebuilt runtime assets from source, then builds the APK.
# The assets shipped in app/src/main/assets/phone_openxr_runtime/ were built from an OLDER source
# (no Camera2 hand tracker, no dual-controller JNI), so this MUST be run once for the fixes to ship.
#
# Needs: ANDROID_HOME (platform android-34+ and build-tools with d8), ANDROID_NDK_HOME (r26+),
#        OpenXR headers (OPENXR_INCLUDE = dir containing openxr/openxr.h; they are inside the
#        org.khronos.openxr:openxr_loader_for_android AAR under prefab/modules/headers/include).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/assets/phone_openxr_runtime"
: "${ANDROID_HOME:?}"; : "${ANDROID_NDK_HOME:?}"; : "${OPENXR_INCLUDE:?}"
PLATFORM_JAR="$(ls -d "$ANDROID_HOME"/platforms/android-*/android.jar | sort -V | tail -1)"
D8="$(ls -d "$ANDROID_HOME"/build-tools/*/d8 | sort -V | tail -1)"
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"

# 1) Java bridge -> xr_bridge.dex
tmp="$(mktemp -d)"
javac -source 8 -target 8 -cp "$PLATFORM_JAR" -d "$tmp/classes" "$ROOT/native_runtime/java/com/xrpatcher/runtime/PhoneXrOverlay.java"
"$D8" --min-api 24 --lib "$PLATFORM_JAR" --output "$tmp" $(find "$tmp/classes" -name '*.class')
cp "$tmp/classes.dex" "$OUT/xr_bridge.dex"

# 2) Native hybrid loader/runtime -> libopenxr_loader.so per ABI (16 KB page aligned)
build() { # abi clang-triple
  mkdir -p "$OUT/$1"
  "$TC/$2" -shared -fPIC -std=c++17 -O2 -fvisibility=hidden -I"$OPENXR_INCLUDE" \
    "$ROOT/native_runtime/cpp/phone_openxr_runtime.cpp" -o "$OUT/$1/libopenxr_loader.so" \
    -Wl,-soname,libopenxr_loader.so -Wl,-z,max-page-size=16384 \
    -static-libstdc++ -llog -landroid -lEGL -lGLESv3
}
build arm64-v8a    aarch64-linux-android24-clang++
build armeabi-v7a  armv7a-linux-androideabi24-clang++
build x86_64       x86_64-linux-android24-clang++

# 3) APK (copied to the project root as app-debug.apk by the copyDebugApk task)
cd "$ROOT" && ./gradlew assembleDebug
