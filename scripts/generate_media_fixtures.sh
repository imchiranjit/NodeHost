#!/usr/bin/env bash
# Requires a workstation FFmpeg with libx264, libvpx-vp9 and libopus.
set -euo pipefail
cd "$(dirname "$0")/.."
destination=${1:-build/media-fixtures}
mkdir -p "$destination"
cd "$destination"
ffmpeg=(ffmpeg -hide_banner -loglevel error -nostdin -n)

cat > fixture.srt <<'SRT'
1
00:00:00,300 --> 00:00:02,800
Synthetic caption, first scene.

2
00:00:04,000 --> 00:00:07,600
Synthetic caption, second scene.
SRT
cat > chapters.ffmetadata <<'CHAPTERS'
;FFMETADATA1
title=NodeHost synthetic fixture
[CHAPTER]
TIMEBASE=1/1000
START=0
END=4000
title=First test pattern
[CHAPTER]
TIMEBASE=1/1000
START=4000
END=8000
title=Second test pattern
CHAPTERS
"${ffmpeg[@]}" -f lavfi -i testsrc2=s=320x180:r=24 -f lavfi -i anullsrc=r=48000:cl=stereo \
  -i fixture.srt -i chapters.ffmetadata -t 8 -map 0:v -map 1:a -map 1:a -map 2:s -map_chapters 3 \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 48 -sc_threshold 0 \
  -c:a aac -c:s mov_text -metadata:s:a:0 language=eng -metadata:s:a:1 language=spa \
  -metadata:s:s:0 language=eng 'NodeHost 測試.mp4'
"${ffmpeg[@]}" -display_rotation 90 -i 'NodeHost 測試.mp4' -map 0:v -map 0:a -c copy rotated.mp4
"${ffmpeg[@]}" -i 'NodeHost 測試.mp4' -map 0:v -map 0:a -map 0:s -c copy -c:s srt multitrack.mkv
"${ffmpeg[@]}" -i 'NodeHost 測試.mp4' -map 0:v -map 0:a:0 -c:v libvpx-vp9 -c:a libopus fixture.webm
"${ffmpeg[@]}" -i fixture.srt fixture.vtt
head -c 2048 'NodeHost 測試.mp4' > truncated.mp4
printf 'NodeHost intentionally invalid fixture.\n' > invalid.media
