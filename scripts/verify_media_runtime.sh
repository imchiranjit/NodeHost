#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
runtime=$(realpath "${1:-build/media-runtime}")
(cd "$runtime" && sha256sum --strict --check SHA256SUMS)

for program in ffmpeg ffprobe; do
  executable="$runtime/arm64-v8a/lib${program}_exec.so"
  test -x "$executable"
  readelf -h "$executable" | awk '
    /Class:/ && /ELF64/ { elf = 1 }
    /Machine:/ && /AArch64/ { arm = 1 }
    /Type:/ && /DYN/ { dyn = 1 }
    END { exit !(elf && arm && dyn) }
  '
  readelf -lW "$executable" | awk '
    /Requesting program interpreter: \/system\/bin\/linker64/ { bionic = 1 }
    $1 == "LOAD" {
      loads++
      if (strtonum($NF) < 16384 || strtonum($2) % 16384 != strtonum($3) % 16384) invalid = 1
    }
    END { exit !(bionic && loads && !invalid) }
  '
  readelf -dW "$executable" | awk '
    /FLAGS_1/ && /PIE/ { pie = 1 }
    /NEEDED/ && $NF !~ /^\[lib(c|dl|m|z|log|android)\.so\]$/ { invalid = 1 }
    /RPATH|RUNPATH|TEXTREL/ { invalid = 1 }
    END { exit !pie || invalid }
  '
done
