#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
manifest="$PWD/native/metadata/Cargo.toml"
export CARGO_TARGET_DIR="$PWD/native/metadata/target"
if [[ "${1:-}" == "--host-only" ]]; then
  cargo +1.85.1 fmt --manifest-path "$manifest" --check
  cargo +1.85.1 clippy --locked --release --all-targets --manifest-path "$manifest" -- -D warnings
  cargo +1.85.1 test --locked --release --manifest-path "$manifest"
  cargo +1.85.1 build --locked --release --manifest-path "$manifest"
  exit 0
fi
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK and pinned NDK required}}"
ndk="$sdk/ndk/28.2.13676358"
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
grep -Eq '^Pkg.Revision *= *28[.]2[.]13676358$' "$ndk/source.properties"
test -x "$bin/llvm-readelf"
out="${1:?generated native output directory required}"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$bin/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_I686_LINUX_ANDROID_LINKER="$bin/i686-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android26-clang"
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=$PWD=updater"
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a i686-linux-android:x86 x86_64-linux-android:x86_64; do
  target="${pair%:*}"; abi="${pair#*:}"
  cargo +1.85.1 build --locked --release --manifest-path "$manifest" --target "$target"
  lib="$CARGO_TARGET_DIR/$target/release/libn2k02_updater_metadata.so"
  mkdir -p "$out/$abi"
  cp "$lib" "$out/$abi/libn2k02_updater_metadata.so"
  "$bin/llvm-readelf" -lW "$lib" | awk '$1=="LOAD" {n++; if($NF!="0x4000") bad=1} END {exit(n==0 || bad)}'
  "$bin/llvm-readelf" -sW "$lib" | grep -F 'Java_dev_n2k02_updater_NativeMetadataScanner_nativeScan'
  sha256sum "$lib"
done
