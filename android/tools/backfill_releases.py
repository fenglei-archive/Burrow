#!/usr/bin/env python3
"""Backfill all historical Burrow/securechat APK versions into GitHub Releases.

Creates releases in chronological order (oldest -> newest) so the GitHub Releases page
shows them newest -> oldest. v10.0.14 is intentionally re-published afterwards by
tools/release.py (it must remain the latest release because it carries update.json).
"""
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

REPO = "fenglei-archive/Burrow"
TOKEN_FILE = "/root/.config/burrow/github_token"
API = "https://api.github.com"

RELEASES = [
    {
        "version": "0.1.0", "tag": "v0.1.0", "name": "securechat 0.1.0",
        "apk": "build/securechat-0.1.0.apk", "prerelease": False,
        "notes": "Android 原型首版：本地身份（Ed25519 + X25519）、X3DH + Double Ratchet、1:1 加密会话、Tor v3 洋葱服务与邀请（洋葱地址 + 指纹）、安全码。",
    },
    {
        "version": "0.1.1", "tag": "v0.1.1", "name": "securechat 0.1.1",
        "apk": "build/securechat-0.1.1.apk", "prerelease": False,
        "notes": "早期原型修复版：协议互通与启动流程修正（历史版本，改动未单独细分记录）。",
    },
    {
        "version": "0.2.0", "tag": "v0.2.0", "name": "securechat 0.2.0",
        "apk": "build/securechat-0.2.0.apk", "prerelease": False,
        "notes": "内置 Snowflake 桥与 CA 证书；Tor 引导等待、SOCKS 连接重试；完善 Android 端依赖与构建。",
    },
    {
        "version": "0.2.1", "tag": "v0.2.1", "name": "securechat 0.2.1",
        "apk": "build/securechat-0.2.1.apk", "prerelease": False,
        "notes": "Tor / Snowflake 引导与连接稳定性修补（早期原型迭代）。",
    },
    {
        "version": "0.2.2", "tag": "v0.2.2", "name": "securechat 0.2.2",
        "apk": "build/securechat-0.2.2.apk", "prerelease": False,
        "notes": "连接与界面稳定性修补（早期原型迭代）。",
    },
    {
        "version": "0.2.3", "tag": "v0.2.3", "name": "securechat 0.2.3",
        "apk": "build/securechat-0.2.3.apk", "prerelease": False,
        "notes": "Tor 连接与启动稳定性修补（早期原型迭代）。",
    },
    {
        "version": "0.3.0", "tag": "v0.3.0", "name": "securechat 0.3.0",
        "apk": "build/securechat-0.3.0.apk", "prerelease": False,
        "notes": "加入群聊：群主本地节点、邀请加入、成员与昵称、群消息广播；Tor 前台服务。",
    },
    {
        "version": "5.0.0", "tag": "v5.0.0", "name": "securechat 5.0.0",
        "apk": "build/securechat-v5.0.0.apk", "prerelease": False,
        "notes": "群聊版本的界面与构建流程整理，稳定群主 / 加入流程。",
    },
    {
        "version": "6.0.0", "tag": "v6.0.0", "name": "securechat 6.0.0",
        "apk": "build/securechat-v6.0.0.apk", "prerelease": False,
        "notes": "群内私聊（经群主转发）、成员列表点击进入私聊、状态与重置卡片整理、历史与界面改进。",
    },
    {
        "version": "7.0.0", "tag": "v7.0.0", "name": "securechat 7.0.0",
        "apk": "build/securechat-v7.0.0.apk", "prerelease": False,
        "notes": "独立直连私聊：每人洋葱收件箱 9001，私聊不经群主；成员洋葱随名册同步；直连 X3DH、outbox 重试、本地私聊历史；群聊与私聊并存。",
    },
    {
        "version": "8.0.0", "tag": "v8.0.0", "name": "securechat 8.0.0",
        "apk": "build/securechat-v8.0.0.apk", "prerelease": False,
        "notes": "个人私聊节点（不建群）：开启个人节点、私聊名片（洋葱地址 + 指纹）、添加联系人、自动记录来信联系人；保留群聊。",
    },
    {
        "version": "10.0.0-alpha", "tag": "v10.0.0-alpha", "name": "securechat 10.0.0-alpha",
        "apk": "build/securechat-v10-alpha.apk", "prerelease": True,
        "notes": "界面重构：消息 / 联系人 / 个人 底部导航；会话列表与全屏聊天页；个人页头像与昵称；深浅色切换；剪贴板自动识别邀请；设置页基础。",
    },
    {
        "version": "10.0.0-beta", "tag": "v10.0.0-beta", "name": "securechat 10.0.0-beta",
        "apk": "build/securechat-v10-beta.apk", "prerelease": True,
        "notes": "系统通知：Android 13+ 通知权限请求、通知渠道、新消息通知与点击跳转；每个会话独立的免打扰开关并持久化。",
    },
    {
        "version": "10.0.0", "tag": "v10.0.0", "name": "securechat 10.0.0",
        "apk": "build/securechat-v10.0.0.apk", "prerelease": False,
        "notes": "会话列表未读 / 时间 / 排序；消息唯一 ID、时间与已读状态；打开会话自动已读；聊天消息时间分隔；设置页收尾与持久化修复。",
    },
    {
        "version": "10.0.1", "tag": "v10.0.1", "name": "securechat 10.0.1",
        "apk": "build/securechat-v10.0.1.apk", "prerelease": False,
        "notes": "修复启动闪退：底部导航项被重复 addView 导致 IllegalStateException。",
    },
    {
        "version": "10.0.2", "tag": "v10.0.2", "name": "securechat 10.0.2",
        "apk": "build/securechat-v10.0.2.apk", "prerelease": False,
        "notes": "底部导航重做：矢量图标替代 emoji、选中 / 未选中统一着色、未读徽标叠加到图标右上角。",
    },
    {
        "version": "10.0.3", "tag": "v10.0.3", "name": "securechat 10.0.3",
        "apk": "build/securechat-v10.0.3.apk", "prerelease": False,
        "notes": "相册头像支持裁剪：拖动调整位置、双指缩放、EXIF 方向修正、输出 512×512 方形 PNG。",
    },
    {
        "version": "10.0.4", "tag": "v10.0.4", "name": "securechat 10.0.4",
        "apk": "build/securechat-v10.0.4.apk", "prerelease": False,
        "notes": "修复裁剪预览与实际范围不一致：裁剪方形固定、画面裁剪到方形内、圆外压暗，预览和输出使用同一套缩放平移。",
    },
    {
        "version": "10.0.5", "tag": "v10.0.5", "name": "securechat 10.0.5",
        "apk": "build/securechat-v10.0.5.apk", "prerelease": False,
        "notes": "完善头像裁剪排查导出：修正 debug 图片 / 参数文件的写出路径，便于核对裁剪输出。",
    },
    {
        "version": "10.0.6", "tag": "v10.0.6", "name": "securechat 10.0.6",
        "apk": "build/securechat-v10.0.6.apk", "prerelease": False,
        "notes": "修复头像显示错位：AvatarView 先把图片居中裁成方形，再用源矩形 → 目标矩形绘制，避免系统密度缩放造成放大偏移。",
    },
    {
        "version": "10.0.7", "tag": "v10.0.7", "name": "Burrow 10.0.7",
        "apk": "build/securechat-v10.0.7.apk", "prerelease": False,
        "notes": "更名为 Burrow：应用名、消息首页标题、个人页页脚、关于、分享名片和通知默认标题同步更新；包名和协议保持不变。",
    },
    {
        "version": "10.0.8", "tag": "v10.0.8", "name": "Burrow 10.0.8",
        "apk": "build/Burrow-v10.0.8.apk", "prerelease": False,
        "notes": "返回键改为退到后台，不再销毁 Activity / 停止 Tor；下次点图标直接恢复当前会话，无需重新引导。",
    },
    {
        "version": "10.0.9", "tag": "v10.0.9", "name": "Burrow 10.0.9",
        "apk": "build/Burrow-v10.0.9.apk", "prerelease": False,
        "notes": "节点改为进程级常驻：GroupController 单例、Tor 绑定改用应用上下文；从最近任务划掉后节点线程仍可运行；Tor 前台通知文案改为 Burrow。",
    },
    {
        "version": "10.0.10", "tag": "v10.0.10", "name": "Burrow 10.0.10",
        "apk": "build/Burrow-v10.0.10.apk", "prerelease": False,
        "notes": "首次启动后台权限引导：自启动设置与后台高耗电 / 电池优化入口；设置页新增后台运行权限状态显示。",
    },
    {
        "version": "10.0.11", "tag": "v10.0.11", "name": "Burrow 10.0.11",
        "apk": "build/Burrow-v10.0.11.apk", "prerelease": False,
        "notes": "修正 Vivo 系统设置跳转：自启动改用权限管理器自启动页；后台高耗电改走系统“忽略电池优化”授权框，不再误跳手机管家。",
    },
    {
        "version": "10.0.12", "tag": "v10.0.12", "name": "Burrow 10.0.12",
        "apk": "build/Burrow-v10.0.12.apk", "prerelease": False,
        "notes": "开机自启动：新增 BOOT_COMPLETED / QUICKBOOT_POWERON / MY_PACKAGE_REPLACED 接收器；TorService 改 START_STICKY，进程被系统回收后自动恢复上次保存的会话。",
    },
    {
        "version": "10.0.13", "tag": "v10.0.13", "name": "Burrow 10.0.13",
        "apk": "build/Burrow-v10.0.13.apk", "prerelease": False,
        "notes": "内置 GitHub Releases 更新器构建（内部版本；通知去重细节在 10.0.14 修正并正式发布）。",
    },
    {
        "version": "10.0.14", "tag": "v10.0.14", "name": "Burrow 10.0.14",
        "apk": "build/Burrow-v10.0.14.apk", "prerelease": False,
        "notes": "Burrow 10.0.14：内置 GitHub Releases 更新器（检查更新、签名校验、下载并安装）；设置页新增“检查更新”。",
    },
]


