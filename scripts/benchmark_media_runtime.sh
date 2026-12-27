#!/usr/bin/env bash
# Measure a bounded synthetic workload in the installed debug APK on an ADB phone.
set -euo pipefail
info=$(adb shell dumpsys package com.nodehost)
native=$(sed -nE 's/^[[:space:]]*(nativeLibraryDir|legacyNativeLibraryDir)=(.+)$/\2/p' <<< "$info" | head -1)
[[ "$native" =~ ^/[a-zA-Z0-9._/+=~-]+$ ]]
adb shell -T run-as com.nodehost sh -s -- "$native" <<'DEVICE'
set -eu
umask 077
native=$1
if [ ! -x "$native/libffmpeg_exec.so" ]; then native="$native/arm64"; fi
ffmpeg="$native/libffmpeg_exec.so"
ffprobe="$native/libffprobe_exec.so"
work=$(mktemp -d "$(pwd)/media-benchmark.XXXXXX")
node_pid=
media_pid=
trap 'if [ -n "$media_pid" ]; then kill "$media_pid" 2>/dev/null || true; fi; if [ -n "$node_pid" ]; then kill "$node_pid" 2>/dev/null || true; fi; rm -rf "$work"' EXIT
cd "$work"
mkdir hls dash

benchmark() {
    label=$1
    shift
    start=$(date +%s%N)
    "$@"
    finish=$(date +%s%N)
    printf '%s %d ms\n' "$label" "$(((finish - start) / 1000000))"
}

for i in 1 2 3 4 5; do
    benchmark "FFmpeg startup $i" "$ffmpeg" -version > "ffmpeg-$i.txt"
    tail -1 "ffmpeg-$i.txt"
    benchmark "FFprobe startup $i" "$ffprobe" -version > "ffprobe-$i.txt"
    tail -1 "ffprobe-$i.txt"
done
"$ffmpeg" -v error -nostdin -f lavfi -i testsrc2=s=320x180:r=24 \
    -f lavfi -i anullsrc=r=48000:cl=stereo -t 8 -c:v libopenh264 -b:v 400k -g 48 -c:a aac fixture.mp4
benchmark 'HLS fMP4 stream-copy packaging' "$ffmpeg" -v error -nostdin -i fixture.mp4 -c copy \
    -f hls -hls_time 2 -hls_segment_type fmp4 -hls_playlist_type vod hls/index.m3u8
benchmark 'DASH fMP4 stream-copy packaging' "$ffmpeg" -v error -nostdin -i fixture.mp4 -c copy \
    -f dash -seg_duration 2 -use_template 1 -use_timeline 1 dash/index.mpd
du -k hls dash | awk '{printf "%s allocated %s KiB\n", $2, $1}'

node="$native/libnode_exec.so"
"$node" -e '
  const fs = require("node:fs")
  const server = require("node:http").createServer((req, res) => res.end("ok"))
  server.listen(0, "127.0.0.1", () => fs.writeFileSync("port", String(server.address().port)))
  setTimeout(() => server.close(), 15000)
' &
node_pid=$!
attempts=0
while [ ! -s port ] && [ "$attempts" -lt 30 ]; do
    attempts=$((attempts + 1))
    sleep 0.1
done
test -s port
latency() {
    "$node" -e '
      const http = require("node:http")
      const samples = []
      const count = 16
      async function measure() {
        for (let i = 0; i < count; i++) {
          const start = process.hrtime.bigint()
          await new Promise((resolve, reject) => {
            const request = http.get({ host: "127.0.0.1", port: Number(process.argv[1]), timeout: 1000 }, response => {
              if (response.statusCode !== 200) reject(new Error("Unexpected HTTP status"))
              response.resume()
              response.once("end", resolve)
            })
            request.once("timeout", () => request.destroy(new Error("Timed out")))
            request.once("error", reject)
          })
          samples.push(Number(process.hrtime.bigint() - start) / 1e6)
        }
        samples.sort((a, b) => a - b)
        console.log(JSON.stringify({medianMs: (samples[7] + samples[8]) / 2, requests: count}))
      }
      measure().catch(error => { console.error(error); process.exitCode = 1 })
    ' "$(cat port)"
}
printf 'Node HTTP baseline '
latency
"$ffmpeg" -v error -nostdin -re -f lavfi -i testsrc2=s=384x216:r=30 -t 3 \
    -c:v libopenh264 -b:v 480k -f null - &
media_pid=$!
sleep 0.5
printf 'Node HTTP during paced FFmpeg '
latency
ticks_start=$(awk '{print $14+$15}' "/proc/$media_pid/stat")
sample_start=$(date +%s%N)
sleep 0.6
ticks_end=$(awk '{print $14+$15}' "/proc/$media_pid/stat")
sample_end=$(date +%s%N)
rss=$(awk '/^VmRSS:/{print $2}' "/proc/$media_pid/status")
tick_hz=$(getconf CLK_TCK)
awk -v ticks="$((ticks_end-ticks_start))" -v ns="$((sample_end-sample_start))" -v hz="$tick_hz" -v rss="$rss" \
   'BEGIN { if (hz > 0 && ns > 0 && rss > 0) printf "Paced FFmpeg %.1f%% of one core; %d KiB RSS\n", ticks*1e11/(ns*hz), rss; else exit 1 }'
wait "$media_pid"
media_pid=
kill "$node_pid"
wait "$node_pid" || true
node_pid=
DEVICE
