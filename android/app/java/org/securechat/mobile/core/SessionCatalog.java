package org.securechat.mobile.core;

import android.content.Context;
import android.database.Cursor;

import java.util.ArrayList;
import java.util.List;

/**
 * 迁移后本地会话的只读查询入口。
 *
 * 目前只读取 legacy_* 暂存数据和 conversations 表，用于验证多会话数据已经能持久化并恢复；
 * 网络收发和发送状态仍由旧的 GroupController/JSON 处理，下一阶段才会切换到该目录。
 */
public final class SessionCatalog {
    private final CommunityDatabase database;

    public SessionCatalog(Context context) {
        this.database = new CommunityDatabase(context.getApplicationContext());
    }

    public static final class SessionSummary {
        public final String id;
        public final String type;
        public final String title;
        public final String peerId;
        public final String groupId;
        public final String communityId;
        public final int messageCount;
        public final long lastTimestamp;
        public final String lastPreview;

        SessionSummary(String id, String type, String title, String peerId, String groupId,
                       String communityId, int messageCount, long lastTimestamp, String lastPreview) {
            this.id = id;
            this.type = type;
            this.title = title;
            this.peerId = peerId;
            this.groupId = groupId;
            this.communityId = communityId;
            this.messageCount = messageCount;
            this.lastTimestamp = lastTimestamp;
            this.lastPreview = lastPreview;
        }
    }

    public static final class SessionMessage {
        public final String legacyId;
        public final String direction;
        public final String authorName;
        public final String authorId;
        public final String text;
        public final long timestamp;
        public final boolean read;

        SessionMessage(String legacyId, String direction, String authorName, String authorId,
                       String text, long timestamp, boolean read) {
            this.legacyId = legacyId;
            this.direction = direction;
            this.authorName = authorName;
            this.authorId = authorId;
            this.text = text;
            this.timestamp = timestamp;
            this.read = read;
        }
    }

    public List<SessionSummary> listSessions() {
        List<SessionSummary> out = new ArrayList<>();
        String sql = "SELECT c.id, c.type, c.title, c.peer_id, c.group_id, c.community_id, "
                + "(SELECT COUNT(*) FROM all_messages m WHERE m.conversation_key=c.id), "
                + "(SELECT COALESCE(MAX(m.timestamp),0) FROM all_messages m WHERE m.conversation_key=c.id), "
                + "(SELECT m.text FROM all_messages m WHERE m.conversation_key=c.id "
                + " ORDER BY m.timestamp DESC, m.id DESC LIMIT 1) "
                + "FROM conversations c "
                + "ORDER BY (SELECT COALESCE(MAX(m.timestamp),0) FROM all_messages m "
                + " WHERE m.conversation_key=c.id) DESC, c.id ASC";
        try (Cursor c = database.getReadableDatabase().rawQuery(sql, null)) {
            while (c.moveToNext()) {
                out.add(new SessionSummary(
                        c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getString(5), c.getInt(6), c.getLong(7), c.getString(8)));
            }
        }
        return out;
    }

    public List<SessionMessage> listMessages(String conversationKey, int limit) {
        List<SessionMessage> out = new ArrayList<>();
        if (conversationKey == null) return out;
        String sql = "SELECT id, direction, author_name, author_id, text, timestamp, read_flag "
                + "FROM all_messages WHERE conversation_key=? "
                + "ORDER BY timestamp ASC, id ASC LIMIT ?";
        try (Cursor c = database.getReadableDatabase().rawQuery(sql,
                new String[]{conversationKey, String.valueOf(Math.max(1, limit))})) {
            while (c.moveToNext()) {
                out.add(new SessionMessage(
                        c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getLong(5), c.getInt(6) > 0));
            }
        }
        return out;
    }

    public void close() {
        database.close();
    }
}
