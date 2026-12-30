#!/usr/bin/env python3
"""Scans APKs for dex files whose id tables do not fit the 16 bit limit."""
import os, struct, sys, zipfile

LIMIT = 65536
ROOTS = ["/sdcard/Download", "/sdcard/Download/DSH-Go", "/sdcard/DCIM", "/sdcard"]
MAX_DEPTH = int(sys.argv[1]) if len(sys.argv) > 1 else 3


def pools(dex_bytes):
    if len(dex_bytes) < 0x70 or dex_bytes[:4] != b"dex\n":
        return None
    names = ["strings", "types", "protos", "fields", "methods", "classes"]
    out = {}
    for name, off in zip(names, (0x38, 0x40, 0x48, 0x50, 0x58, 0x60)):
        out[name] = struct.unpack_from("<I", dex_bytes, off)[0]
    return out


def scan(root, depth):
    hits = []
    seen = set()
    for base, dirs, files in os.walk(root):
        rel = base[len(root):].count(os.sep)
        if rel >= depth:
            dirs[:] = []
        for name in files:
            if not name.lower().endswith(".apk"):
                continue
            path = os.path.join(base, name)
            try:
                key = os.path.realpath(path)
                if key in seen:
                    continue
                seen.add(key)
                with zipfile.ZipFile(path) as zf:
                    for entry in zf.namelist():
                        if not entry.endswith(".dex"):
                            continue
                        data = zf.read(entry)
                        info = pools(data)
                        if not info:
                            continue
                        tight = max(info.values())
                        flag = "OVER" if tight >= LIMIT else "ok"
                        if tight >= LIMIT - 2000:
                            hits.append((path, entry, info, flag))
            except Exception as exc:
                print("skip", path, exc)
    return hits


for root in ROOTS:
    if not os.path.isdir(root):
        continue
    for path, entry, info, flag in scan(root, MAX_DEPTH):
        print(flag, path, entry, info)
