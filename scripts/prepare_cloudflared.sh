#!/usr/bin/env bash
# Build on Linux x86_64. Stage only the Android connector and its provenance.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
VERSION=2026.12.2
REVISION=73fc76dfd2d2af8e9714d0b31fbb81b95e4f40df
GO_VERSION=1.27.5
GO_SHA256=174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91
NDK_VERSION=28.2.13676358

: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK $NDK_VERSION}"
NDK=$(realpath "$ANDROID_NDK_HOME")
grep -Eq "^Pkg.Revision[[:space:]]*=[[:space:]]*$NDK_VERSION$" "$NDK/source.properties"
LLVM="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CC="$LLVM/aarch64-linux-android29-clang"
[[ -x "$CC" ]]

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
SOURCE="$WORK/cloudflared"
git clone -q --depth 1 --branch "$VERSION" https://github.com/cloudflare/cloudflared.git "$SOURCE"
[[ $(git -C "$SOURCE" rev-parse HEAD) == "$REVISION" ]]
BUILD_TIME=$(git -C "$SOURCE" show -s --format=%cI "$REVISION")
BUILD_TIME=$(date -u -d "$BUILD_TIME" +%Y-%m-%dT%H:%M:%SZ)

curl --fail --silent --show-error --location --retry 3 \
    "https://go.dev/dl/go$GO_VERSION.linux-amd64.tar.gz" -o "$WORK/go.tar.gz"
printf '%s  %s\n' "$GO_SHA256" "$WORK/go.tar.gz" | sha256sum --check
tar -xzf "$WORK/go.tar.gz" -C "$WORK"
GO="$WORK/go/bin/go"

export GOOS=android GOARCH=arm64 CGO_ENABLED=1 GOTOOLCHAIN=local GOWORK=off GOENV=off
export GOPROXY=https://proxy.golang.org GOSUMDB=sum.golang.org
export LC_ALL=C
unset GOFLAGS GOPRIVATE GONOPROXY GONOSUMDB CGO_CFLAGS CGO_CPPFLAGS CGO_CXXFLAGS CGO_LDFLAGS
export GOCACHE="${CLOUDFLARED_GOCACHE:-$WORK/cache}"
export GOMODCACHE="${CLOUDFLARED_GOMODCACHE:-$WORK/modules}"

BINARY="$WORK/libcloudflared_exec.so"
cd "$SOURCE"
git apply "$ROOT/native/cloudflared/token-file-stdin.patch"
LDFLAGS="-s -w -linkmode=external -extldflags=-Wl,-z,max-page-size=16384"
LDFLAGS+=" -X main.Version=$VERSION -X main.BuildTime=$BUILD_TIME"
LDFLAGS+=" -X github.com/cloudflare/cloudflared/cmd/cloudflared/updater.BuiltForPackageManager=NodeHost-APK"
"$GO" build -mod=readonly -trimpath -buildvcs=false -ldflags "$LDFLAGS" -o "$BINARY" ./cmd/cloudflared
"$ROOT/scripts/verify_cloudflared.sh" "$BINARY"

DEST="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
ASSETS="$ROOT/android/app/src/main/assets/runtime/cloudflared"
install -Dm755 "$BINARY" "$DEST/libcloudflared_exec.so"
install -Dm644 LICENSE "$ASSETS/LICENSE"
(
    printf 'cloudflared=%s\nsource=%s\ngo=%s\nndk=%s\nandroidApi=29\n' "$VERSION" "$REVISION" "$GO_VERSION" "$NDK_VERSION"
    printf 'sha256=%s\n' "$(sha256sum "$BINARY" | cut -d ' ' -f 1)"
) > "$ASSETS/build.properties"
sha256sum "$DEST/libcloudflared_exec.so"
