#!/usr/bin/env python3
"""Verify the published sources JAR contains versioned AIDL, not a random compiler path."""
import pathlib
import sys
import zipfile

archive = pathlib.Path(sys.argv[1])
root = pathlib.Path(__file__).resolve().parents[2]
relative = "dev/n2k02/updater/ISelfUpdateService"
source = root / "updater/src/main/aidl" / (relative + ".aidl")
with zipfile.ZipFile(archive) as jar:
    assert jar.namelist().count(relative + ".aidl") == 1, "AIDL source missing or duplicated"
    assert jar.read(relative + ".aidl") == source.read_bytes(), "AIDL source mismatch"
    assert relative + ".java" not in jar.namelist(), "Generated AIDL must not enter sources JAR"
print("Verified versioned AIDL interface in sources JAR")
