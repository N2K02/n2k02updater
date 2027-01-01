#!/usr/bin/env python3
"""Inspect actual signed shared Updater UI in the disposable 4 KiB smoke host.

All phase data is synthetic; production controller/Compose page renders it.
No screenshot fixture or production API/guard override is used.
"""
from collections import Counter
import json
import re
import shlex
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path

def paeth(a, b, c):
    p = a + b - c
    da, db, dc = abs(p-a), abs(p-b), abs(p-c)
    return a if da <= db and da <= dc else b if db <= dc else c


def sample_png(data, region=None, horizontal_run=None):
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise AssertionError("Expected Android PNG screenshot")
    i = 8
    payload = []
    width = height = bpp = 0
    while i + 12 <= len(data):
        length, kind = struct.unpack_from(">I4s", data, i)
        start, end = i + 8, i + 8 + length
        if end + 4 > len(data):
            raise AssertionError("Truncated PNG chunk")
        body = data[start:end]
        i = end + 4
        if kind == b"IHDR":
            width, height, depth, color, compression, filt, interlace = struct.unpack(">IIBBBBB", body)
            if (depth, compression, filt, interlace) != (8, 0, 0, 0) or color not in (2, 6):
                raise AssertionError("Unsupported Android PNG format")
            if not (0 < width <= 5000 and 0 < height <= 5000 and width*height <= 12_000_000):
                raise AssertionError("Oversize or invalid screenshot")
            bpp = 3 if color == 2 else 4
        elif kind == b"IDAT":
            payload.append(body)
        elif kind == b"IEND":
            break
    if not payload or not bpp:
        raise AssertionError("PNG lacks pixels")
    raw = zlib.decompress(b"".join(payload))
    stride = width * bpp
    if len(raw) != height*(stride+1):
        raise AssertionError("PNG has invalid row size")
    samples = {name: Counter() for name in ("header", "body", "navigation")}
    previous = bytes(stride)
    step = max(1, min(width, height)//180)
    if region is not None:
        x1,y1,x2,y2=region
        x1=max(0,x1);y1=max(0,y1);x2=min(width,x2);y2=min(height,y2)
        assert x1<x2 and y1<y2, "No visible screenshot region"
        samples={"region":Counter()}
        step=1
    longest = 0
    for y in range(height):
        offset = y*(stride+1)
        filter_type = raw[offset]
        row = bytearray(raw[offset+1:offset+1+stride])
        if filter_type == 1:
            for x in range(bpp, stride):
                row[x] = (row[x]+row[x-bpp]) & 255
        elif filter_type == 2:
            row = bytearray((a+b)&255 for a,b in zip(row,previous))
        elif filter_type in (3,4):
            for x in range(stride):
                a = row[x-bpp] if x >= bpp else 0
                b = previous[x]
                c = previous[x-bpp] if x >= bpp else 0
                prediction = (a+b)//2 if filter_type == 3 else paeth(a,b,c)
                row[x] = (row[x]+prediction)&255
        elif filter_type != 0:
            raise AssertionError("Unknown PNG filter")
        previous = row
        if region is not None:
            if y1 <= y < y2:
                pixels=(tuple(row[x:x+3]) for x in range(x1*bpp,x2*bpp,bpp))
                if horizontal_run is None:
                    samples["region"].update(pixels)
                else:
                    run=0
                    for color in pixels:
                        run=run+1 if color==horizontal_run else 0
                        longest=max(longest,run)
            if y>=y2: break
            continue
        if y % step:
            continue
        pos = y/height
        band = ("header" if .035 <= pos < .12 else "body" if .12 <= pos < .85
                else "navigation" if .86 <= pos < .97 else None)
        if band:
            samples[band].update(tuple(row[x:x+3]) for x in range(0,stride,bpp*step))
    return longest if horizontal_run is not None else samples


PACKAGE="dev.n2k02.updater.smoke"
SCENARIOS={
    "available":("New update available","Download update","primary"),
    "current":("You're up to date","Check again","tertiary"),
    "failed":("Update needs attention","Check again","error"),
    "permission":("Installation permission needed","Allow installation","error"),
}

def parse_color(text):
    # Android overlay lookup prints a raw color or a reference -> resolved color.
    m=re.fullmatch(r"(?:@[0-9]{1,10} -> )?(?:#|0x)([0-9a-fA-F]{6}|[0-9a-fA-F]{8})",text.strip())
    if not m:
        raise AssertionError(f"Unresolved color {text[:180]!r}")
    raw=m.group(1)
    if len(raw)==8:
        assert raw[:2].lower()=="ff","Transparent role"
        raw=raw[2:]
    return tuple(int(raw[i:i+2],16) for i in (0,2,4))

def resolved_fixture_roles(log, phase, dark, aliases):
    # A marker from the current signed smoke PID and exact expected phase/mode.
    # The independent verified Theme resolver may intentionally differ from
    # raw framework error tokens (Material3 uses a fixed semantic palette).
    keys=("surface","on_surface","primary","on_primary","tertiary","error")
    pattern=(r"phase="+re.escape(phase)+r" dark="+str(dark).lower()+r" dynamic=true"+
             "".join(r" "+key+r"=([0-9a-f]{8})" for key in keys))
    matching=re.findall(pattern,log)
    if not matching:return None
    resolved={key:parse_color("#"+value) for key,value in zip(keys,matching[-1])}
    if any(resolved[key]!=value for key,value in aliases.items()):return None
    return resolved

def bounds(node):
    match=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",node.get("bounds",""))
    assert match, "Missing accessibility bounds"
    x1,y1,x2,y2=map(int,match.groups())
    assert x1<x2 and y1<y2, "Empty accessibility bounds"
    return x1,y1,x2,y2

def contrast(a,b):
    def luminance(rgb):
        values=[v/255 for v in rgb]
        values=[v/12.92 if v<=.04045 else ((v+.055)/1.055)**2.4 for v in values]
        return sum(k*v for k,v in zip((.2126,.7152,.0722),values))
    lo,hi=sorted((luminance(a),luminance(b)))
    return (hi+.05)/(lo+.05)

def assert_pixels(raw,region,colors,minimum_fraction):
    pixels=sample_png(raw,region=region)["region"]
    total=sum(pixels.values())
    assert total>0
    for key,value in colors.items():
        required=max(20,int(total*minimum_fraction.get(key,0)))
        assert pixels[value]>=required,(key,value,pixels[value],required,region)
    return {k:pixels[v] for k,v in colors.items()}

def self_test():
    assert parse_color("@17170499 -> #ff252525")== (37,37,37)
    for bad in ("@123","@123 -> #10252525","junk -> #ff252525","#ff252525\n#000000"):
        try:parse_color(bad)
        except AssertionError:pass
        else:raise AssertionError("Accepted invalid resolved-role evidence")
    assert bounds(ET.fromstring('<node bounds="[1,2][3,4]"/>'))==(1,2,3,4)
    assert contrast((255,255,255),(0,0,0))==21.0
    assert contrast((244,244,244),(37,37,37))>4.5
    marker="phase=failed dark=false dynamic=true surface=ffe5eae2 on_surface=ff181d18 primary=ff2e6a44 on_primary=ffffffff tertiary=ff3a646f error=ffb3261e"
    aliases={"surface":(229,234,226),"on_surface":(24,29,24),"primary":(46,106,68),"on_primary":(255,255,255)}
    assert resolved_fixture_roles(marker,"failed",False,aliases)["error"]==(179,38,30)
    assert resolved_fixture_roles(marker,"failed",True,aliases) is None
    assert resolved_fixture_roles(marker,"failed",False,dict(aliases,primary=(1,2,3))) is None
    print("Palette verifier self-test passed")

def run(adb,output):
    output=Path(output);output.mkdir(parents=True,exist_ok=True)
    def a(*args,binary=False,timeout=40):
        r=subprocess.run([adb,*args],capture_output=True,timeout=timeout,check=True)
        return r.stdout if binary else r.stdout.decode(errors="replace").strip()
    def sh(*args):return a("shell",*args)
    assert sh("getprop","ro.kernel.qemu")=="1","Visual fixture is disposable-emulator only"
    assert sh("getconf","PAGE_SIZE")=="4096","Visual fixture assigned to actual 4 KiB consumer"
    assert "versionCode=1 " in sh("dumpsys","package",PACKAGE),"Expected signed fixture version 1"
    def role(name,android=False):
        return parse_color(sh("cmd","overlay","lookup",PACKAGE,
                           ("android" if android else PACKAGE)+":color/"+name))
    def roles(dark):
        return {
            "surface":role("n2k02_surface_container_high"),
            "on_surface":role("n2k02_on_surface"),
            "primary":role("n2k02_control_accent"),
            "on_primary":role("n2k02_control_on_accent"),
        }
    def health():
        assert PACKAGE not in a("logcat","-b","crash","-d"),"Signed updater crashed"
        assert f"ANR in {PACKAGE}" not in a("logcat","-b","system","-d"),"Signed updater ANR"
    def launch(phase):
        result=sh("am","start","-W","-n",PACKAGE+"/.SmokeActivity","--es","visual_phase",phase,
                  "-f","0x10008000")
        assert "Status: ok" in result,result
    def nodes():
        sh("uiautomator","dump","/sdcard/n2k02-updater-visual.xml")
        return list(ET.fromstring(sh("cat","/sdcard/n2k02-updater-visual.xml")).iter("node"))
    def find(label,phase,scroll=False,timeout=45):
        deadline=time.monotonic()+timeout
        while time.monotonic()<deadline:
            try:
                all_nodes=nodes()
            except (subprocess.CalledProcessError,ET.ParseError):
                time.sleep(2);continue
            labels={n.get("text","") for n in all_nodes}
            # Recover only a verified unrelated emulator launcher modal, never an app ANR.
            modal="Quickstep isn't responding"
            if modal in labels:
                health()
                assert not any(x.endswith("isn't responding") and x!=modal for x in labels)
                wait=[n for n in all_nodes if n.get("text")=="Wait"]
                assert len(wait)==1,"Unknown emulator launcher dialog"
                x1,y1,x2,y2=bounds(wait[0])
                sh("input","tap",str((x1+x2)//2),str((y1+y2)//2))
                time.sleep(3);launch(phase);continue
            assert not any(x.endswith("isn't responding") for x in labels),"Unexpected ANR dialog"
            match=[n for n in all_nodes if n.get("package")==PACKAGE and label in
                   (n.get("text"),n.get("content-desc")) and n.get("bounds")]
            if match:
                health()
                return bounds(match[-1])
            if scroll:
                size=re.findall(r"(\d+)x(\d+)",sh("wm","size"))[-1]
                w,h=map(int,size)
                sh("input","swipe",str(w//2),str(h*7//10),str(w//2),str(h*4//10),"300")
            time.sleep(2)
        raise AssertionError(f"Actual signed updater label not visible: {phase} {label}")
    def capture(phase,dark,seed_index,alias_values):
        title,cta,accent=SCENARIOS[phase]
        title_bounds=find(title,phase,timeout=150 if phase=="permission" else 45)
        role_values=None
        for _ in range(12):
            pid=sh("pidof",PACKAGE)
            assert re.fullmatch(r"[0-9]+",pid),"Expected one real signed smoke PID"
            log=a("logcat","-d","--pid="+pid,"-s","UpdaterPaletteFixture:I","*:S")
            role_values=resolved_fixture_roles(log,phase,dark,alias_values)
            if role_values is not None:break
            time.sleep(.5)
        assert role_values is not None,"Current resolver roles did not match actual Android primary/surface aliases"

        time.sleep(1)
        raw=a("exec-out","screencap","-p",binary=True)
        w,h=struct.unpack(">II",raw[16:24])
        prefix=f"{phase}-{'dark' if dark else 'light'}-{seed_index}"
        (output/(prefix+"-hero.png")).write_bytes(raw)
        x1,y1,x2,y2=title_bounds
        pad=max(8,w//24)
        hero=(max(0,w//18),max(0,y1-pad),min(w,w*17//18),min(h,y2+2*pad))
        seen=assert_pixels(raw,hero,{"neutral":role_values["surface"],"text":role_values["on_surface"],
                                   "accent":role_values[accent]},{"neutral":.35})
        assert contrast(role_values["surface"],role_values["on_surface"])>=4.5,"Unreadable status text"
        assert contrast(role_values["surface"],role_values[accent])>=3,"Unreadable status icon"
        if dark:assert role_values["surface"]==(37,37,37),"Expected exact neutral charcoal high surface"
        button=find(cta,phase,scroll=True)
        time.sleep(1)
        raw=a("exec-out","screencap","-p",binary=True)
        (output/(prefix+"-cta.png")).write_bytes(raw)
        button_seen=assert_pixels(raw,button,{"primary":role_values["primary"],
                                            "on_primary":role_values["on_primary"]},{"primary":.25})
        assert contrast(role_values["primary"],role_values["on_primary"])>=4.5,"Unreadable primary action"
        health()
        print(f"UPDATER_PALETTE {prefix}: surface={role_values['surface']} accent={role_values[accent]} "
              f"primary={role_values['primary']} hero={seen} CTA={button_seen}",flush=True)
    key="theme_customization_overlay_packages"
    original=sh("settings","get","secure",key)
    night=re.search(r"Night mode:\s*(auto|yes|no)",sh("cmd","uimode","night"))
    assert night,"Unknown original night mode"
    old_font=sh("settings","get","system","font_scale")
    old_install=sh("cmd","appops","get",PACKAGE,"REQUEST_INSTALL_PACKAGES")
    appop=re.search(r"REQUEST_INSTALL_PACKAGES:\s*(allow|deny|ignore|default|foreground)",old_install)
    old_install_mode=appop.group(1) if appop else "default"
    completed=0
    try:
        # Revoke only synthetic fixture's install permission; no package install
        # is allowed in visual mode and the host guard also explicitly denies it.
        sh("cmd","appops","set",PACKAGE,"REQUEST_INSTALL_PACKAGES","deny")
        sh("settings","put","system","font_scale","1.3")
        for phase in SCENARIOS:
            # Keep controller alive across color and dark-mode changes; the
            # exact signed production UI is recreated by Android normally.
            launch(phase)
            for dark in (False,True):
                sh("cmd","uimode","night","yes" if dark else "no")
                time.sleep(3)
                previous=None
                for index,seed in enumerate(("006E3C","B3261E"),1):
                    payload=json.dumps({"android.theme.customization.system_palette":seed,
                                        "android.theme.customization.theme_style":"TONAL_SPOT"},
                                       separators=(",",":"))
                    sh("settings put secure "+key+" "+shlex.quote(payload))
                    observed=None
                    for _ in range(22):
                        time.sleep(2)
                        current=roles(dark)
                        if current==observed and (previous is None or current["primary"]!=previous):break
                        observed=current
                    else:raise AssertionError("Android system palette did not settle or change with second seed")
                    previous=current["primary"]
                    launch(phase)
                    capture(phase,dark,index,current)
                    completed+=1
        assert completed==16
        assert "versionCode=1 " in sh("dumpsys","package",PACKAGE),"Visual fixture unexpectedly installed an update"
        print("UPDATER_NEUTRAL_ALL_SIGNED_PALETTES_OK cases=16",flush=True)
    finally:
        sh("cmd","appops","set",PACKAGE,"REQUEST_INSTALL_PACKAGES",old_install_mode)
        if original=="null":sh("settings","delete","secure",key)
        else:sh("settings put secure "+key+" "+shlex.quote(original))
        if old_font=="null":sh("settings","delete","system","font_scale")
        else:sh("settings","put","system","font_scale",old_font)
        sh("cmd","uimode","night",night.group(1))
        sh("am","force-stop",PACKAGE)
        sh("rm","-f","/sdcard/n2k02-updater-visual.xml")

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:self_test()
    else:run(*sys.argv[1:3])