def token():
    t = open(TOKEN_FILE).read().strip()
    if not t:
        raise SystemExit("token file empty")
    return t


def request(method, url, payload=None, raw=None, content_type="application/json", retries=3):
    if raw is not None:
        data = raw
    elif payload is not None:
        data = json.dumps(payload).encode()
    else:
        data = None
    last = None
    for attempt in range(retries):
        req = urllib.request.Request(url, data=data, method=method)
        req.add_header("Authorization", "Bearer " + token())
        req.add_header("Accept", "application/vnd.github+json")
        req.add_header("X-GitHub-Api-Version", "2022-11-28")
        req.add_header("User-Agent", "Burrow-Releaser")
        if data is not None:
            req.add_header("Content-Type", content_type)
        try:
            with urllib.request.urlopen(req, timeout=300) as r:
                return r.status, r.read()
        except urllib.error.HTTPError as e:
            last = (e.code, e.read().decode("utf-8", "replace"))
            if e.code in (422, 404):
                return e.code, last[1].encode()
        except Exception as e:
            last = (None, str(e))
        time.sleep(3)
    raise RuntimeError("request failed: %s %s" % (last,))


def get_release(tag):
    st, body = request("GET", API + "/repos/" + REPO + "/releases/tags/" + urllib.parse.quote(tag, safe=""))
    if st == 200:
        return json.loads(body)
    return None


