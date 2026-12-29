#!/usr/bin/env python3
"""Build-release uploader for Burrow: sign update.json, create GitHub Release, upload assets.

Usage:
  python3 tools/release.py --version 10.0.13 --code 1017 --apk build/Burrow-v10.0.13.apk --notes "更新说明"
Requires: /root/.config/burrow/github_token, /root/.config/burrow/update_signing_key
"""
import argparse
import base64
import hashlib
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

REPO = "fenglei-archive/Burrow"
TOKEN_FILE = "/root/.config/burrow/github_token"
KEY_FILE = "/root/.config/burrow/update_signing_key"
API = "https://api.github.com"


def token():
    t = open(TOKEN_FILE).read().strip()
    if not t:
        raise SystemExit("GitHub token file is empty")
    return t


def request(method, url, payload=None, raw=None, content_type="application/json"):
    if raw is not None:
        data = raw
    elif payload is not None:
        data = json.dumps(payload).encode()
    else:
        data = None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token())
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    req.add_header("User-Agent", "Burrow-Releaser")
    if data is not None:
        req.add_header("Content-Type", content_type)
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")
        print("GitHub HTTP %s: %s" % (e.code, body[:1200]), file=sys.stderr)
        raise


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", required=True)
    ap.add_argument("--code", required=True, type=int)
    ap.add_argument("--apk", required=True)
    ap.add_argument("--notes", default="")
    ap.add_argument("--tag", default=None)
    ap.add_argument("--prerelease", action="store_true",
                    help="测试/小版本：发布为 GitHub Pre-release，App 内更新器不会提示")
    args = ap.parse_args()
    tag = args.tag or ("v" + args.version)
    apk_path = os.path.abspath(args.apk)
    if not os.path.isfile(apk_path):
        raise SystemExit("APK not found: " + apk_path)
    apk_asset = os.path.basename(apk_path)
    sha = hashlib.sha256(open(apk_path, "rb").read()).hexdigest()
    apk_url = "https://github.com/%s/releases/download/%s/%s" % (REPO, tag, apk_asset)
    notes = args.notes or ("Burrow " + args.version)
    canonical = "burrow-update-v1\n%d\n%s\n%s\n%s\n%s" % (
        args.code, args.version, apk_url, sha, notes)
    from nacl.signing import SigningKey
    seed = base64.b64decode(open(KEY_FILE).read().strip())
    sk = SigningKey(seed)
    sig = base64.b64encode(sk.sign(canonical.encode()).signature).decode()
    manifest = {
        "versionCode": args.code,
        "versionName": args.version,
        "apk": apk_url,
        "sha256": sha,
        "notes": notes,
        "sig": sig,
    }
    os.makedirs("build", exist_ok=True)
    manifest_path = "build/update.json"
    open(manifest_path, "wb").write(
        json.dumps(manifest, ensure_ascii=False, indent=2).encode())
    print("manifest:", manifest_path, "sha256:", sha)

    status, data = request("POST", API + "/repos/" + REPO + "/releases", {
        "tag_name": tag,
        "name": "Burrow " + args.version,
        "body": notes,
        "draft": False,
        "prerelease": args.prerelease,
        "target_commitish": "main",
        "make_latest": "false" if args.prerelease else "true",
    })
    rel = json.loads(data)
    upload_url = rel["upload_url"].split("{")[0]
    print("release created:", rel.get("html_url"))
    for name, path, ctype in [
        ("update.json", manifest_path, "application/json"),
        (apk_asset, apk_path, "application/vnd.android.package-archive"),
    ]:
        raw = open(path, "rb").read()
        try:
            status, _ = request("POST", upload_url + "?name=" + urllib.parse.quote(name),
                                raw=raw, content_type=ctype)
            print("uploaded:", name, status, len(raw))
        except Exception:
            print("upload failed for", name, file=sys.stderr)
            raise
    print("done:", tag)


if __name__ == "__main__":
    main()
