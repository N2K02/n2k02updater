#!/usr/bin/env python3
"""Verify the published sources JAR contains the manual updater, not removed install code."""
import pathlib
import sys
import zipfile

archive = pathlib.Path(sys.argv[1])
root = pathlib.Path(__file__).resolve().parents[2]
relative = "dev/n2k02/updater/UpdaterController.kt"
source = root / "updater/src/main/java" / relative
with zipfile.ZipFile(archive) as jar:
    names = jar.namelist()
    assert names.count(relative) == 1, "Updater controller source missing or duplicated"
    assert jar.read(relative) == source.read_bytes(), "Updater controller source mismatch"
    for name in names:
        assert not any(old in name for old in ("ISelfUpdateService", "SelfUpdateUserService", "AutoInstallPolicy")), name
    assert b"configureAutoInstall" not in jar.read(relative)
print("Verified manual-only updater sources JAR")
