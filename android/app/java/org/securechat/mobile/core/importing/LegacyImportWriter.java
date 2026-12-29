package org.securechat.mobile.core.importing;

import android.content.ContentValues;
import android.database.Cursor;
import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.securechat.mobile.core.CommunityDatabase;

/**
 * 把旧 JSON 快照写入 CommunityDatabase v3 的迁移/暂存表。
 *
 * 这里故意不把旧明文消息直接伪造成新 events：
 * 新 events 的 payload 约定是加密后的不透明字节，而旧 JSON 没有当前密钥/epoch 信息。
 * 联系人、会话、群成员、群本身先进入正式表；消息和 outbox 先进入 legacy_* 暂存表，
 * 后续接入加密层后再转换为真正的事件，避免迁移时丢失内容或制造“伪加密”数据。
 */
public final class LegacyImportWriter {
    public static final String IMPORT_NAME = "legacy-json-v1";
    public static final String LEGACY_COMMUNITY_ID = "legacy";

    private LegacyImportWriter() {}

    public static final class Result {
        public final boolean skipped;
        public final int contacts;
        public final int conversations;
        public final int groups;
        public final int members;
        public final int messages;
        public final int outbox;

        Result(boolean skipped, int contacts, int conversations, int groups, int members,
               int messages, int outbox) {
            this.skipped = skipped;
            this.contacts = contacts;
            this.conversations = conversations;
            this.groups = groups;
            this.members = members;
            this.messages = messages;
            this.outbox = outbox;
        }

        public String summary() {
            return "contacts=" + contacts + ", conversations=" + conversations
                    + ", groups=" + groups + ", members=" + members
                    + ", messages=" + messages + ", outbox=" + outbox;
        }
    }

    public static Result importInto(CommunityDatabase database, LegacySnapshot snapshot,
                                    String accountId, String selfId, long now) {
        if (database == null) throw new IllegalArgumentException("database");
        if (snapshot == null) throw new IllegalArgumentException("snapshot");
        SQLiteDatabase db = database.getWritableDatabase();
        if (isCompleted(db)) {
            return new Result(true, 0, 0, 0, 0, 0, 0);
        }
        int contacts = 0, conversations = 0, groups = 0, members = 0, messages = 0, outbox = 0;
        db.beginTransaction();
        try {
            for (LegacyContact c : snapshot.contacts) {
                ContentValues v = new ContentValues();
                v.put("account_id", accountId == null ? "" : accountId);
                v.put("contact_id", c.id);
                v.put("display_name", c.name);
                v.put("onion", c.onion);
                v.put("i2p", c.i2p);
                v.put("avatar", c.avatar);
                v.put("relationship", c.relationship);
                v.put("raw_json", c.rawJson);
                v.put("updated_at", now);
                db.insertWithOnConflict("contacts", null, v, SQLiteDatabase.CONFLICT_REPLACE);
                contacts++;
            }

            for (LegacyConversation c : snapshot.conversations) {
                ContentValues v = new ContentValues();
                v.put("id", c.key);
                v.put("community_id", c.isGroup() ? LEGACY_COMMUNITY_ID : "");
                v.put("group_id", c.isGroup() && snapshot.group != null ? snapshot.group.key : "");
                v.put("type", c.type);
                v.put("peer_id", c.peerId);
                v.put("title", c.title);
                v.put("legacy_key", c.key);
                v.put("created_at", firstMessageTimestamp(c));
                v.put("updated_at", now);
                db.insertWithOnConflict("conversations", null, v, SQLiteDatabase.CONFLICT_REPLACE);
                conversations++;
            }

            if (snapshot.group != null) {
                LegacyGroup group = snapshot.group;
                String groupId = group.key.isEmpty() ? "group:" + (selfId == null ? "" : selfId) : group.key;
                ContentValues gv = new ContentValues();
                gv.put("id", groupId);
                gv.put("community_id", LEGACY_COMMUNITY_ID);
                gv.put("name", group.name);
                gv.put("epoch", 0L);
                gv.put("created_at", now);
                gv.put("updated_at", now);
                db.insertWithOnConflict("chat_groups", null, gv, SQLiteDatabase.CONFLICT_IGNORE);
                groups++;
                for (LegacyMember m : group.members) {
                    ContentValues mv = new ContentValues();
                    mv.put("group_id", groupId);
                    mv.put("member_id", m.id);
                    mv.put("role", m.id.equals(group.hostId) || m.id.equals(selfId)
                            ? "host" : "member");
                    mv.put("status", "active");
                    mv.put("changed_at", now);
                    db.insertWithOnConflict("group_members", null, mv,
                            SQLiteDatabase.CONFLICT_REPLACE);
                    members++;
                }
            }

            for (LegacyMessage m : snapshot.messages()) {
                ContentValues v = new ContentValues();
                v.put("legacy_id", m.legacyId);
                v.put("source", m.source);
                v.put("conversation_key", m.conversationKey);
                v.put("conversation_type", m.conversationType);
                v.put("group_id", m.groupId);
                v.put("peer_id", m.peerId);
                v.put("direction", m.direction);
                v.put("kind", m.kind);
                v.put("author_id", m.authorId);
                v.put("author_name", m.authorName);
                v.put("recipient_id", m.recipientId);
                v.put("text", m.text);
                v.put("timestamp", m.timestamp);
                v.put("read_flag", m.read == null ? -1 : (m.read ? 1 : 0));
                v.put("raw_json", m.rawJson);
                v.put("imported_at", now);
                // 事务中逐条判断，便于计数；重复导入保持幂等。
                if (db.insertWithOnConflict("legacy_messages", null, v,
                        SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                    messages++;
                }
            }

            for (LegacyOutbox o : snapshot.outbox) {
                ContentValues v = new ContentValues();
                v.put("legacy_id", o.legacyId);
                v.put("peer_id", o.peerId);
                v.put("text", o.text);
                v.put("timestamp", o.timestamp);
                v.put("linked_message_legacy_id",
                        o.linkedMessageLegacyId == null ? "" : o.linkedMessageLegacyId);
                v.put("raw_json", o.rawJson);
                v.put("imported_at", now);
                if (db.insertWithOnConflict("legacy_outbox", null, v,
                        SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                    outbox++;
                }
            }

            Result result = new Result(false, contacts, conversations, groups, members,
                    messages, outbox);
            ContentValues state = new ContentValues();
            state.put("import_name", IMPORT_NAME);
            state.put("completed_at", now);
            state.put("summary", result.summary());
            db.insertWithOnConflict("import_state", null, state,
                    SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    public static boolean isCompleted(SQLiteDatabase db) {
        try (Cursor c = db.query("import_state", new String[]{"import_name"},
                "import_name=?", new String[]{IMPORT_NAME}, null, null, null, "1")) {
            return c.moveToFirst();
        }
    }

    public static String completedSummary(CommunityDatabase database) {
        if (database == null) return "";
        try (Cursor c = database.getReadableDatabase().query("import_state",
                new String[]{"summary"}, "import_name=?", new String[]{IMPORT_NAME},
                null, null, null, "1")) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    private static long firstMessageTimestamp(LegacyConversation c) {
        long min = 0L;
        for (LegacyMessage m : c.messages) {
            if (m.timestamp > 0 && (min == 0L || m.timestamp < min)) min = m.timestamp;
        }
        return min;
    }
}
