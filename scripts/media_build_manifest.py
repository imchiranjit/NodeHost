#!/usr/bin/env python3
"""Record compile-time capabilities. Runtime reports are collected on Android."""

import json
from pathlib import Path
import re
import sys

source, destination = map(Path, sys.argv[1:3])
ffmpeg_version, ffmpeg_sha, codec_version, codec_sha, ndk, compiler = sys.argv[3:]
flags = (source / "config.h").read_text()
components = (source / "config_components.h").read_text()
configured = re.search(r'^#define FFMPEG_CONFIGURATION "(.*)"$', flags, re.MULTILINE)
if configured is None:
    raise SystemExit("FFmpeg configuration flags missing")

capabilities = {
    key: sorted(
        match.lower()
        for match in re.findall(rf"^#define CONFIG_(\w+)_{suffix} 1$", components, re.MULTILINE)
    )
    for key, suffix in {
        "encoders": "ENCODER",
        "decoders": "DECODER",
        "demuxers": "DEMUXER",
        "muxers": "MUXER",
        "protocols": "PROTOCOL",
        "filters": "FILTER",
        "hardwareAccelerators": "HWACCEL",
    }.items()
}
manifest = {
    "format": 1,
    "abi": "arm64-v8a",
    "minSdk": 29,
    "libc": "Bionic",
    "ndk": ndk,
    "compiler": compiler,
    "configuration": configured.group(1),
    "ffmpeg": {
        "version": ffmpeg_version,
        "sha256": ffmpeg_sha,
        "source": f"https://ffmpeg.org/releases/ffmpeg-{ffmpeg_version}.tar.xz",
        "license": "LGPL-2.1-or-later",
    },
    "externalLibraries": [
        {
            "name": "OpenH264",
            "version": codec_version,
            "sha256": codec_sha,
            "source": f"https://codeload.github.com/cisco/openh264/tar.gz/refs/tags/v{codec_version}",
            "license": "BSD-2-Clause",
        },
        {"name": "zlib", "provider": "Android system"},
        {"name": "libc++ and libc++abi", "provider": "Android NDK", "linkage": "static"},
    ],
    "compiledCapabilities": capabilities,
}
(destination / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