def delete_release(tag):
    rel = get_release(tag)
    if rel:
        request("DELETE", API + "/repos/" + REPO + "/releases/" + str(rel["id"]))
    request("DELETE", API + "/repos/" + REPO + "/git/refs/tags/" + urllib.parse.quote(tag, safe=""))


def has_asset(rel, name):
    return any(a.get("name") == name for a in rel.get("assets", []))


def upload_asset(upload_url, name, data, content_type):
    url = upload_url + "?name=" + urllib.parse.quote(name)
    st, _ = request("POST", url, raw=data, content_type=content_type)
    if st not in (200, 201):
        raise RuntimeError("upload failed HTTP %s for %s" % (st, name))


def ensure_release(r):
    rel = get_release(r["tag"])
    if rel is None:
        st, body = request("POST", API + "/repos/" + REPO + "/releases", {
            "tag_name": r["tag"],
            "name": r["name"],
            "body": r["notes"],
            "draft": False,
            "prerelease": r["prerelease"],
            "target_commitish": "main",
            "make_latest": "false",
        })
        if st not in (200, 201):
            raise RuntimeError("create failed %s for %s: %s" % (st, r["tag"], body[:400]))
        rel = json.loads(body)
    apk_asset = os.path.basename(r["apk"])
    if not has_asset(rel, apk_asset):
        upload_asset(rel["upload_url"].split("{")[0], apk_asset,
                     open(r["apk"], "rb").read(), "application/vnd.android.package-archive")
    print("ok", r["tag"], apk_asset, flush=True)


def main():
    for r in RELEASES:
        if not os.path.isfile(r["apk"]):
            raise SystemExit("missing APK for " + r["tag"] + ": " + r["apk"])
    # v10.0.14 must be the newest-created release so it stays the latest / update source.
    delete_release("v10.0.14")
    print("deleted v10.0.14, backfilling...", flush=True)
    for r in RELEASES:
        if r["version"] == "10.0.14":
            continue
        ensure_release(r)
    # CHANGELOG sorted newest -> oldest
    lines = ["# Burrow / securechat 历史版本更新日志", "",
             "所有历史版本的 APK 与更新说明见 GitHub Releases，以下为从新到旧排序。", ""]
    for r in reversed(RELEASES):
        lines.append("## " + r["name"])
        lines.append("")
        lines.append(r["notes"])
        lines.append("")
    os.makedirs("build", exist_ok=True)
    open("build/CHANGELOG.md", "w", encoding="utf-8").write("\n".join(lines))
    print("backfill done; CHANGELOG written", flush=True)


if __name__ == "__main__":
    main()
