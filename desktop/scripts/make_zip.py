#!/usr/bin/env python3
"""Build a deterministic zip of a staging directory.

Usage: make_zip.py <stage-dir> <output.zip>
The staging directory name becomes the top-level folder inside the zip.
All entries use the fixed timestamp 2026-01-01 00:00:00 UTC and sorted order.
"""
import os
import stat
import sys
import zipfile

FIXED_DATE = (2026, 1, 1, 0, 0, 0)
EXEC_SUFFIXES = {".exe", ".bat", ".cmd", ".sh", ".dll"}
EXEC_NAMES = {"Lyrebird", "tor", "tor-gencert", "java", "javaw"}


def is_exec(rel: str) -> bool:
    name = os.path.basename(rel)
    suffix = os.path.splitext(name)[1].lower()
    if suffix in EXEC_SUFFIXES:
        return True
    return suffix == "" and name in EXEC_NAMES


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: make_zip.py STAGE_DIR OUTPUT_ZIP", file=sys.stderr)
        return 2
    stage = os.path.abspath(sys.argv[1])
    out = os.path.abspath(sys.argv[2])
    os.makedirs(os.path.dirname(out), exist_ok=True)
    top = os.path.basename(stage)
    if not os.path.isdir(stage):
        print("stage directory missing: " + stage, file=sys.stderr)
        return 1

    entries = []
    for root, dirs, files in os.walk(stage):
        dirs.sort()
        files.sort()
        rel_root = os.path.relpath(root, stage)
        for d in dirs:
            rel = d if rel_root == "." else os.path.join(rel_root, d)
            entries.append((rel, True))
        for f in files:
            rel = f if rel_root == "." else os.path.join(rel_root, f)
            entries.append((rel, False))
    entries.sort(key=lambda x: x[0])

    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6, allowZip64=True) as zf:
        for rel, is_dir in entries:
            arc = top + "/" + rel.replace(os.sep, "/") + ("/" if is_dir else "")
            full = os.path.join(stage, rel)
            info = zipfile.ZipInfo(arc, date_time=FIXED_DATE)
            info.create_system = 3
            if is_dir:
                info.external_attr = (stat.S_IFDIR | 0o755) << 16
                info.external_attr |= 0x10
                info.compress_type = zipfile.ZIP_STORED
                zf.writestr(info, b"")
            else:
                mode = 0o755 if is_exec(rel) else 0o644
                info.external_attr = (stat.S_IFREG | mode) << 16
                info.compress_type = zipfile.ZIP_DEFLATED
                with open(full, "rb") as src:
                    zf.writestr(info, src.read(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
    print("zip:", out, os.path.getsize(out), "bytes", len(entries), "entries")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
