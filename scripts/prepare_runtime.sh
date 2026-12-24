#!/usr/bin/env bash
# Supply a trusted Android/Bionic arm64 PIE Node executable and npm distribution.
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# != 2 ]]; then echo "Usage: ANDROID_NDK_HOME=/path/ndk $0 /path/android-node /path/npm-directory" >&2; exit 64; fi
NODE=$(realpath "$1"); NPM=$(realpath "$2")
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}"
[[ -f "$NODE" && -f "$NPM/bin/npm-cli.js" ]]
readelf -h "$NODE" | grep -q AArch64
readelf -l "$NODE" | grep -q '/system/bin/linker64' || { echo "Expected Android/Bionic dynamic linker" >&2; exit 1; }
TOOLCHAIN=$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d | head -1)
DEST=android/app/src/main/jniLibs/arm64-v8a
mkdir -p "$DEST"
"$TOOLCHAIN/bin/aarch64-linux-android29-clang" -O2 -Wall -Wextra -fPIE -pie -Wl,-z,max-page-size=16384 native/launcher.c -o "$DEST/libnh_launch.so"
install -m 755 "$NODE" "$DEST/libnode_exec.so"
rm -rf android/app/src/main/assets/runtime/npm
mkdir -p android/app/src/main/assets/runtime/npm
cp -RL "$NPM/." android/app/src/main/assets/runtime/npm/
sha256sum "$DEST/libnode_exec.so" "$DEST/libnh_launch.so" > runtime-checksums.txt
echo "Runtime staged. Review Node shared-library requirements, licenses, and 16 KiB ELF alignment before building."
