# Media runtime

NodeHost packages Android ARM64 FFmpeg and FFprobe 8.0.3. They execute directly from the APK-extracted native library directory. Runtime availability requires both executables and a matching independent SHA-256 manifest.

Media Tools can verify the files and run `-version`, `-buildconf`, `-formats`, `-encoders`, `-decoders`, `-filters`, `-protocols`, and `-hwaccels`. NodeHost caches the report for the current app process and resets it after a manual verification. Runtime indicators and physically tested codec paths are different measurements.

Trust the media binaries shipped with the installed APK. Upgrade the APK in place to replace them. [Build guide](FFmpeg_Android_Build.md) · [Codec capabilities](Media_Codec_Capabilities.md)
