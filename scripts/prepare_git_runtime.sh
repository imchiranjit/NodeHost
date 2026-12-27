#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
runtime=$(realpath "${1:-build/git-runtime}")
scripts/verify_git_runtime.sh "$runtime"
native=android/app/src/main/jniLibs/arm64-v8a
assets=android/app/src/main/assets/runtime/git
mkdir -p "$native" "$assets/licenses"
install -m 755 "$runtime/arm64-v8a/libgit_exec.so" "$runtime/arm64-v8a/libgit_remote_https.so" "$native"
install -m 644 "$runtime/licenses/"*.txt "$assets/licenses"
install -m 644 "$runtime/versions.txt" "$assets/versions.txt"
