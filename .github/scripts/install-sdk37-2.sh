#!/usr/bin/env bash
# Official exact SDK; some older SDK managers do not understand the v3/v4
# repository schema that advertises minor API releases.
set -euo pipefail
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
test -n "$sdk"
manager="$sdk/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$manager" ]; then
  manager="$(find "$sdk/cmdline-tools" -type f -name sdkmanager | sort -V | tail -1)"
fi
test -x "$manager"
platform="$sdk/platforms/android-37.2"
tools="$sdk/build-tools/37.0.0"
if [ ! -s "$platform/android.jar" ] || [ ! -x "$tools/apksigner" ]; then
  "$manager" "platforms;android-37.2" "build-tools;37.0.0" || true
fi
# Fallback only when the requested official package is still missing, with both the
# published metadata SHA1 and independently checked SHA256 from the exact archive.
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
if [ ! -s "$platform/android.jar" ]; then
  curl --fail --silent --show-error --retry 3 \
    https://dl.google.com/android/repository/platform-37.2_r02.zip -o "$tmp/platform.zip"
  (cd "$tmp"; echo 'd52b3062af96f7c4dfdca5a479cd1db33ae83762  platform.zip' | sha1sum -c -;
    echo '17af98ec1427a1fed9ea278184aba71e53b87eca103655602f9fc64ef11ea4d3  platform.zip' | sha256sum -c -)
  unzip -q "$tmp/platform.zip" -d "$tmp/platform"
  mkdir -p "$sdk/platforms"
  test ! -e "$platform" || { echo "Incomplete SDK37.2 directory; refusing to overwrite"; exit 1; }
  mv "$tmp/platform/android-37.2" "$platform"
fi
if [ ! -x "$tools/apksigner" ]; then
  curl --fail --silent --show-error --retry 3 \
    https://dl.google.com/android/repository/build-tools_r37_linux.zip -o "$tmp/buildtools.zip"
  (cd "$tmp"; echo '70954e99f4c3d9d46ee70fa32624672fe7cd6ebe  buildtools.zip' | sha1sum -c -;
    echo '01af179347cbcd9c208b7f8171f7b21f6dd1d2f85bcd15e88caa51d5d7b86060  buildtools.zip' | sha256sum -c -)
  unzip -q "$tmp/buildtools.zip" -d "$tmp/buildtools"
  mkdir -p "$sdk/build-tools"
  test ! -e "$tools" || { echo "Incomplete build tools directory; refusing to overwrite"; exit 1; }
  mv "$tmp/buildtools/android-37.0" "$tools"
fi
test -s "$platform/android.jar"
grep -Fx 'AndroidVersion.ApiLevel=37.2' "$platform/source.properties"
test -x "$tools/apksigner"
grep -Fx 'Pkg.Revision=37.0.0' "$tools/source.properties"
