#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
command -v flutter
# Generate the SDK-specific Gradle wrapper/local project metadata in a temporary project.
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
flutter create --platforms=android --org com.nodehost --project-name nodehost "$tmp/nodehost"
cp "$tmp/nodehost/android/gradlew" "$tmp/nodehost/android/gradlew.bat" android/
mkdir -p android/gradle/wrapper
cp "$tmp/nodehost/android/gradle/wrapper/gradle-wrapper.jar" android/gradle/wrapper/
cat > android/gradle/wrapper/gradle-wrapper.properties <<'PROPS'
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-8.9-bin.zip
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
PROPS
chmod +x android/gradlew
flutter pub get
