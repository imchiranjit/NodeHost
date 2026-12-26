#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK 28.2.13676358}"
toolchain="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
destination="${1:-build/native-terminal/arm64-v8a}"
mkdir -p "$destination"
for target in pty npm; do
  "$toolchain/aarch64-linux-android29-clang" -std=c11 -O2 -Wall -Wextra -Werror \
    -fPIE -pie -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1 \
    "native/terminal/$target.c" -o "$destination/libnh_$target.so"
  sha256sum "$destination/libnh_$target.so"
done
