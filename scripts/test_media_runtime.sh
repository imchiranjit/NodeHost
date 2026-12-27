#!/usr/bin/env bash
# Exercises the installed APK via its debug app UID on the selected ADB device.
set -euo pipefail
info=$(adb shell dumpsys package com.nodehost)
native=$(sed -nE 's/^[[:space:]]*nativeLibraryDir=(.+)$/\1/p' <<< "$info" | head -1)
if [[ -z "$native" ]]; then
  native=$(sed -nE 's/^[[:space:]]*legacyNativeLibraryDir=(.+)$/\1/p' <<< "$info" | head -1)
fi
[[ "$native" =~ ^/[a-zA-Z0-9._/+=~-]+$ ]]
adb shell -T run-as com.nodehost sh -s -- "$native" <<'DEVICE'
set -eu
umask 077
native=$1
ffmpeg="$native/libffmpeg_exec.so"
ffprobe="$native/libffprobe_exec.so"
launcher="$native/libnh_launch.so"
if [ ! -x "$ffmpeg" ]; then
  ffmpeg="$native/arm64/libffmpeg_exec.so"
  ffprobe="$native/arm64/libffprobe_exec.so"
  launcher="$native/arm64/libnh_launch.so"
fi
test -x "$ffmpeg" && test -x "$ffprobe"
"$ffmpeg" -version
"$ffprobe" -version
for list in buildconf formats encoders decoders filters protocols hwaccels; do
  "$ffmpeg" "-$list"
done
work=$(mktemp -d "$(pwd)/media-runtime-test.XXXXXX")
trap 'rm -rf "$work"' EXIT
cd "$work"
mkdir hls dash
fixture='NodeHost sample 測試.mp4'
"$ffmpeg" -nostdin -hide_banner -v error -f lavfi -i testsrc2=s=320x180:r=24 \
  -f lavfi -i anullsrc=r=48000:cl=stereo -t 6 -c:v libopenh264 -b:v 350k -g 48 \
  -c:a aac "$fixture"
"$ffprobe" -v error -show_format -show_streams -show_chapters -of json "$fixture"
"$ffmpeg" -nostdin -hide_banner -v error -i "$fixture" -map 0:v -map 0:a -c copy \
  -f hls -hls_time 2 -hls_playlist_type vod -hls_segment_filename 'hls/seg-%03d.ts' hls/index.m3u8
"$ffmpeg" -nostdin -hide_banner -v error -i "$fixture" -map 0:v -map 0:a -c copy \
  -f dash -seg_duration 2 -use_template 1 -use_timeline 1 \
  -adaptation_sets 'id=0,streams=v id=1,streams=a' dash/index.mpd
test -s hls/seg-000.ts
test -s dash/init-stream0.m4s
test -s dash/chunk-stream0-00001.m4s
cat hls/index.m3u8 dash/index.mpd
"$ffmpeg" -nostdin -hide_banner -v error -i hls/index.m3u8 -map 0:v -map 0:a -f null -
# The packaged build omits network and XML-based DASH input, while the DASH muxer
# remains available. Verify playable audio and video fragments with their init files.
for track in 0 1; do
  cat "dash/init-stream$track.m4s" "dash/chunk-stream$track-"*.m4s > "dash/track$track.mp4"
  "$ffmpeg" -nostdin -hide_banner -v error -i "dash/track$track.mp4" -f null -
done
"$launcher" "$ffprobe" -version
DEVICE
