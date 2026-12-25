#!/usr/bin/env bash
# Pass either the standalone connector or the APK containing it.
set -euo pipefail
if [[ $# != 1 ]]; then
    echo "Usage: $0 /path/to/libcloudflared_exec.so-or-apk" >&2
    exit 64
fi

FILE=$1
if [[ "$FILE" == *.apk ]]; then
    WORK=$(mktemp -d)
    trap 'rm -rf "$WORK"' EXIT
    unzip -p "$FILE" lib/arm64-v8a/libcloudflared_exec.so > "$WORK/libcloudflared_exec.so"
    unzip -p "$FILE" assets/runtime/cloudflared/build.properties > "$WORK/build.properties"
    FILE="$WORK/libcloudflared_exec.so"
    EXPECTED=$(sed -n 's/^sha256=//p' "$WORK/build.properties")
    [[ "$EXPECTED" =~ ^[0-9a-f]{64}$ ]]
    printf '%s  %s\n' "$EXPECTED" "$FILE" | sha256sum --check
fi

export LC_ALL=C
HEADER=$(readelf -hW "$FILE")
PROGRAM=$(readelf -lW "$FILE")
DYNAMIC=$(readelf -dW "$FILE")
grep -Eq 'Class:[[:space:]]+ELF64' <<< "$HEADER"
grep -Eq 'Machine:[[:space:]]+AArch64' <<< "$HEADER"
grep -Eq 'Type:[[:space:]]+DYN' <<< "$HEADER"
grep -Fq '[Requesting program interpreter: /system/bin/linker64]' <<< "$PROGRAM"
grep -Eq '\(FLAGS_1\).*PIE' <<< "$DYNAMIC"
LOAD_COUNT=0
while read -r offset vaddr alignment; do
    (( alignment >= 16384 && (vaddr - offset) % 16384 == 0 ))
    LOAD_COUNT=$((LOAD_COUNT + 1))
done < <(awk '$1 == "LOAD" {print $2, $3, $NF}' <<< "$PROGRAM")
(( LOAD_COUNT > 0 ))

if grep -Eq '\((RPATH|RUNPATH)\)' <<< "$DYNAMIC"; then
    echo "Unexpected ELF library search path" >&2
    exit 1
fi
DEPS=$(sed -n 's/.*(NEEDED).*Shared library: \[\([^]]*\)\].*/\1/p' <<< "$DYNAMIC")
[[ -n "$DEPS" ]]
while read -r dependency; do
    case "$dependency" in
        libc.so|libdl.so|libm.so|liblog.so) ;;
        *) echo "Unexpected Android shared library $dependency" >&2; exit 1 ;;
    esac
done <<< "$DEPS"
printf 'Android ARM64 PIE, /system/bin/linker64, %s 16 KiB-aligned LOAD segments\n' "$LOAD_COUNT"
printf 'Shared libraries\n%s\n' "$DEPS"
sha256sum "$FILE"
