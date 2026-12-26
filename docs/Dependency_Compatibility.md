# Dependency compatibility

NodeHost uses Node.js 26.13.0 and npm 11.6.2 on Android ARM64. Version resolution, tag validation, range matching, release sorting and comparisons use npm’s bundled `npm-package-arg` and `semver`.

The package detail screen can report `METADATA_COMPATIBLE`, `POTENTIAL_NATIVE_REQUIREMENT`, `PLATFORM_MISMATCH`, `ENGINE_MISMATCH`, `DEPRECATED` and `UNKNOWN`. It also shows prerelease or lifecycle-script indicators where available. Indicators depend on the selected version. OS and CPU restrictions are checked against `android` and `arm64`. Native hints include known build and prebuild tooling and a package’s script metadata. Packages such as sharp, canvas, better-sqlite3, bcrypt and node-pty must be reviewed per release.

Metadata checks are advisory. npm retains its platform restrictions, and the app does not force installation around EBADPLATFORM. A successful install verifies a compatible-looking dependency state and project files, while application behavior still needs testing. Full native addon compilation, desktop executable shebangs and third-party Node binaries are outside the supported workflow.

Lifecycle scripts default to disabled on every install. Allowing them requires an explicit project trust decision and a separate per-operation choice. Android’s system shell and APK Node executable are supplied through a controlled environment. Commands needing another shell, desktop executables or native builds may fail. The operation logs show npm diagnostics.
