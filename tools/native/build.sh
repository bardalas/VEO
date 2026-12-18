#!/bin/bash
# Builds libveoholes.so (tools/native/veoholes.c) for every ABI the app ships, with the NDK's own clang.
# usage: tools/native/build.sh [path to the NDK]   (default: the newest under the Android SDK)
set -e
cd "$(dirname "$0")/../.."
SDK="${ANDROID_HOME:-${LOCALAPPDATA:-$HOME/AppData/Local}/Android/Sdk}"
NDK="${1:-$(ls -d "$SDK"/ndk/* | sort -V | tail -1)}"
BIN=$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin | head -1)
CLANG="$BIN/clang"; [ -x "$CLANG" ] || CLANG="$BIN/clang.exe"
# the phone and TV ABIs go into every build; the emulator's only into debug ones, like the torrent natives
build() {  # <target triple> <output dir>
  mkdir -p "$2"
  "$CLANG" --target="$1"24 -shared -fPIC -O2 -Wall -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
    -o "$2/libveoholes.so" tools/native/veoholes.c
}
build aarch64-linux-android    app/src/main/jniLibs/arm64-v8a
build armv7a-linux-androideabi app/src/main/jniLibs/armeabi-v7a
build x86_64-linux-android     app/src/debug/jniLibs/x86_64
build i686-linux-android       app/src/debug/jniLibs/x86
ls -la app/src/main/jniLibs/*/libveoholes.so app/src/debug/jniLibs/*/libveoholes.so
