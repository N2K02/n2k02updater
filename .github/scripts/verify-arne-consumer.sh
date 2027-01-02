#!/usr/bin/env bash
set -euo pipefail
version="${UPDATER_VERSION:?required exact staged updater version}"
page_size="${PAGE_SIZE:?required page size}"
profile="${CORE_PROFILE:-full}"
case "$profile" in full|slim) ;; *) exit 1 ;; esac
fixture="${RUNNER_TEMP:?}/arne-updater-fixture"
bash .github/scripts/prepare-arne-fixture.sh "$fixture"
gradle -PsmokeCoreProfile="$profile" -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=1 :smoke:verifySmokeTestDependencyParity --stacktrace
gradle -PsmokeCoreProfile="$profile" -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=2 :smoke:assembleRelease --stacktrace
cp smoke/build/outputs/apk/release/smoke-release.apk "$fixture/update.apk"
gradle -PsmokeCoreProfile="$profile" -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=1 :smoke:assembleRelease --stacktrace
host=smoke/build/outputs/apk/release/smoke-release.apk
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
tools="$sdk/build-tools/37.0.0"
"$tools/apksigner" verify "$host"
"$tools/apksigner" verify "$fixture/update.apk"
"$tools/zipalign" -c -P 16 4 "$host"
python3 - "$host" "$HOME/.m2/repository/dev/n2k02/updater/$version/updater-$version.aar" "$profile" <<'PY'
import re, struct, sys, zipfile
expected = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
found = {"libn2k02_network_jni.so": set()}
with zipfile.ZipFile(sys.argv[1]) as apk, zipfile.ZipFile(sys.argv[2]) as aar:
    assert not any(name.startswith("jni/") and name.endswith(".so") for name in aar.namelist()), "Updater must not ship an extra JNI library"
    assert not any("libn2k02_updater_metadata.so" in name for name in apk.namelist()), "Obsolete metadata JNI packaged"
    for name in apk.namelist():
        m = re.fullmatch(r"lib/([^/]+)/(libn2k02_network_jni\.so)", name)
        if not m: continue
        found[m.group(2)].add(m.group(1))
        data = apk.read(name)
        assert data[:4] == b'\x7fELF'
        # Both profiles share the same soname. Confirm the actual APK contains
        # the expected native API, not merely the selected Gradle coordinate.
        extended = b'Java_dev_n2k02_networkcore_ArnePassiveNative_sampleNative\0'
        assert (extended in data) == (sys.argv[3] == "full"), (name, sys.argv[3])
        order = '<' if data[5] == 1 else '>'
        if data[4] == 2:
            off = struct.unpack_from(order+'Q', data, 32)[0]
            ent, num = struct.unpack_from(order+'HH', data, 54)
            align_offset, align_format = 48, 'Q'
        else:
            off = struct.unpack_from(order+'I', data, 28)[0]
            ent, num = struct.unpack_from(order+'HH', data, 42)
            align_offset, align_format = 28, 'I'
        loads = [struct.unpack_from(order+align_format, data, off+i*ent+align_offset)[0]
                 for i in range(num) if struct.unpack_from(order+'I', data, off+i*ent)[0] == 1]
        assert loads and all(v >= 16384 for v in loads), (name, loads)
        print(name, loads)
assert all(abis == expected for abis in found.values()), found
PY
sudo -n python3 -u .github/scripts/arne-fixture-server.py "$fixture" > "$RUNNER_TEMP/arne-updater-fixture.log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
for i in $(seq 20); do
  curl --fail --silent --cacert "$fixture/ca.pem" https://127.0.0.1/repos/example/arne-smoke.invalid/releases/latest >/dev/null && break
  kill -0 "$server"; sleep 1
