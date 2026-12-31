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
agp_tools="$sdk/build-tools/36.0.0" # Default required by the pinned AGP, alongside 37.0.0 verification tools.
if [ ! -s "$platform/android.jar" ] || [ ! -s "$platform/package.xml" ] ||
   [ ! -x "$tools/apksigner" ] || [ ! -x "$agp_tools/apksigner" ]; then
  "$manager" "platforms;android-37.2" "build-tools;37.0.0" "build-tools;36.0.0" || true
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
# A minor API platform extracted from the official zip also needs local package
# metadata (the old integer-only source.properties parser cannot resolve 37.2).
# Use an exact AOSP sdkmanager-generated metadata template and adjust ONLY its
# revision from 1 to the verified repository/zip revision 2.
if [ ! -s "$platform/package.xml" ]; then
  curl --fail --silent --show-error --retry 3 \
    'https://android.googlesource.com/platform/prebuilts/fullsdk/platforms/+/4ab1f777a110c0e28639ba5a8cc0367e3cb4ade7/android-37.2/package.xml?format=TEXT' \
    -o "$tmp/platform-metadata.b64"
  python3 - "$tmp/platform-metadata.b64" "$platform" <<'PYMETA'
import base64, hashlib, pathlib, sys, xml.dom.minidom as dom
encoded, platform = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
data = base64.b64decode(encoded.read_bytes())
assert hashlib.sha256(data).hexdigest() == "8e7087ed30fc9adf1b61579f656d9f8ad4262f0cfc24df2c8b0ac9799d1bb7cc"
document = dom.parseString(data)
package = document.getElementsByTagName("localPackage")[0]
assert package.getAttribute("path") == "platforms;android-37.2"
assert package.getElementsByTagName("api-level")[0].firstChild.nodeValue == "37.2"
assert package.getElementsByTagName("extension-level")[0].firstChild.nodeValue == "24"
assert "Pkg.Revision=2" in (platform / "source.properties").read_text().splitlines()
major = package.getElementsByTagName("revision")[0].getElementsByTagName("major")[0].firstChild
assert major.nodeValue == "1"
major.nodeValue = "2"
(platform / "package.xml").write_bytes(document.toxml(encoding="UTF-8"))
PYMETA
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
if [ ! -x "$agp_tools/apksigner" ]; then
  curl --fail --silent --show-error --retry 3 \
    https://dl.google.com/android/repository/build-tools_r36_linux.zip -o "$tmp/agptools.zip"
  (cd "$tmp"; echo 'b0b6376977657e8ad9b969bacf4093601da2c6fb  agptools.zip' | sha1sum -c -;
    echo '5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b  agptools.zip' | sha256sum -c -)
  unzip -q "$tmp/agptools.zip" -d "$tmp/agptools"
  mkdir -p "$sdk/build-tools"
  test ! -e "$agp_tools" || { echo "Incomplete AGP tools directory; refusing to overwrite"; exit 1; }
  mv "$tmp/agptools/android-16" "$agp_tools"
fi
test -s "$platform/android.jar"
test -s "$platform/package.xml"
grep -Fx 'AndroidVersion.ApiLevel=37.2' "$platform/source.properties"
test -x "$tools/apksigner"
grep -Fx 'Pkg.Revision=37.0.0' "$tools/source.properties"
test -x "$agp_tools/apksigner"
grep -Fx 'Pkg.Revision=36.0.0' "$agp_tools/source.properties"
