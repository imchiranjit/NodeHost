#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
runtime=$(realpath "${1:-build/git-runtime}")
(cd "$runtime" && sha256sum --strict --check SHA256SUMS)

for name in libgit_exec.so libgit_remote_https.so; do
  file="$runtime/arm64-v8a/$name"
  readelf -h "$file" | awk '
    /Class:/ && /ELF64/ { elf = 1 }
    /Machine:/ && /AArch64/ { arm = 1 }
    /Type:/ && /DYN/ { pie = 1 }
    END { exit !(elf && arm && pie) }
  '
  readelf -lW "$file" | awk '
    /Requesting program interpreter: \/system\/bin\/linker64/ { bionic = 1 }
    $1 == "LOAD" {
      loads++
      if (strtonum($NF) < 16384 || strtonum($2) % 16384 != strtonum($3) % 16384) invalid = 1
    }
    END { exit !(bionic && loads && !invalid) }
  '
  readelf -dW "$file" | awk '
    /NEEDED/ && $NF !~ /^\[lib(c|dl|m|z|log|android)\.so\]$/ { invalid = 1 }
    /RPATH|RUNPATH/ { invalid = 1 }
    END { exit invalid }
  '
done
