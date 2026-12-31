#!/usr/bin/env bash
set -euo pipefail
version="${UPDATER_VERSION:?required exact staged updater version}"
page_size="${PAGE_SIZE:?required page size}"
fixture="${RUNNER_TEMP:?}/arne-updater-fixture"
bash .github/scripts/prepare-arne-fixture.sh "$fixture"
gradle -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=1 :smoke:verifySmokeTestDependencyParity --stacktrace
gradle -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=2 :smoke:assembleRelease --stacktrace
cp smoke/build/outputs/apk/release/smoke-release.apk "$fixture/update.apk"
gradle -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=1 :smoke:assembleRelease --stacktrace
host=smoke/build/outputs/apk/release/smoke-release.apk
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
tools="$sdk/build-tools/37.0.0"
"$tools/apksigner" verify "$host"
"$tools/apksigner" verify "$fixture/update.apk"
"$tools/zipalign" -c -P 16 4 "$host"
python3 - "$host" <<'PY'
import re, struct, sys, zipfile
expected = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
found = set()
with zipfile.ZipFile(sys.argv[1]) as apk:
    for name in apk.namelist():
        m = re.fullmatch(r"lib/([^/]+)/libn2k02_network_jni.so", name)
        if not m: continue
        found.add(m.group(1))
        data = apk.read(name)
        assert data[:4] == b'\x7fELF'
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
assert found == expected, found
PY
python3 -u .github/scripts/arne-fixture-server.py "$fixture" > "$RUNNER_TEMP/arne-updater-fixture.log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
for i in $(seq 20); do
  curl --fail --silent --cacert "$fixture/ca.pem" https://127.0.0.1:18443/stable.json >/dev/null && break
  kill -0 "$server"; sleep 1
done
curl --fail --silent --cacert "$fixture/ca.pem" https://127.0.0.1:18443/stable.json >/dev/null
adb="$sdk/platform-tools/adb"
test "$("$adb" shell getconf PAGE_SIZE | tr -d '\r')" = "$page_size"
"$adb" shell svc wifi enable
"$adb" shell input keyevent 82
"$adb" logcat -c
smoke_status=0
gradle -ParneSmoke=true -PupdaterVersion="$version" -PsmokeVersion=1 :updater:verifyArneConsumerRelease --stacktrace || smoke_status=$?
"$adb" logcat -d > "$RUNNER_TEMP/arne-updater-logcat.txt"
test "$smoke_status" = 0
grep -F "ARNE_UPDATER_NATIVE_OK" "$RUNNER_TEMP/arne-updater-logcat.txt"
# Genuine exact-range payload request, not simply the one-byte preflight.
grep -E 'FIXTURE_RANGE_OK [0-9]+ [1-9][0-9]{3,}$' "$RUNNER_TEMP/arne-updater-fixture.log"
