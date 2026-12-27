# Building the Android media runtime

Run the build on Linux x86-64 with GNU Make, curl, pkg-config, Python 3, GNU binutils, GNU awk, gzip and xz. Install Android NDK 28.2.13676358. The NDK provides Clang 19.0.1 and Bionic for the Android 29 minimum supported by NodeHost. The target is AArch64 (`arm64-v8a`). Neither the build tools nor a separate executable installation is needed on the phone.

```sh
export ANDROID_NDK_HOME=/path/to/android-sdk/ndk/28.2.13676358
scripts/build_ffmpeg_android.sh
scripts/prepare_media_runtime.sh
flutter build apk --debug --target-platform android-arm64
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
```

`NODEHOST_MEDIA_DOWNLOADS` can point to a directory with the exact pinned source archives for an offline build. The script verifies every archive before extraction and uses a temporary build tree. Set `NODEHOST_BUILD_JOBS` to cap build parallelism. The staged artifact names are `libffmpeg_exec.so` and `libffprobe_exec.so`. Both are PIE executables with the Android linker as interpreter. The APK extracts them to its native library directory.

| Source | Version | SHA-256 |
| --- | --- | --- |
| FFmpeg release archive | 8.0.3 | `6136812ea6d4e68bdba27e33c2a94382711cdf4f8602ffef056ff792bd6f9818` |
| Cisco OpenH264 source archive | 2.7.0 | `5178775c8b440073e70920e97d195efff721c0e56d0a78cc82c919e95d54924d` |

The FFmpeg archive's detached signature was verified with the upstream signing fingerprint `FCF986EA15E6E293A5644F10B4322F04D67658D8`. The signed archive's source files also matched the upstream release tag at `8ae0b34901ba60a802f183ee75a250a9fc3e09a5`. [FFmpeg release verification](https://ffmpeg.org/download.html) · [OpenH264 2.7.0](https://github.com/cisco/openh264/releases/tag/v2.7.0)

The build emits `build/media-runtime/manifest.json` with the effective FFmpeg configure flags, enabled components, compiler details, and source pins. SHA-256 verification covers both executables, the manifest and license files. The ELF verifier checks the architecture, interpreter, PIE flag, dynamic dependencies and 16 KiB load alignment. APK verification checks the media manifest independently of the original Node and npm manifest. Run `zipalign -c -P 16 4` to verify APK alignment. The native executables use legacy extraction, so the APK check applies page alignment to applicable uncompressed native entries.

Run `scripts/test_media_runtime.sh` after installing the debug APK on an ADB-connected ARM64 device. The test generates a synthetic pattern and silent audio, tests FFprobe, packages HLS and DASH, and decodes the packaged segments under the app UID.

For a portable input fixture, run `scripts/generate_media_fixtures.sh` on a workstation FFmpeg that provides libx264, libvpx-vp9 and libopus. These are test-host dependencies. The generated test pattern, silent audio, captions and chapter metadata are synthetic. The Android acceptance runner generates its own equivalent input on the phone.
