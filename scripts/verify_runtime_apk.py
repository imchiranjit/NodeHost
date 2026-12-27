#!/usr/bin/env python3
"""Verify the runtime manifest against the APK and report its native and npm digests."""

import hashlib
import json
import sys
from zipfile import ZipFile

with ZipFile(sys.argv[1]) as apk:
    assert apk.testzip() is None, "ZIP CRC verification failed"
    manifest = json.loads(apk.read("assets/nodehost-runtime.json"))
    assert manifest["format"] == 1
    expected_files = manifest["files"]
    if "assets/nodehost-terminal.json" in apk.namelist():
        terminal = json.loads(apk.read("assets/nodehost-terminal.json"))
        assert terminal["format"] == 1
        assert set(terminal["files"]) == {"native/libnh_pty.so", "native/libnh_npm.so"}
        assert not (expected_files.keys() & terminal["files"].keys())
        expected_files = {**expected_files, **terminal["files"]}
    if "assets/nodehost-git.json" in apk.namelist():
        git = json.loads(apk.read("assets/nodehost-git.json"))
        assert git["format"] == 1
        if git["files"]:
            assert {"native/libgit_exec.so", "native/libgit_remote_https.so",
                    "asset/runtime/git/versions.txt"} <= git["files"].keys()
            assert not (expected_files.keys() & git["files"].keys())
            expected_files = {**expected_files, **git["files"]}
    if "assets/nodehost-media.json" in apk.namelist():
        media = json.loads(apk.read("assets/nodehost-media.json"))
        assert media["format"] == 1
        if any(key.startswith("native/") for key in media["files"]):
            assert {"native/libffmpeg_exec.so", "native/libffprobe_exec.so",
                    "asset/runtime/media/manifest.json"} <= media["files"].keys()
        assert not (expected_files.keys() & media["files"].keys())
        expected_files = {**expected_files, **media["files"]}
    manifest_paths = {}
    for relative, expected in expected_files.items():
        category, path = relative.split("/", 1)
        entry = ("assets/" if category == "asset" else "lib/arm64-v8a/") + path
        actual = hashlib.sha256(apk.read(entry)).hexdigest()
        assert actual == expected, f"Manifest hash mismatch in {entry}"
        manifest_paths[entry] = actual
        if category == "native":
            print(f"{actual}  {path}")

    npm = sorted(name for name in apk.namelist() if name.startswith("assets/runtime/npm/") and not name.endswith("/"))
    assert npm, "Bundled npm is missing"
    assert any("/__generated__/" in name for name in npm), "npm Sigstore generated modules are missing"
    combined = hashlib.sha256()
    for name in npm:
        combined.update(name.encode() + b"\0" + bytes.fromhex(manifest_paths[name]))
    for entry in ("libnode_exec.so", "libnh_launch.so", "libcloudflared_exec.so"):
        assert f"lib/arm64-v8a/{entry}" in manifest_paths, f"Missing native artifact {entry}"
    print(f"{combined.hexdigest()}  npm ({len(npm)} files)")
