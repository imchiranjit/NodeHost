# Android media performance

One instrumented run used a Xiaomi 2201116PI with Android 13/API 33 and 4 KiB pages. The fixture was an eight-second 320×180, 24 fps H.264 test pattern with two silent AAC tracks and one text subtitle. The adaptive ladder used 180p and 96p with two-second segments. The software pipeline used the default FFmpeg settings in NodeHost. Measurements include app coordination, I/O, validation and test polling.

| Operation | Observed wall time | Source duration divided by wall time |
| --- | ---: | ---: |
| Create synthetic fixture | 304 ms | — |
| Managed Node subprocess smoke | 620 ms | — |
| Inspect with FFprobe | 382 ms | — |
| Remux to Matroska | 2,451 ms | 3.2× |
| Transcode to 120p | 1,130 ms | 7.1× |
| Extract one audio track to WAV | 990 ms | 8.1× |
| Extract WebVTT subtitles | 852 ms | — |
| Generate a thumbnail | 691 ms | — |
| Generate sprite and VTT | 926 ms | — |
| Generate both HLS and DASH, two video representations each | 1,506 ms | 5.3× |
| Generate MPEG-TS HLS with WebVTT subtitle rendition | 1,120 ms | 7.1× |
| Cancel and reap an active encoder | 650 ms | — |

Media3 rendered the first frame in 1,291 ms for fMP4 HLS, 626 ms for DASH and 642 ms for the MPEG-TS HLS subtitle fixture. These are measurements of a short, low-resolution workload on one phone. These runs did not measure sustained thermal behavior, Android memory pressure, per-command CPU/RSS peaks, LAN throughput, or hardware and shared-segment comparisons.

## Direct runtime benchmarks

`scripts/benchmark_media_runtime.sh` ran the extracted executables under the app UID on the same phone. Five invocations measured median startup of **66 ms** for FFmpeg and **60 ms** for FFprobe. The eight-second test pattern packaged via stream copy in **102 ms** for HLS fMP4 and **99 ms** for DASH fMP4. The directories allocated **412 KiB** and **432 KiB** respectively.

A paced three-second 384×216 software H.264 encode used **34.8% of one CPU core** over a 0.6-second sample and **7,992 KiB RSS** at sampling time. A loopback Node.js origin reported **3.58 ms** median over 16 requests before the encode and **6.44 ms** over 16 requests during it. This single bounded comparison measures concurrent activity on this phone.
