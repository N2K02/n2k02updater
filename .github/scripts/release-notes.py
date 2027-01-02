#!/usr/bin/env python3
"""Render exactly one curator-authored channel's delta, not old release bodies."""
import pathlib
import re
import sys

def select(text, channel):
    sections = {}
    current = None
    for line in text.splitlines():
        if not line.strip():
            continue
        if line in ("## Experimental", "## Stable"):
            current = line[3:]
            if current in sections:
                raise ValueError("duplicate channel")
            sections[current] = []
        elif current and re.fullmatch(r"- (Added|Fixed|Improved|Changed|Removed): [^\r\n]{3,160}", line):
            sections[current].append(line)
        else:
            raise ValueError("only concise channel-specific user bullets are allowed")
    if set(sections) != {"Experimental", "Stable"} or any(not 1 <= len(v) <= 8 for v in sections.values()):
        raise ValueError("each channel needs 1-8 user bullets")
    return "\n".join(sections[channel])

if __name__ == "__main__":
    if len(sys.argv) != 2 or sys.argv[1].capitalize() not in ("Experimental", "Stable"):
        raise SystemExit("usage: release-notes.py stable|experimental")
    print(select(pathlib.Path("RELEASE_NOTES.md").read_text(), sys.argv[1].capitalize()))
