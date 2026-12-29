#!/usr/bin/env python3
"""Resume backfill: create all remaining releases first (keeps ordering), then upload
APK assets in parallel. Run tools/release.py for v10.0.14 afterwards."""
import importlib.util
import json
import os
import sys
from concurrent.futures import ThreadPoolExecutor, as_completed

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
os.chdir(ROOT)
spec = importlib.util.spec_from_file_location("bf", "tools/backfill_releases.py")
bf = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bf)

TODO = [r for r in bf.RELEASES if r["version"] != "10.0.14"]
rels = []
for r in TODO:
    rel = bf.get_release(r["tag"])
    if rel is None:
        st, body = bf.request("POST", bf.API + "/repos/" + bf.REPO + "/releases", {
            "tag_name": r["tag"],
            "name": r["name"],
            "body": r["notes"],
            "draft": False,
            "prerelease": r["prerelease"],
            "target_commitish": "main",
            "make_latest": "false",
        })
        if st not in (200, 201):
            raise SystemExit("create failed for %s: %s" % (r["tag"], body[:500]))
        rel = json.loads(body)
        print("created", r["tag"], flush=True)
    else:
        print("exists", r["tag"], flush=True)
    rels.append((r, rel))


def upload(item):
    r, rel = item
    asset = os.path.basename(r["apk"])
    if bf.has_asset(rel, asset):
        return r["tag"], "skip"
    bf.upload_asset(rel["upload_url"].split("{")[0], asset,
                    open(r["apk"], "rb").read(), "application/vnd.android.package-archive")
    return r["tag"], "ok"


with ThreadPoolExecutor(max_workers=4) as ex:
    futs = [ex.submit(upload, item) for item in rels]
    for f in as_completed(futs):
        try:
            print("uploaded", f.result(), flush=True)
        except Exception as e:
            print("UPLOAD_ERR", repr(e), flush=True)

lines = ["# Burrow / securechat 历史版本更新日志", "",
         "所有历史版本的 APK 与更新说明见 GitHub Releases，以下为从新到旧排序。", ""]
for r in reversed(bf.RELEASES):
    lines.append("## " + r["name"])
    lines.append("")
    lines.append(r["notes"])
    lines.append("")
os.makedirs("build", exist_ok=True)
open("build/CHANGELOG.md", "w", encoding="utf-8").write("\n".join(lines))
print("done; CHANGELOG written", flush=True)
