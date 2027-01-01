#!/usr/bin/env bash
set -euo pipefail
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK required}}"
"$sdk/cmdline-tools/latest/bin/sdkmanager" "ndk;28.2.13676358"
rustup toolchain install 1.85.1 --profile minimal --component rustfmt --component clippy
rustup target add --toolchain 1.85.1 aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
bash .github/scripts/build-metadata.sh --host-only
