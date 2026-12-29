#!/usr/bin/env python3
"""纯 Python sqlite3 sanity：核对 CommunityDatabase.eventsAfter 的游标 SQL 语义。

Android SQLiteDatabase 不能在 JVM 测试里直接运行；这里用同一段 SQL 在标准
sqlite3 上验证 (lamport, author_id, id) 严格大于、initial 游标、lamport=0、
跨群隔离和 LIMIT。它不是 Android 运行时测试。
"""

import os
import sqlite3
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app", "java", "org", "securechat", "mobile",
                   "core", "CommunityDatabase.java")

SQL = (
    "SELECT * FROM events WHERE group_id=? AND ("
    "lamport>? OR (lamport=? AND (author_id>? OR (author_id=? AND id>?))))"
    " ORDER BY lamport ASC, author_id ASC, id ASC LIMIT ?"
)


def check(cond, label):
    if not cond:
        raise AssertionError("CHECK FAILED: " + label)


def main():
    with open(SRC, encoding="utf-8") as f:
        source = f.read()
    # 确认测试 SQL 与 CommunityDatabase 中实现的片段一致。
    check('"lamport>? OR (lamport=? AND (author_id>? OR (author_id=? AND id>?))))"'
          in source, "source has tuple comparison literal")
    check('" ORDER BY lamport ASC, author_id ASC, id ASC LIMIT ?"' in source,
          "source has deterministic order + limit literal")

    db = sqlite3.connect(":memory:")
    db.execute("CREATE TABLE events ("
               "id TEXT PRIMARY KEY, group_id TEXT NOT NULL, "
               "author_id TEXT NOT NULL, lamport INTEGER NOT NULL, "
               "author_seq INTEGER NOT NULL, "
               "UNIQUE(group_id, author_id, author_seq))")
    rows = [
        ("z0", "g1", "a", 0, 1),
        ("a2", "g1", "a", 1, 2),
        ("b1", "g1", "b", 1, 1),
        ("x", "g1", "a", 2, 3),
        ("other", "g2", "a", 1, 1),
    ]
    db.executemany("INSERT INTO events VALUES (?,?,?,?,?)", rows)

    def after(group, lamport, author, event_id, limit):
        return [r[0] for r in db.execute(
            SQL, (group, lamport, lamport, author, author, event_id, limit))]

    check(after("g1", 0, "", "", 10) == ["z0", "a2", "b1", "x"],
          "initial cursor includes lamport=0 and excludes other groups")
    check(after("g1", 0, "", "", 2) == ["z0", "a2"], "limit honored")
    check(after("g1", 1, "a", "a2", 10) == ["b1", "x"],
          "same lamport author/id strict tuple")
    check(after("g1", 1, "b", "b1", 10) == ["x"],
          "next author at same lamport")
    check(after("g1", 2, "a", "x", 10) == [], "tail returns empty")
    check(after("g2", 0, "", "", 10) == ["other"], "other group isolated")
    check(after("g2", 1, "a", "other", 10) == [],
          "strictly greater excludes exact cursor")
    print("SYNC_SQL_SANITY_OK checks=9")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("SYNC_SQL_SANITY_FAILED: %s" % e, file=sys.stderr)
        raise
