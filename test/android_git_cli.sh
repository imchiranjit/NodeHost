#!/usr/bin/env bash
# Use a disposable bare repository and working copies under NodeHost's cache.
set -euo pipefail
native=$(adb shell dumpsys package com.nodehost | tr -d '\r' | sed -n 's/.*legacyNativeLibraryDir=//p' | head -1)
[[ "$native" =~ ^/[A-Za-z0-9._/+=~-]+$ ]]
adb shell -T run-as com.nodehost sh -s -- "$native/arm64" <<'ANDROID'
set -eu
native="$1"
cd cache
root=$(mktemp -d "$PWD/git-cli-proof.XXXXXX")
trap 'rm -rf "$root"' EXIT
mkdir "$root/bin" "$root/hooks" "$root/work"
for command in git git-upload-pack git-receive-pack; do
  ln -s "$native/libgit_exec.so" "$root/bin/$command"
done
ln -s "$native/libgit_remote_https.so" "$root/bin/git-remote-https"
export HOME="$root" PATH="$root/bin:/system/bin" GIT_EXEC_PATH="$root/bin"
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TEMPLATE_DIR= GIT_ALLOW_PROTOCOL=https:file
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.hooksPath GIT_CONFIG_VALUE_0="$root/hooks"
git version --build-options
git init --bare --template= --initial-branch=main "$root/bare.git"
git -C "$root/work" init --template= --initial-branch=main
git -C "$root/work" config user.name 'Disposable CLI fixture'
git -C "$root/work" config user.email 'fixture@example.invalid'
printf '{"name":"git-cli-fixture"}\n' > "$root/work/package.json"
git -C "$root/work" add -- package.json
git -C "$root/work" commit -m 'First revision'
git -C "$root/work" remote add origin "file://$root/bare.git"
git -C "$root/work" push --set-upstream origin main
git clone --no-recurse-submodules --depth 1 -- "file://$root/bare.git" "$root/shallow"
test "$(git -C "$root/shallow" rev-parse --is-shallow-repository)" = true
git -C "$root/shallow" config user.name 'Second CLI fixture'
git -C "$root/shallow" config user.email 'fixture@example.invalid'
printf '{"name":"git-cli-fixture","type":"module"}\n' > "$root/shallow/package.json"
git -C "$root/shallow" add -- package.json
git -C "$root/shallow" commit -m 'Second revision'
git -C "$root/shallow" push origin main
git -C "$root/work" pull --ff-only
test "$(git -C "$root/work" rev-parse HEAD)" = "$(git -C "$root/shallow" rev-parse HEAD)"
git -C "$root/work" fetch origin
git -C "$root/work" branch feature
git -C "$root/work" switch feature
test "$(git -C "$root/work" branch --show-current)" = feature
echo GIT_ANDROID_LOCAL_REMOTE_PASS
ANDROID
