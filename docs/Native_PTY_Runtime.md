# Native PTY runtime

The broker uses Bionic `posix_openpt`, `grantpt`, `unlockpt`, and `ptsname_r` with a slave opened by `open`. It uses `setsid` and `TIOCSCTTY` for controlling-terminal setup. `execve` receives discrete arguments. A close-on-exec pipe distinguishes successful execution from child setup failure. The dedicated broker avoids forking from the multithreaded Android application or calling JNI in the child. `ppoll`, `waitid` and `waitpid` handle nonblocking relay and reaping. Bionic also provides `openpty` and `forkpty`. Explicit setup gives the broker control of close-on-exec flags and the startup pipe. [Bionic PTY implementation](https://android.googlesource.com/platform/bionic/+/refs/heads/main/libc/bionic/pty.cpp)

Gradle calls `scripts/prepare_terminal.sh` with Android NDK 28.2.13676358. It builds the ARM64 API 29 PIEs `libnh_pty.so` and `libnh_npm.so`, each linked with a 16 KiB maximum page size. The APK extracts these into `ApplicationInfo.nativeLibraryDir`. The npm PATH entry is a symlink to the packaged helper. The Kotlin runtime verifies both packaged binaries against the separate terminal asset manifest before launching them. The APK integrity script checks both manifests and verifies that npm’s Sigstore generated files are present.

```sh
ANDROID_NDK_HOME="$ANDROID_SDK_ROOT/ndk/28.2.13676358" scripts/prepare_terminal.sh
python3 test/host_pty.py
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
zipalign -c -P 16 4 build/app/outputs/flutter-apk/app-debug.apk
```

Use the NDK’s `llvm-readelf -h -lW` to check each terminal ELF's architecture, interpreter and segment alignment. Physical 16 KiB mode remains a separate device test. [Android page-size verification](https://developer.android.com/guide/practices/page-sizes)

The native terminal files are NodeHost source and introduce no linked third-party native library. The Flutter renderer is xterm.dart 4.0.0 with its pub-resolved dependencies. Flutter packages dependency notices in the APK. See the [xterm.dart MIT license](https://pub.dev/packages/xterm/license) and [zmodem MIT license](https://pub.dev/packages/zmodem/license). Node, npm, Cloudflare and existing launcher packaging retain their previous notices.
