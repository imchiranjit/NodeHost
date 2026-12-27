#!/usr/bin/env python3
"""Capture fingerprints only from an installed, idle NodeHost debug build."""
import hashlib
import json
import pathlib
import re
import sqlite3
import subprocess
import sys
import tempfile

def adb(*args):
    return subprocess.check_output(["adb", *args])

def app(command):
    return adb("exec-out", "run-as", "com.nodehost", "sh", "-c", command)

def main(destination):
    with tempfile.TemporaryDirectory() as tmp:
        path = pathlib.Path(tmp) / "db"
        path.write_bytes(app("cat databases/nodehost.db"))
        wal = app("if [ -f databases/nodehost.db-wal ]; then cat databases/nodehost.db-wal; fi")
        if wal:
            pathlib.Path(str(path) + "-wal").write_bytes(wal)
        with sqlite3.connect(path) as db:
            schema = db.execute("PRAGMA user_version").fetchone()[0]
            names = [row[1] for row in db.execute("PRAGMA table_info(projects)")]
            projects = {}
            for row in db.execute("SELECT * FROM projects ORDER BY id"):
                fields = dict(zip(names, row))
                project = fields["id"]
                if not re.fullmatch(r"[a-zA-Z0-9-]+", project):
                    raise ValueError("Unexpected project ID")
                projects[project] = {
                    "rowSha256": hashlib.sha256(json.dumps(fields, sort_keys=True).encode()).hexdigest(),
                    "source": manifest(app(f"cd files/nodehost/projects/{project}/source && find . -type f -exec sha256sum {{}} +")),
                }
    native = adb("shell", "dumpsys", "package", "com.nodehost").decode()
    native = re.search(r"nativeLibraryDir=(\S+)", native) or re.search(r"legacyNativeLibraryDir=(\S+)", native)
    if not native or not re.fullmatch(r"/[A-Za-z0-9._/+=~-]+", native[1]):
        raise ValueError("Native library directory unavailable")
    runtime = manifest(app(rf"find {native[1]} -type f \( -name 'libnode_exec.so' -o -name 'libcloudflared_exec.so' -o -name 'libnh_launch.so' \) -exec sha256sum {{}} +"), basename=True)
    if set(runtime) != {"libnode_exec.so", "libcloudflared_exec.so", "libnh_launch.so"}:
        raise ValueError("Native runtime manifest incomplete")
    terminal = manifest(app(rf"find {native[1]} -type f \( -name 'libnh_pty.so' -o -name 'libnh_npm.so' \) -exec sha256sum {{}} +"), basename=True)
    if terminal and set(terminal) != {"libnh_pty.so", "libnh_npm.so"}:
        raise ValueError("Terminal runtime manifest incomplete")
    git = manifest(app(rf"find {native[1]} -type f \( -name 'libgit_exec.so' -o -name 'libgit_remote_https.so' \) -exec sha256sum {{}} +"), basename=True)
    if git and set(git) != {"libgit_exec.so", "libgit_remote_https.so"}:
        raise ValueError("Git runtime manifest incomplete")
    npm = manifest(app("cd files/nodehost/runtime && find . -type f -path '*npm*' -exec sha256sum {} +"))
    report = dict(schema=schema, projects=projects, runtime=runtime, npm=npm)
    if terminal:
        report["terminal"] = terminal
    if git:
        report["git"] = git
    pathlib.Path(destination).write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")

def manifest(data, basename=False):
    rows = {}
    for line in data.decode().splitlines():
        digest, path = line.split(None, 1)
        if not re.fullmatch(r"[a-f0-9]{64}", digest):
            raise ValueError("Incomplete file manifest")
        rows[pathlib.PurePosixPath(path).name if basename else path] = digest
    return rows

if __name__ == "__main__":
    main(sys.argv[1])