done
curl --fail --silent --cacert "$fixture/ca.pem" https://127.0.0.1/repos/example/arne-smoke.invalid/releases/latest >/dev/null
adb="$sdk/platform-tools/adb"
test "$("$adb" shell getconf PAGE_SIZE | tr -d '\r')" = "$page_size"
# CI-only isolated emulator: use the actual simulated Wi-Fi route, not cellular/ADB tunnelling.
"$adb" shell svc wifi enable
"$adb" shell svc data disable
"$adb" shell cmd wifi connect-network AndroidWifi open || true
"$adb" shell svc power stayon true
"$adb" shell input keyevent 82
"$adb" shell cmd wifi status || true
"$adb" logcat -c
smoke_status=0
gradle -PsmokeCoreProfile="$profile" -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=1 :updater:verifyArneConsumerRelease --stacktrace || smoke_status=$?
"$adb" logcat -d > "$RUNNER_TEMP/arne-updater-logcat.txt"
report_status=0
python3 - smoke/build/reports/androidTests/connected/release <<'PYREPORT' || report_status=$?
import pathlib, re, sys
root = pathlib.Path(sys.argv[1])
index = root / "index.html"
assert index.is_file(), "Missing actual instrumentation test report"
text = index.read_text()
counts = {kind: int(value) for value, kind in re.findall(
    r'<div class="counter">\s*(\d+)\s*</div>\s*<p>\s*(tests|failures|skipped)\s*</p>', text)}
print("Actual instrumentation report:", counts)
assert counts == {"tests": 1, "failures": 0, "skipped": 0}, counts
assert any("realUpdatePageDownloadsAndVerifiesSyntheticSignedNewerApk" in p.read_text()
           for p in root.rglob("*.html")), "The intended actual test was not reported"
PYREPORT

if [ "$smoke_status" -ne 0 ] || [ "$report_status" -ne 0 ] ||
   ! grep -F 'ARNE_UPDATER_NATIVE_OK' "$RUNNER_TEMP/arne-updater-logcat.txt" ||
   ! grep -F 'Bounded metadata preserved mixed-feed order and rejected truncation' "$RUNNER_TEMP/arne-updater-logcat.txt" ||
   ! grep -Fx 'FIXTURE_MANIFEST_OK client=updater' "$RUNNER_TEMP/arne-updater-fixture.log" ||
   ! grep -Fx 'FIXTURE_PROBE_OK' "$RUNNER_TEMP/arne-updater-fixture.log" ||
   ! grep -E 'FIXTURE_RANGE_OK [0-9]+ [1-9][0-9]{3,}$' "$RUNNER_TEMP/arne-updater-fixture.log"; then
  echo "Synthetic fixture smoke failed: Gradle=$smoke_status report=$report_status"
  grep -E 'UpdaterArneSmoke|N2K02Updater:.*ARNE|AndroidRuntime: (FATAL EXCEPTION|java\.|Caused by:)' \
    "$RUNNER_TEMP/arne-updater-logcat.txt" | tail -80 || true
  tail -40 "$RUNNER_TEMP/arne-updater-fixture.log"
  exit 1
fi

# Visual manual-update fixture on the isolated 4-KiB emulator.
# The existing signed ARNE smoke still runs unchanged on both page sizes.
if [ "$page_size" = 4096 ]; then
  # Separate visual fixture on the same signed host. Clear only the disposable
  # app between native transfer and visual permission tests
  # so neither cache nor fixture receipt can satisfy another gate.
  "$adb" install -r "$host"
  "$adb" shell pm clear dev.n2k02.updater.smoke | grep -Fx Success
  python3 .github/scripts/verify-update-palette.py "$adb" "$RUNNER_TEMP/updater-palette" \
    > "$RUNNER_TEMP/updater-palette.txt" 2>&1 || {
      cat "$RUNNER_TEMP/updater-palette.txt"
      "$adb" logcat -d > "$RUNNER_TEMP/updater-palette-logcat.txt"
      exit 1
    }
  cat "$RUNNER_TEMP/updater-palette.txt"
  grep -Fx 'UPDATER_NEUTRAL_ALL_SIGNED_PALETTES_OK cases=16' "$RUNNER_TEMP/updater-palette.txt"
  grep -Fx 'FIXTURE_VISUAL_PERMISSION_APK_OK' "$RUNNER_TEMP/arne-updater-fixture.log"

fi
