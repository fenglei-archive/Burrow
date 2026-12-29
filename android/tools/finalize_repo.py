#!/usr/bin/env python3
"""Upload CHANGELOG.md, link it from README, and print release ordering (no secrets printed)."""
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

REPO = "fenglei-archive/Burrow"
TOKEN_FILE = "/root/.config/burrow/github_token"
API = "https://api.github.com"


def token():
    return open(TOKEN_FILE).read().strip()


def req(method, url, payload=None, raw=None, ctype="application/json"):
    data = raw if raw is not None else (json.dumps(payload).encode() if payload is not None else None)
    r = urllib.request.Request(url, data=data, method=method)
    r.add_header("Authorization", "Bearer " + token())
    r.add_header("Accept", "application/vnd.github+json")
    r.add_header("X-GitHub-Api-Version", "2022-11-28")
    r.add_header("User-Agent", "Burrow-Releaser")
    if data is not None:
        r.add_header("Content-Type", ctype)
    last = None
    for _ in range(4):
        try:
            with urllib.request.urlopen(r, timeout=60) as x:
                return x.status, x.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()
        except Exception as e:
            last = e
            time.sleep(2)
    raise last


def put_file(path, content, message):
    st, body = req("GET", API + "/repos/" + REPO + "/contents/" + path)
    payload = {"message": message, "content": base64.b64encode(content.encode()).decode(), "branch": "main"}
    if st == 200:
        payload["sha"] = json.loads(body)["sha"]
    st2, body2 = req("PUT", API + "/repos/" + REPO + "/contents/" + path, payload)
    print("PUT", path, st2, (json.loads(body2).get("content", {}).get("html_url") if st2 < 300 else body2[:300]))
    return st2 < 300


def main():
    changelog = open("build/CHANGELOG.md", "r", encoding="utf-8").read()
    put_file("CHANGELOG.md", changelog, "Add full changelog (newest to oldest)")
    st, body = req("GET", API + "/repos/" + REPO + "/contents/README.md")
    if st == 200:
        readme = base64.b64decode(json.loads(body)["content"]).decode("utf-8")
        if "CHANGELOG.md" not in readme:
            readme += "\n## Releases\n\nAll historical versions are available under [Releases](https://github.com/fenglei-archive/Burrow/releases).\nSee [CHANGELOG.md](CHANGELOG.md) for the full changelog, sorted newest to oldest.\n"
            put_file("README.md", readme, "Link releases and changelog from README")
    st, body = req("GET", API + "/repos/" + REPO + "/releases?per_page=100")
    releases = json.loads(body)
    latest_tag = json.loads(req("GET", API + "/repos/" + REPO + "/releases/latest")[1]).get("tag_name")
    print("RELEASES", len(releases))
    for rel in releases:
        print(rel.get("tag_name"), "| latest:", rel.get("tag_name") == latest_tag,
              "| assets:", ",".join(a["name"] for a in rel.get("assets", [])),
              "|", rel.get("created_at"))


if __name__ == "__main__":
    main()
