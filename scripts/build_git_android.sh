#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

git_version=2.56.1
git_commit=03b41523c576f26ad34085378717a0c1b287470f
curl_version=8.24.0
mbedtls_version=3.6.8
ndk_version=28.2.13676358
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK 28.2.13676358}"
grep -Fqx "Pkg.Revision = $ndk_version" "$ANDROID_NDK_HOME/source.properties"

downloads=$(realpath -m "${NODEHOST_GIT_DOWNLOADS:-build/git-sources}")
destination=$(realpath -m "${1:-build/git-runtime}")
mkdir -p "$downloads" "$destination"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
toolchain="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
export LC_ALL=C TZ=UTC ZERO_AR_DATE=1 SOURCE_DATE_EPOCH=1797811200
jobs="${NODEHOST_BUILD_JOBS:-8}"

source_archive() {
  local url=$1 checksum=$2 name=${1##*/}
  if [[ ! -f "$downloads/$name" ]]; then
    curl --proto '=https' --proto-redir '=https' --fail --silent --show-error --location \
      --max-time 180 --output "$work/$name" "$url"
    printf '%s  %s\n' "$checksum" "$work/$name" | sha256sum --check
    mv "$work/$name" "$downloads/$name"
  fi
  printf '%s  %s\n' "$checksum" "$downloads/$name" | sha256sum --check
  tar -xf "$downloads/$name" -C "$work"
}

source_archive "https://www.kernel.org/pub/software/scm/git/git-$git_version.tar.xz" \
  f0b0bf89264b9bd2e1c640363e7529643989da76281600473c50745cd34a607f
source_archive "https://curl.se/download/curl-$curl_version.tar.xz" \
  fc2186817a3966cc99567da5d7284bcd5ed0538d654a634f666ebeeeebe4b174
source_archive "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-$mbedtls_version/mbedtls-$mbedtls_version.tar.bz2" \
  bc54b818e87f49c0b3281dd85d24adaede0e63b4e822e3fbd49c005a38b9595b

prefix="$work/prefix"
android=(
  -G Ninja
  "-DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake"
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  "-DCMAKE_C_FLAGS=-ffile-prefix-map=$work=/nodehost-build"
  "-DCMAKE_INSTALL_PREFIX=$prefix"
)
cmake "${android[@]}" -S "$work/mbedtls-$mbedtls_version" -B "$work/mbedtls-build" \
  -DENABLE_PROGRAMS=OFF -DENABLE_TESTING=OFF -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
  -DUSE_STATIC_MBEDTLS_LIBRARY=ON
cmake --build "$work/mbedtls-build" --parallel "$jobs"
cmake --install "$work/mbedtls-build"

disabled_protocols=()
for protocol in DICT FILE FTP GOPHER IMAP LDAP MQTT POP3 PROXY RTSP SMB SMTP TELNET TFTP WEBSOCKETS; do
  disabled_protocols+=("-DCURL_DISABLE_$protocol=ON")
done
cmake "${android[@]}" "${disabled_protocols[@]}" -S "$work/curl-$curl_version" -B "$work/curl-build" \
  "-DCMAKE_PREFIX_PATH=$prefix" "-DMBEDTLS_INCLUDE_DIR=$prefix/include" \
  "-DMBEDTLS_LIBRARY=$prefix/lib/libmbedtls.a" "-DMBEDX509_LIBRARY=$prefix/lib/libmbedx509.a" \
  "-DMBEDCRYPTO_LIBRARY=$prefix/lib/libmbedcrypto.a" \
  -DBUILD_CURL_EXE=OFF -DBUILD_SHARED_LIBS=OFF -DBUILD_STATIC_LIBS=ON \
  -DBUILD_LIBCURL_DOCS=OFF -DBUILD_MISC_DOCS=OFF -DBUILD_TESTING=OFF \
  -DCURL_USE_OPENSSL=OFF -DCURL_USE_MBEDTLS=ON -DCURL_USE_LIBPSL=OFF -DCURL_USE_LIBSSH2=OFF \
  -DCURL_BROTLI=OFF -DCURL_ZSTD=OFF -DUSE_NGHTTP2=OFF -DCURL_USE_PKGCONFIG=OFF \
  -DCURL_CA_BUNDLE=none -DCURL_CA_PATH=none -DCURL_DISABLE_NETRC=ON
cmake --build "$work/curl-build" --parallel "$jobs"
cmake --install "$work/curl-build"

git_source="$work/git-$git_version"
GIT_BUILT_FROM_COMMIT="$git_commit" make -C "$git_source" -j "$jobs" git git-remote-https \
  "CC=$toolchain/aarch64-linux-android29-clang" "AR=$toolchain/llvm-ar" \
  "CFLAGS=-O2 -g -fPIE -ffile-prefix-map=$work=/nodehost-build" \
  "LDFLAGS=-pie -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1" \
  "CURL_CONFIG=$prefix/bin/curl-config" "CURL_CFLAGS=-I$prefix/include" \
  "CURL_LDFLAGS=$prefix/lib/libcurl.a $prefix/lib/libmbedtls.a $prefix/lib/libmbedx509.a $prefix/lib/libmbedcrypto.a -lz" \
  prefix=/nodehost SHELL_PATH=/bin/sh 'SHELL_PATH_CQ_SQ="/system/bin/sh"' SANE_TOOL_PATH=/system/bin NO_GETTEXT=YesPlease \
  NO_RUST=YesPlease NO_OPENSSL=YesPlease NO_EXPAT=YesPlease NO_PERL=YesPlease NO_PYTHON=YesPlease NO_TCLTK=YesPlease \
  NO_REGEX=YesPlease NO_ICONV=YesPlease NO_PTHREADS=YesPlease HAVE_CLOCK_GETTIME=YesPlease HAVE_CLOCK_MONOTONIC=YesPlease \
  uname_M=aarch64 NO_GECOS_IN_PWENT=YesPlease NO_LIBGEN_H=YesPlease NO_SYS_POLL_H=YesPlease "GIT_VERSION=$git_version"

mkdir -p "$destination/arm64-v8a" "$destination/licenses" "$destination/symbols"
for artifact in 'git:libgit_exec.so' 'git-remote-https:libgit_remote_https.so'; do
  install -m 644 "$git_source/${artifact%%:*}" "$destination/symbols/${artifact#*:}"
  "$toolchain/llvm-strip" --strip-all "$git_source/${artifact%%:*}" \
    -o "$destination/arm64-v8a/${artifact#*:}"
  chmod 755 "$destination/arm64-v8a/${artifact#*:}"
done
install -m 644 "$git_source/COPYING" "$destination/licenses/git.txt"
install -m 644 "$work/curl-$curl_version/COPYING" "$destination/licenses/curl.txt"
install -m 644 "$work/mbedtls-$mbedtls_version/LICENSE" "$destination/licenses/mbedtls.txt"
printf 'Git %s (%s)\ncurl %s\nmbed TLS %s\nNDK %s (arm64-v8a, API 29)\n' \
  "$git_version" "$git_commit" "$curl_version" "$mbedtls_version" "$ndk_version" > "$destination/versions.txt"
(cd "$destination" && sha256sum arm64-v8a/*.so licenses/*.txt versions.txt > SHA256SUMS)
