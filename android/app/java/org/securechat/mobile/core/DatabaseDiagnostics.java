package org.securechat.mobile.core;

import android.content.Context;
import android.database.Cursor;
import net.zetetic.database.sqlcipher.SQLiteDatabase;

/** 设置页使用的只读本地数据库自检，方便在真机上核对迁移和关键表。 */
public final class DatabaseDiagnostics {
    private DatabaseDiagnostics() {}

    public static final class Report {
        public final int schemaVersion;
        public final int codeVersion;
        public final long sessions;
        public final long conversations;
        public final long events;
        public final long liveMessages;
        public final long legacyMessages;
        public final long pendingOutbox;
        public final long syncCursors;
        public final boolean allMessagesView;

        Report(int schemaVersion, int codeVersion, long sessions, long conversations,
               long events, long liveMessages, long legacyMessages, long pendingOutbox,
               long syncCursors, boolean allMessagesView) {
            this.schemaVersion = schemaVersion;
            this.codeVersion = codeVersion;
            this.sessions = sessions;
            this.conversations = conversations;
            this.events = events;
            this.liveMessages = liveMessages;
            this.legacyMessages = legacyMessages;
            this.pendingOutbox = pendingOutbox;
            this.syncCursors = syncCursors;
            this.allMessagesView = allMessagesView;
        }
    }

    public static Report collect(Context context) {
        CommunityDatabase helper = new CommunityDatabase(context.getApplicationContext());
        try {
            SQLiteDatabase db = helper.getReadableDatabase();
            int schema = 0;
            try (Cursor c = db.rawQuery("PRAGMA user_version", null)) {
                if (c.moveToFirst()) schema = c.getInt(0);
            }
            boolean view = false;
            try (Cursor c = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='view' AND name='all_messages' LIMIT 1",
                    null)) {
                view = c.moveToFirst();
            }
            return new Report(schema, CommunityDatabase.DB_VERSION,
                    count(db, "sessions", null),
                    count(db, "conversations", null),
                    count(db, "events", null),
                    count(db, "live_messages", null),
                    count(db, "legacy_messages", null),
                    count(db, "outbox", "state IN ('pending','failed')"),
                    count(db, "sync_cursors", null),
                    view);
        } finally {
            helper.close();
        }
    }

    private static long count(SQLiteDatabase db, String table, String where) {
        String sql = "SELECT COUNT(*) FROM " + table + (where == null ? "" : " WHERE " + where);
        try (Cursor c = db.rawQuery(sql, null)) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    public static String format(Report r) {
        return "数据库 schema：v" + r.schemaVersion + "（代码 v" + r.codeVersion + "）"
                + "\n会话注册表：" + r.sessions
                + "\n本地会话目录：" + r.conversations
                + "\n事件表：" + r.events
                + "\n实时消息镜像：" + r.liveMessages
                + "\n旧 JSON 迁移消息：" + r.legacyMessages
                + "\n待发送 outbox：" + r.pendingOutbox
                + "\n同步游标：" + r.syncCursors
                + "\nall_messages 视图：" + (r.allMessagesView ? "存在" : "缺失")
                + "\n\n只读统计，不会修改或修复数据。";
    }
}
