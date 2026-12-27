# Android Git runtime

## Runtime selection

| Approach | Evaluation |
|---|---|
| Native Git | Cross-build upstream Git as an Android ARM64 PIE. Git's built-in commands serve the Kotlin API and the Android PTY. Smart HTTPS uses a second packaged PIE linked to libcurl and mbed TLS. |
| libgit2 through JNI | Viable for an API-only design. It requires JNI ownership of repository and callback lifetimes, and an independent terminal command surface. |
| JGit | Viable for a Java-first API with a separately verified Android dependency set and transport. It does not provide the native Git command interface expected by the terminal. |

The native build targets Android API 29 with NDK 28.2.13676358. The source pin is Git 2.56.1 at commit `03b41523c576f26ad34085378717a0c1b287470f`. libcurl 8.24.0 and mbed TLS 3.6.8 are linked statically into the HTTPS helper. Both binaries use Android zlib. Git's C implementation runs without optional Rust or pthread support, gettext, iconv, Perl, Python and Tcl/Tk. No desktop Git executable or third-party Android app is required.

## Build and package

The source archives and expected SHA-256 digests are in [build_git_android.sh](../scripts/build_git_android.sh). The build uses Linux x86-64, CMake 4.2.3, Ninja 1.13.2 and GNU Make 4.4.1. Cached source archives can be supplied through `NODEHOST_GIT_DOWNLOADS` for a network-free build. The source archives are checked even when cached.

```sh
export ANDROID_NDK_HOME="$ANDROID_SDK_ROOT/ndk/28.2.13676358"
scripts/build_git_android.sh
scripts/verify_git_runtime.sh
scripts/prepare_git_runtime.sh
```

APK native library extraction publishes `libgit_exec.so` and `libgit_remote_https.so` under Android's installed native library directory. Session command names are symlinks to those installed files. The app does not copy executables into its writable home. The symlink for `git-remote-https` is resolved through `GIT_EXEC_PATH`. The terminal also resolves local upload-pack and receive-pack command names to the same installed Git executable. An empty template directory disables upstream sample templates and hooks at initialization. The Git manifest is independent of the Node.js and npm manifest so Git packaging does not change the existing npm extraction identity.

The HTTPS helper uses platform CA certificates. Android 14 and later prefer the Conscrypt APEX certificate directory when populated. Earlier devices use the system CA directory. Managed requests retain hostname and certificate verification. SSH, plain HTTP, remote shell transports, desktop credential helpers, recursive submodules, Git LFS, and scripted desktop commands are outside the managed transport.

## Distribution

The Git executable and linked helper are distributed under GPLv2. mbed TLS offers a choice of Apache-2.0 or GPL-2.0-or-later. The combined helper uses the GPL option. libcurl retains its upstream license. Preserve the bundled notices. When distributing binaries, make the matching complete Git, curl and mbed TLS source archives and NodeHost's build scripts available according to the applicable license obligations. The source archive URLs, versions and integrity pins are recorded in the build script. Android system libraries are supplied by the Android device.

## Android proof

The installed runtime reported ARM64 Git 2.56.1 and the pinned source commit. The first checkout probe exposed Bionic's missing GECOS value during reflog identity fallback. The final build uses Git's `NO_GECOS_IN_PWENT` configuration. On the phone, local initialization, a commit, a branch switch, a shallow public HTTPS Express clone and fetch passed. A separate app-private bare repository passed clone, fetch, fast-forward pull and push. [Physical-device results](Device_Test_Results_V0.8.0.md)
