#!/usr/bin/env python3
"""Real signed, minified synthetic host; only on the disposable CI emulator."""
import os
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

self_test = sys.argv[1:] == ["--self-test"]
adb, host, fixture, shizuku = ("", "", "", "") if self_test else sys.argv[1:]
pkg = "dev.n2k02.updater.smoke"
manager = "moe.shizuku.privileged.api"
toggle = "Automatic installation (Shizuku)"

def a(*args, timeout=40):
    return subprocess.check_output([adb,*args], text=True, stderr=subprocess.STDOUT, timeout=timeout).strip()

def wait_for(action, seconds=90):
    end=time.monotonic()+seconds
    while time.monotonic() < end:
        result=action()
        # ElementTree leaf nodes are falsey; a matched accessibility node is valid.
        if isinstance(result, ET.Element) or result:
            return result
        time.sleep(1)
    raise AssertionError("bounded synthetic UI wait failed")

def version():
    line = a("shell","pm","list","packages","--show-versioncode",pkg)
    match = re.search(r"package:"+re.escape(pkg)+r"\s+versionCode:(\d+)",line)
    return int(match.group(1)) if match else None

def nodes():
    try:
        a("shell","uiautomator","dump","/sdcard/n2k02-updater-fixture.xml")
        return list(ET.fromstring(a("shell","cat","/sdcard/n2k02-updater-fixture.xml")).iter("node"))
    except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
        return []

def node_matches(n, label, package=pkg):
    return n.get("package") == package and (
        label in n.get("text", "") or label in n.get("content-desc", ""))

def matching(label, package=pkg):
    return next((n for n in nodes() if node_matches(n, label, package)), None)

def update_page_present(snapshot):
    return any(node_matches(n, label) for n in snapshot
               for label in ("Update available", "Download", "Check for updates"))

def tap(node):
    x1,y1,x2,y2=map(int,re.findall(r"\d+",node.attrib["bounds"]))
    assert x2>x1 and y2>y1
    a("shell","input","tap",str((x1+x2)//2),str((y1+y2)//2))

def start(active):
    a("shell","am","force-stop",pkg)
    a("shell","am","start","-W","-n",pkg+"/.SmokeActivity","--ez","auto_fixture","true",
      "--ez","active_fixture",str(active).lower())
    wait_for(lambda: update_page_present(nodes()))

def enable():
    node=wait_for(lambda: matching(toggle))
    # Accessibility switch state may be a merged row rather than a child with text.
    switch=next((n for n in nodes() if n.get("package")==pkg and n.get("checkable")=="true"
                 and n.get("checked")=="false" and toggle in n.get("text","")),None)
    assert switch is not None or node.get("checked")=="false", "default-off toggle not observed"
    tap(node)
    # Real Shizuku permission dialog only; no permission grant via database or command.
    deadline=time.monotonic()+55
    while time.monotonic()<deadline:
        opts=nodes()
        grant=next((n for n in opts if n.get("package")==manager and
                    n.get("text","").strip().lower() in ("allow all the time","allow")),None)
        if grant is not None:
            tap(grant); return
        if any(n.get("package")==pkg and toggle in n.get("text","") and
               n.get("checked")=="true" for n in opts):
            return
        if version()==2: return
        time.sleep(1)
    raise AssertionError("Shizuku consent was not observed")

if self_test:
    leaf = ET.Element("node", text="Download", package=pkg)
    unrelated = ET.Element("node", text="Download", package="test.other")
    assert wait_for(lambda: leaf, seconds=1) is leaf
    assert wait_for(lambda: True, seconds=1) is True
    assert update_page_present([leaf])
    assert not update_page_present([unrelated])
    assert not update_page_present([])
    print("AUTO_INSTALL_FIXTURE_HELPERS_OK")
    sys.exit(0)

assert a("shell","id","-u")=="2000"
a("install","-r",host,timeout=180)
assert version()==1
# Before starting Shizuku the option must be absent.
start(True)
assert matching(toggle) is None
a("install","-r",shizuku,timeout=180)
# Official Shizuku shell starter, no root and no privileged setting changes.
location=a("shell","pm","path",manager).splitlines()[0].removeprefix("package:")
assert re.fullmatch(r"/data/app/[A-Za-z0-9_./=~+-]+/base\.apk",location)
native=re.search(r"(?m)^\s*nativeLibraryDir=([^\s]+)",a("shell","dumpsys","package",manager))
# Installed manager reports legacyNativeLibraryDir on some Android versions.
if not native:
    native=re.search(r"(?m)^\s*legacyNativeLibraryDir=([^\s]+)",a("shell","dumpsys","package",manager))
assert native
starter=native.group(1)
if not starter.endswith("/x86_64"):
    starter += "/x86_64"
starter += "/libshizuku.so"
assert re.fullmatch(r"/data/app/[A-Za-z0-9_./=~+-]+/lib/x86_64/libshizuku\.so",starter)
a("shell","am","start","-W","-n",manager+"/moe.shizuku.manager.MainActivity")
a("shell",starter,"--apk="+location,timeout=40)
# CI-only synthetic notification permission. Shizuku auth is still granted through actual UI.
a("shell","pm","grant",pkg,"android.permission.POST_NOTIFICATIONS")
start(True)
enable()
wait_for(lambda: matching("An active session is using this app"))
assert version()==1
wait_for(lambda: pkg in a("shell","dumpsys","notification") and
                 "n2k02-updater-manual" in a("shell","dumpsys","notification"))
# A blocked release remains manual-only after a new idle session and process.
start(False)
wait_for(lambda: matching("This update requires manual installation"))
assert version()==1
print("AUTO_INSTALL_ACTIVE_MANUAL_ONLY_OK",flush=True)
# Reset the isolated synthetic host between test cases, no product/device data.
a("shell","pm","clear",pkg)
assert version()==1
a("shell","pm","grant",pkg,"android.permission.POST_NOTIFICATIONS")
start(False)
enable()
wait_for(lambda: version()==2,seconds=240)
assert version()==2
print("AUTO_INSTALL_SIGNED_SELF_UPDATE_OK",flush=True)
