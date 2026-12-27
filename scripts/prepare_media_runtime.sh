#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
runtime=$(realpath "${1:-build/media-runtime}")
scripts/verify_media_runtime.sh "$runtime"
native=android/app/src/main/jniLibs/arm64-v8a
assets=android/app/src/main/assets/runtime/media
mkdir -p "$native" "$assets/licenses"
install -m 755 "$runtime/arm64-v8a/libffmpeg_exec.so" "$runtime/arm64-v8a/libffprobe_exec.so" "$native"
install -m 644 "$runtime/licenses/"* "$assets/licenses"
install -m 644 "$runtime/manifest.json" "$assets/manifest.json"
