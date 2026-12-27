#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

ffmpeg_version=8.0.3
openh264_version=2.7.0
ndk_version=28.2.13676358
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK 28.2.13676358}"
ndk=$(realpath "$ANDROID_NDK_HOME")
grep -Fqx "Pkg.Revision = $ndk_version" "$ndk/source.properties"
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export PATH="$toolchain:$PATH" LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=1781805600
export PKG_CONFIG_PATH=
jobs=${NODEHOST_BUILD_JOBS:-8}
downloads=$(realpath -m "${NODEHOST_MEDIA_DOWNLOADS:-build/media-sources}")
destination=$(realpath -m "${1:-build/media-runtime}")
mkdir -p "$downloads" "$destination"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

source_archive() {
  local url=$1 name=$2 digest=$3
  if [[ ! -f "$downloads/$name" ]]; then
    curl --proto '=https' --proto-redir '=https' --fail --silent --show-error --location \
      --retry 2 --max-time 600 --output "$work/$name" "$url"
    printf '%s  %s\n' "$digest" "$work/$name" | sha256sum --strict --check
    mv "$work/$name" "$downloads/$name"
  fi
  printf '%s  %s\n' "$digest" "$downloads/$name" | sha256sum --strict --check
  tar -xf "$downloads/$name" -C "$work"
}

openh264_sha=5178775c8b440073e70920e97d195efff721c0e56d0a78cc82c919e95d54924d
ffmpeg_sha=6136812ea6d4e68bdba27e33c2a94382711cdf4f8602ffef056ff792bd6f9818
source_archive "https://codeload.github.com/cisco/openh264/tar.gz/refs/tags/v$openh264_version" \
  "openh264-$openh264_version.tar.gz" "$openh264_sha"
openh264="$work/openh264-$openh264_version"
make -C "$openh264" -j "$jobs" OS=android ARCH=arm64 TARGET=android-29 NDKROOT="$ndk" libopenh264.a V=No
mkdir -p "$work/codec/include/wels" "$work/codec/lib/pkgconfig"
install -m 644 "$openh264"/codec/api/wels/*.h "$work/codec/include/wels"
install -m 644 "$openh264/libopenh264.a" "$work/codec/lib"
cat > "$work/codec/lib/pkgconfig/openh264.pc" <<PC
Name: OpenH264
Description: Cisco OpenH264
Version: $openh264_version
Cflags: -I../codec/include
Libs: -L../codec/lib -lopenh264
Libs.private: -lc++_static -lc++abi -llog -lm
PC
export PKG_CONFIG_LIBDIR="$work/codec/lib/pkgconfig"

source_archive "https://ffmpeg.org/releases/ffmpeg-$ffmpeg_version.tar.xz" \
  "ffmpeg-$ffmpeg_version.tar.xz" "$ffmpeg_sha"
ffmpeg="$work/ffmpeg-$ffmpeg_version"
(
  cd "$ffmpeg"
  ./configure --target-os=android --arch=aarch64 --enable-cross-compile \
    --cc=aarch64-linux-android29-clang --cxx=aarch64-linux-android29-clang++ \
    --ar=llvm-ar --ranlib=llvm-ranlib --nm=llvm-nm --strip=llvm-strip \
    --disable-autodetect --disable-gpl --disable-nonfree --disable-version3 \
    --enable-static --disable-shared --enable-pic --enable-libopenh264 --enable-zlib \
    --disable-doc --disable-debug --disable-ffplay --disable-network --disable-everything \
    --enable-indev=lavfi --enable-protocol=file,pipe,fd \
    --enable-demuxer=mov,matroska,avi,mpegts,mpegps,mpegvideo,mp3,aac,wav,flac,ogg,ac3,eac3,h264,hevc,srt,webvtt,ass,hls,ffmetadata,image2,ivf \
    --enable-muxer=mp4,mov,matroska,webm,avi,mpegts,wav,mp3,adts,flac,ogg,ac3,eac3,srt,webvtt,ass,hls,dash,ffmetadata,image2,null \
    --enable-decoder=h264,hevc,vp8,vp9,mpeg2video,mpeg4,aac,mp3,opus,vorbis,flac,pcm_u8,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,ac3,eac3,subrip,webvtt,ass,movtext,mjpeg,png,wrapped_avframe \
    --enable-encoder=libopenh264,mpeg4,aac,flac,pcm_s16le,pcm_s24le,ac3,eac3,subrip,webvtt,ass,movtext,mjpeg,png,wrapped_avframe \
    --enable-parser=h264,hevc,vp8,vp9,av1,mpegvideo,mpeg4video,aac,mpegaudio,opus,vorbis,flac,ac3 \
    --enable-bsf=aac_adtstoasc,h264_mp4toannexb,hevc_mp4toannexb,extract_extradata,vp9_superframe \
    --enable-filter=testsrc2,anullsrc,scale,fps,tile,thumbnail,format,aformat,aresample,anull,null,trim,atrim,split,asplit,setpts,asetpts,pad,crop,transpose,hflip,vflip,select \
    --pkg-config-flags=--static \
    --extra-cflags='-fPIE -ffile-prefix-map=..=/nodehost-build' \
    --extra-ldflags='-pie -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1' || {
      tail -120 ffbuild/config.log >&2
      exit 1
    }
  make -j "$jobs" ffmpeg ffprobe
)

mkdir -p "$destination/arm64-v8a" "$destination/licenses"
for program in ffmpeg ffprobe; do
  llvm-strip --strip-all "$ffmpeg/$program" -o "$destination/arm64-v8a/lib${program}_exec.so"
  chmod 755 "$destination/arm64-v8a/lib${program}_exec.so"
done
install -m 644 "$ffmpeg/COPYING.LGPLv2.1" "$destination/licenses/FFmpeg-LGPL-2.1.txt"
install -m 644 "$ffmpeg/LICENSE.md" "$destination/licenses/FFmpeg-LICENSE.md"
install -m 644 "$openh264/LICENSE" "$destination/licenses/OpenH264-BSD.txt"
install -m 644 "$ndk/sources/android/cpufeatures/NOTICE" "$destination/licenses/Android-cpufeatures.txt"
install -m 644 "$toolchain/../sysroot/NOTICE" "$destination/licenses/Android-NDK.txt"
python3 scripts/media_build_manifest.py "$ffmpeg" "$destination" "$ffmpeg_version" "$ffmpeg_sha" \
  "$openh264_version" "$openh264_sha" "$ndk_version" "$(aarch64-linux-android29-clang --version | head -1)"
(cd "$destination" && sha256sum arm64-v8a/*.so licenses/*.txt licenses/*.md manifest.json > SHA256SUMS)
scripts/verify_media_runtime.sh "$destination"
