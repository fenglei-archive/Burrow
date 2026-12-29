package org.securechat.mobile.core;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;

import net.zetetic.database.sqlcipher.SQLiteDatabase;
import net.zetetic.database.sqlcipher.SQLiteOpenHelper;
import net.zetetic.database.sqlcipher.SQLiteStatement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * 社区/多群本地库（当前 v5：v2 游标/端点/冲突表，v3 旧数据导入暂存表，
 * v4 实时消息视图，v5 多会话注册表 sessions）。
 *
 * 现在还没有替换旧的 group_host.json / private_contacts.json；
 * 本类先固定表结构以及事件/outbox/端点/游标/群成员 API，后续逐模块迁移。
 *
 * 数据库使用 SQLCipher 全库加密（libsqlcipher.so，arm64-v8a）。口令为随机 32 字节，
 * 仅以 Android Keystore AES-GCM 包装后的密文/IV 形式保存在应用私有 SharedPreferences。
 * 旧明文库 burrow_community.db 只在首次迁移时读取，之后原样保留作回滚备份。
 *
 * 迁移失败或 Keystore/原生库不可用时抛出 DatabaseEncryptionException，不回退明文库。
 */
public final class CommunityDatabase extends SQLiteOpenHelper {
    /** 加密后的社区库文件名；旧明文库见 {@link CommunityDatabaseBootstrap#LEGACY_DB_NAME}。 */
    public static final String DB_NAME = CommunityDatabaseBootstrap.ENCRYPTED_DB_NAME;
    public static final int DB_VERSION = 5;

    private static final String DEFAULT_ROLE = "member";
    private static final String DEFAULT_STATUS = "active";

    public CommunityDatabase(Context context) {
        super(context, DB_NAME, CommunityDatabaseBootstrap.prepare(context), null, DB_VERSION,
                0, null, null, true);
        Context app = context.getApplicationContext();
        this.appContext = app == null ? context : app;
    }

    private final Context appContext;

    @Override
    public void onCreate(SQLiteDatabase db) {
        createSchema(db);
    }

    /** 建当前 v5 全量表/索引/视图；首次创建与旧明文迁移共用。 */
    static void createSchema(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE accounts ("
                + "id TEXT PRIMARY KEY,"
                + "display_name TEXT NOT NULL DEFAULT '',"
                + "public_key BLOB NOT NULL,"
                + "created_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE communities ("
                + "id TEXT PRIMARY KEY,"
                + "name TEXT NOT NULL DEFAULT '',"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL,"
                + "manifest BLOB)");
        db.execSQL("CREATE TABLE chat_groups ("
                + "id TEXT PRIMARY KEY,"
                + "community_id TEXT NOT NULL DEFAULT '',"
                + "name TEXT NOT NULL DEFAULT '',"
                + "epoch INTEGER NOT NULL DEFAULT 0,"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE group_members ("
                + "group_id TEXT NOT NULL,"
                + "member_id TEXT NOT NULL,"
                + "role TEXT NOT NULL DEFAULT 'member',"
                + "status TEXT NOT NULL DEFAULT 'active',"
                + "changed_at INTEGER NOT NULL,"
                + "PRIMARY KEY(group_id, member_id))");
        db.execSQL("CREATE TABLE events ("
                + "id TEXT PRIMARY KEY,"
                + "community_id TEXT NOT NULL DEFAULT '',"
                + "group_id TEXT NOT NULL,"
                + "author_id TEXT NOT NULL,"
                + "author_seq INTEGER NOT NULL,"
                + "lamport INTEGER NOT NULL,"
                + "ts INTEGER NOT NULL,"
                + "type TEXT NOT NULL,"
                + "payload BLOB NOT NULL,"
                + "prev_hash TEXT NOT NULL,"
                + "signature BLOB,"
                + "received_at INTEGER NOT NULL,"
                + "UNIQUE(group_id, author_id, author_seq))");
        db.execSQL("CREATE INDEX idx_events_group_order ON events(group_id, lamport, author_id, id)");
        db.execSQL("CREATE TABLE event_conflicts ("
                + "id TEXT PRIMARY KEY,"
                + "source_id TEXT NOT NULL DEFAULT '',"
                + "community_id TEXT NOT NULL DEFAULT '',"
                + "group_id TEXT NOT NULL,"
                + "author_id TEXT NOT NULL,"
                + "author_seq INTEGER NOT NULL,"
                + "lamport INTEGER NOT NULL,"
                + "ts INTEGER NOT NULL,"
                + "type TEXT NOT NULL,"
                + "payload BLOB NOT NULL,"
                + "prev_hash TEXT NOT NULL,"
                + "signature BLOB,"
                + "reason TEXT NOT NULL DEFAULT '',"
                + "received_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX idx_event_conflicts_group ON event_conflicts(group_id, author_id, author_seq)");
        db.execSQL("CREATE TABLE endpoints ("
                + "device_id TEXT NOT NULL,"
                + "transport TEXT NOT NULL,"
                + "address TEXT NOT NULL,"
                + "port INTEGER NOT NULL DEFAULT 0,"
                + "priority INTEGER NOT NULL DEFAULT 0,"
                + "expires_at INTEGER NOT NULL DEFAULT 0,"
                + "signature BLOB,"
                + "updated_at INTEGER NOT NULL,"
                + "PRIMARY KEY(device_id, transport, address, port))");
        db.execSQL("CREATE TABLE outbox ("
                + "id TEXT PRIMARY KEY,"
                + "community_id TEXT NOT NULL DEFAULT '',"
                + "group_id TEXT NOT NULL,"
                + "kind TEXT NOT NULL,"
                + "target TEXT NOT NULL,"
                + "payload BLOB NOT NULL,"
                + "state TEXT NOT NULL DEFAULT 'pending',"
                + "attempts INTEGER NOT NULL DEFAULT 0,"
                + "next_attempt_at INTEGER NOT NULL DEFAULT 0,"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX idx_outbox_state ON outbox(state, next_attempt_at)");
        db.execSQL("CREATE TABLE sync_cursors ("
                + "source_id TEXT NOT NULL,"
                + "group_id TEXT NOT NULL,"
                + "lamport INTEGER NOT NULL DEFAULT 0,"
                + "author_id TEXT NOT NULL DEFAULT '',"
                + "event_id TEXT NOT NULL DEFAULT '',"
                + "updated_at INTEGER NOT NULL,"
                + "PRIMARY KEY(source_id, group_id))");
        createLegacyImportTables(db);
        createLiveMessageTables(db);
        createSessionTables(db);
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        // 打开成功后才记录版本；下次版本升级前据此对加密库 db/wal/shm 做文件级备份。
        CommunityDatabaseBootstrap.markSchemaSeen(appContext);
        // 加密库已成功打开，清除旧明文库及迁移前备份，避免明文数据长期留在应用目录。
        CommunityDatabaseBootstrap.cleanupLegacyPlaintext(appContext);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // 后续每增加版本必须逐个写显式迁移，不能在这里整库删除。
        if (oldVersion < 1) {
            onCreate(db);
            return;
        }
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE endpoints ADD COLUMN priority INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE sync_cursors ADD COLUMN author_id TEXT NOT NULL DEFAULT ''");
            db.execSQL("DROP INDEX IF EXISTS idx_events_group_order");
            db.execSQL("CREATE INDEX idx_events_group_order ON events(group_id, lamport, author_id, id)");
            db.execSQL("CREATE TABLE IF NOT EXISTS event_conflicts ("
                    + "id TEXT PRIMARY KEY,"
                    + "source_id TEXT NOT NULL DEFAULT '',"
                    + "community_id TEXT NOT NULL DEFAULT '',"
                    + "group_id TEXT NOT NULL,"
                    + "author_id TEXT NOT NULL,"
                    + "author_seq INTEGER NOT NULL,"
                    + "lamport INTEGER NOT NULL,"
                    + "ts INTEGER NOT NULL,"
                    + "type TEXT NOT NULL,"
                    + "payload BLOB NOT NULL,"
                    + "prev_hash TEXT NOT NULL,"
                    + "signature BLOB,"
                    + "reason TEXT NOT NULL DEFAULT '',"
                    + "received_at INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_conflicts_group ON event_conflicts(group_id, author_id, author_seq)");
        }
        if (oldVersion < 3) {
            createLegacyImportTables(db);
        }
        if (oldVersion < 4) {
            createLiveMessageTables(db);
        }
        if (oldVersion < 5) {
            createSessionTables(db);
        }
    }

    /** v5：多会话/多社区运行时注册表；只存会话元数据，消息/事件仍按各自表保存。 */
    private static void createSessionTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS sessions ("
                + "id TEXT PRIMARY KEY,"
                + "kind TEXT NOT NULL,"
                + "title TEXT NOT NULL DEFAULT '',"
                + "group_key TEXT NOT NULL DEFAULT '',"
                + "host_onion TEXT NOT NULL DEFAULT '',"
                + "host_fpr TEXT NOT NULL DEFAULT '',"
                + "active INTEGER NOT NULL DEFAULT 0,"
                + "config_json TEXT NOT NULL DEFAULT '',"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL,"
                + "last_active_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_active ON sessions(active)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_last_active "
                + "ON sessions(last_active_at DESC, id ASC)");
    }

    /** v4：当前聊天控制器写入的实时私聊消息，以及统一的只读消息视图。 */
    private static void createLiveMessageTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS live_messages ("
                + "id TEXT PRIMARY KEY,"
                + "conversation_key TEXT NOT NULL,"
                + "conversation_type TEXT NOT NULL DEFAULT 'dm',"
                + "direction TEXT NOT NULL DEFAULT '',"
                + "author_id TEXT NOT NULL DEFAULT '',"
                + "author_name TEXT NOT NULL DEFAULT '',"
                + "recipient_id TEXT NOT NULL DEFAULT '',"
                + "text TEXT NOT NULL DEFAULT '',"
                + "timestamp INTEGER NOT NULL DEFAULT 0,"
                + "read_flag INTEGER NOT NULL DEFAULT 1,"
                + "imported_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_live_messages_conv "
                + "ON live_messages(conversation_key, timestamp, id)");
        db.execSQL("DROP VIEW IF EXISTS all_messages");
        db.execSQL("CREATE VIEW all_messages AS "
                + "SELECT legacy_id AS id, source, conversation_key, conversation_type, "
                + "direction, author_id, author_name, recipient_id, text, timestamp, "
                + "read_flag, raw_json, imported_at FROM legacy_messages "
                + "UNION ALL "
                + "SELECT id, 'live', conversation_key, conversation_type, direction, "
                + "author_id, author_name, recipient_id, text, timestamp, read_flag, "
                + "'' AS raw_json, imported_at FROM live_messages");
    }

    /** v3：旧 JSON 迁移用的联系人/会话/暂存表；旧消息不会直接伪装成加密事件。 */
    private static void createLegacyImportTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS contacts ("
                + "account_id TEXT NOT NULL DEFAULT '',"
                + "contact_id TEXT NOT NULL,"
                + "display_name TEXT NOT NULL DEFAULT '',"
                + "onion TEXT NOT NULL DEFAULT '',"
                + "i2p TEXT NOT NULL DEFAULT '',"
                + "avatar TEXT NOT NULL DEFAULT '',"
                + "relationship TEXT NOT NULL DEFAULT '',"
                + "raw_json TEXT NOT NULL DEFAULT '',"
                + "updated_at INTEGER NOT NULL,"
                + "PRIMARY KEY(account_id, contact_id))");
        db.execSQL("CREATE TABLE IF NOT EXISTS conversations ("
                + "id TEXT PRIMARY KEY,"
                + "community_id TEXT NOT NULL DEFAULT '',"
                + "group_id TEXT NOT NULL DEFAULT '',"
                + "type TEXT NOT NULL,"
                + "peer_id TEXT NOT NULL DEFAULT '',"
                + "title TEXT NOT NULL DEFAULT '',"
                + "legacy_key TEXT NOT NULL DEFAULT '',"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_conversations_group ON conversations(group_id)");
        db.execSQL("CREATE TABLE IF NOT EXISTS legacy_messages ("
                + "legacy_id TEXT PRIMARY KEY,"
                + "source TEXT NOT NULL,"
                + "conversation_key TEXT NOT NULL,"
                + "conversation_type TEXT NOT NULL,"
                + "group_id TEXT NOT NULL DEFAULT '',"
                + "peer_id TEXT NOT NULL DEFAULT '',"
                + "direction TEXT NOT NULL DEFAULT '',"
                + "kind TEXT NOT NULL DEFAULT '',"
                + "author_id TEXT NOT NULL DEFAULT '',"
                + "author_name TEXT NOT NULL DEFAULT '',"
                + "recipient_id TEXT NOT NULL DEFAULT '',"
                + "text TEXT NOT NULL DEFAULT '',"
                + "timestamp INTEGER NOT NULL DEFAULT 0,"
                + "read_flag INTEGER NOT NULL DEFAULT -1,"
                + "raw_json TEXT NOT NULL DEFAULT '',"
                + "imported_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_legacy_messages_conv "
                + "ON legacy_messages(conversation_key, timestamp, legacy_id)");
        db.execSQL("CREATE TABLE IF NOT EXISTS legacy_outbox ("
                + "legacy_id TEXT PRIMARY KEY,"
                + "peer_id TEXT NOT NULL,"
                + "text TEXT NOT NULL,"
                + "timestamp INTEGER NOT NULL DEFAULT 0,"
                + "linked_message_legacy_id TEXT NOT NULL DEFAULT '',"
                + "raw_json TEXT NOT NULL DEFAULT '',"
                + "imported_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS import_state ("
                + "import_name TEXT PRIMARY KEY,"
                + "completed_at INTEGER NOT NULL,"
                + "summary TEXT NOT NULL DEFAULT '')");
    }

    // ------------------------------------------------------------------
    // events
    // ------------------------------------------------------------------

    /** 同一个事件或同一个 (group, author, seq) 已存在时返回 false，不覆盖原事件。 */
    public boolean appendEvent(Event event) {
        if (event == null) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long row = db.insertWithOnConflict("events", null, eventValues(event),
                    SQLiteDatabase.CONFLICT_IGNORE);
            db.setTransactionSuccessful();
            return row != -1L;
        } finally {
            db.endTransaction();
        }
    }

    public int appendEvents(List<Event> events) {
        if (events == null || events.isEmpty()) return 0;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        int added = 0;
        try {
            for (Event event : events) {
                if (event == null) continue;
                long row = db.insertWithOnConflict("events", null, eventValues(event),
                        SQLiteDatabase.CONFLICT_IGNORE);
                if (row != -1L) added++;
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return added;
    }

    /**
     * 把一页远端事件合并进本机数据库，并在同一个事务里推进来源游标。
     *
     * 语义与纯内存 ReplicationMerge 一致：事件 id 已存在算 duplicate；
     * (group, author, seq) 已被其它事件占用则写 event_conflicts 并拒绝。
     * 这个方法只写入/合并事件，不做签名、解密或 prevHash 链校验。
     */
    public MergeResult mergeRemoteEvents(String sourceId, String groupId, List<Event> page, long now) {
        if (sourceId == null || sourceId.trim().isEmpty()) {
            throw new IllegalArgumentException("source id");
        }
        if (groupId == null || groupId.trim().isEmpty()) {
            throw new IllegalArgumentException("group id");
        }
        List<Event> valid = new ArrayList<>();
        int invalid = 0;
        if (page != null) {
            for (Event e : page) {
                if (e == null || !groupId.equals(e.groupId)) invalid++;
                else valid.add(e);
            }
        }
        Collections.sort(valid, EventOrdering.INSTANCE);
        SQLiteDatabase db = getWritableDatabase();
        int added = 0, duplicate = 0, conflict = 0;
        db.beginTransaction();
        try {
            for (Event e : valid) {
                if (eventIdExists(db, e.id)) {
                    duplicate++;
                    continue;
                }
                if (sequenceOccupied(db, e.groupId, e.authorId, e.authorSeq)) {
                    insertConflict(db, sourceId, e, "author_seq_conflict", now);
                    conflict++;
                    continue;
                }
                long row = db.insertWithOnConflict("events", null, eventValues(e),
                        SQLiteDatabase.CONFLICT_IGNORE);
                if (row != -1L) added++;
                else duplicate++;
            }
            if (!valid.isEmpty()) {
                org.securechat.mobile.core.sync.SyncCursor current =
                        loadSyncCursor(db, sourceId, groupId);
                if (current == null) current =
                        org.securechat.mobile.core.sync.SyncCursor.initial(groupId);
                org.securechat.mobile.core.sync.SyncCursor advanced =
                        org.securechat.mobile.core.sync.SyncCursor.advance(current, valid);
                if (!advanced.isInitial()) {
                    writeSyncCursor(db, sourceId, advanced, now);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return new MergeResult(added, duplicate, conflict, invalid);
    }

    private static boolean eventIdExists(SQLiteDatabase db, String id) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM events WHERE id=? LIMIT 1",
                new String[]{id})) {
            return c.moveToFirst();
        }
    }

    private static boolean sequenceOccupied(SQLiteDatabase db, String groupId,
                                            String authorId, long authorSeq) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM events "
                        + "WHERE group_id=? AND author_id=? AND author_seq=? LIMIT 1",
                new String[]{groupId, authorId, String.valueOf(authorSeq)})) {
            return c.moveToFirst();
        }
    }

    private static void insertConflict(SQLiteDatabase db, String sourceId, Event event,
                                       String reason, long now) {
        ContentValues v = eventValues(event);
        v.put("source_id", sourceId);
        v.put("reason", reason == null ? "" : reason);
        v.put("received_at", now);
        db.insertWithOnConflict("event_conflicts", null, v,
                SQLiteDatabase.CONFLICT_IGNORE);
    }

    private static org.securechat.mobile.core.sync.SyncCursor loadSyncCursor(
            SQLiteDatabase db, String sourceId, String groupId) {
        try (Cursor c = db.query("sync_cursors",
                new String[]{"lamport", "author_id", "event_id"},
                "source_id=? AND group_id=?", new String[]{sourceId, groupId},
                null, null, null, "1")) {
            if (!c.moveToFirst()) {
                return org.securechat.mobile.core.sync.SyncCursor.initial(groupId);
            }
            long lamport = c.getLong(0);
            String author = c.getString(1);
            String eventId = c.getString(2);
            if (lamport == 0L && (author == null || author.isEmpty())
                    && (eventId == null || eventId.isEmpty())) {
                return org.securechat.mobile.core.sync.SyncCursor.initial(groupId);
            }
            if (author == null || author.isEmpty() || eventId == null || eventId.isEmpty()) {
                return null;
            }
            return org.securechat.mobile.core.sync.SyncCursor.of(groupId, lamport, author, eventId);
        }
    }

    private static void writeSyncCursor(SQLiteDatabase db, String sourceId,
                                        org.securechat.mobile.core.sync.SyncCursor cursor,
                                        long now) {
        ContentValues v = new ContentValues();
        v.put("source_id", sourceId);
        v.put("group_id", cursor.groupId);
        v.put("lamport", cursor.lamport);
        v.put("author_id", cursor.authorId);
        v.put("event_id", cursor.id);
        v.put("updated_at", now);
        db.insertWithOnConflict("sync_cursors", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public List<Event> listEvents(String groupId, int limit) {
        List<Event> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("events", null, "group_id=?",
                new String[]{groupId}, null, null, "lamport ASC, author_id ASC, id ASC",
                String.valueOf(Math.max(1, limit)))) {
            while (c.moveToNext()) out.add(readEvent(c));
        }
        return out;
    }

    /** 返回某群某作者 author_seq 最大的事件；没有则返回 null。 */
    public Event lastEvent(String groupId, String authorId) {
        if (groupId == null || authorId == null) return null;
        try (Cursor c = getReadableDatabase().query("events", null,
                "group_id=? AND author_id=?",
                new String[]{groupId, authorId}, null, null,
                "author_seq DESC", "1")) {
            return c.moveToFirst() ? readEvent(c) : null;
        }
    }

    /** 按时间链返回某群某作者最近的 limit 条事件（结果按旧到新排序）。 */
    public List<Event> latestEvents(String groupId, String authorId, int limit) {
        if (groupId == null || authorId == null) return Collections.emptyList();
        int lim = Math.max(1, Math.min(1000, limit));
        List<Event> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("events", null,
                "group_id=? AND author_id=?",
                new String[]{groupId, authorId}, null, null,
                "lamport DESC, id DESC", String.valueOf(lim))) {
            while (c.moveToNext()) out.add(readEvent(c));
        }
        Collections.reverse(out);
        return out;
    }

    /** 按确定性排序游标返回后面的事件；用于副本间补拉。 */
    public List<Event> eventsAfter(Event cursor, int limit) {
        if (cursor == null) {
            List<Event> all = new ArrayList<>();
            try (Cursor c = getReadableDatabase().query("events", null, null, null,
                    null, null, "lamport ASC, author_id ASC, id ASC",
                    String.valueOf(Math.max(1, limit)))) {
                while (c.moveToNext()) all.add(readEvent(c));
            }
            return all;
        }
        List<Event> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String sql = "SELECT * FROM events WHERE group_id=? AND ("
                + "lamport>? OR (lamport=? AND (author_id>? OR (author_id=? AND id>?))))"
                + " ORDER BY lamport ASC, author_id ASC, id ASC LIMIT ?";
        try (Cursor c = db.rawQuery(sql, new String[]{
                cursor.groupId, String.valueOf(cursor.lamport), String.valueOf(cursor.lamport),
                cursor.authorId, cursor.authorId, cursor.id, String.valueOf(Math.max(1, limit))})) {
            while (c.moveToNext()) out.add(readEvent(c));
        }
        return out;
    }

    /**
     * 按确定性排序键 (lamport, author_id, id) 返回同群中严格排在游标之后的事件。
     *
     * <p>与 {@link org.securechat.mobile.core.sync.SyncCursor} 的语义一致：
     * {@code lamport == 0 && authorId.isEmpty() && eventId.isEmpty()} 表示
     * {@code SyncCursor.initial(groupId)}，可以匹配数据库中 lamport=0 的真实事件。
     * 查询限定在 {@code groupId} 内，不会跨群。结果按
     * {@code lamport ASC, author_id ASC, id ASC} 排序，最多返回 limit 条（1..1000）。</p>
     *
     * <p>参数非法时抛出 IllegalArgumentException：groupId 为空、lamport 为负、
     * limit 不在 1..1000，或游标既不是 initial 又缺少 authorId/eventId。</p>
     */
    public List<Event> eventsAfter(String groupId, long lamport, String authorId,
                                   String eventId, int limit) {
        if (groupId == null || groupId.trim().isEmpty()) {
            throw new IllegalArgumentException("group id");
        }
        if (lamport < 0L) throw new IllegalArgumentException("lamport");
        if (limit < 1 || limit > SyncEvents.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be 1.." + SyncEvents.MAX_PAGE_SIZE);
        }
        if (authorId == null || eventId == null) {
            throw new IllegalArgumentException("cursor author/event id");
        }
        boolean initial = lamport == 0L && authorId.isEmpty() && eventId.isEmpty();
        if (!initial && (authorId.trim().isEmpty() || eventId.trim().isEmpty())) {
            throw new IllegalArgumentException("cursor author/event id");
        }
        List<Event> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String sql = "SELECT * FROM events WHERE group_id=? AND ("
                + "lamport>? OR (lamport=? AND (author_id>? OR (author_id=? AND id>?))))"
                + " ORDER BY lamport ASC, author_id ASC, id ASC LIMIT ?";
        try (Cursor c = db.rawQuery(sql, new String[]{
                groupId, String.valueOf(lamport), String.valueOf(lamport),
                authorId, authorId, eventId, String.valueOf(limit)})) {
            while (c.moveToNext()) out.add(readEvent(c));
        }
        return out;
    }

    private static ContentValues eventValues(Event event) {
        ContentValues v = new ContentValues();
        v.put("id", event.id);
        v.put("community_id", event.communityId);
        v.put("group_id", event.groupId);
        v.put("author_id", event.authorId);
        v.put("author_seq", event.authorSeq);
        v.put("lamport", event.lamport);
        v.put("ts", event.timestamp);
        v.put("type", event.type);
        v.put("payload", event.payload);
        v.put("prev_hash", event.prevHash);
        v.put("signature", event.signature);
        v.put("received_at", System.currentTimeMillis());
        return v;
    }

    // ------------------------------------------------------------------
    // outbox（持久化发送队列）
    // ------------------------------------------------------------------

    /**
     * 入队一条待发送项。id 已存在时保持原记录不变（幂等，不重置 attempts/state）。
     * 旧签名保留，内部委托给 {@link #enqueueOutbox(OutboxItem)}。
     */
    public void enqueueOutbox(String id, String communityId, String groupId, String kind,
                              String target, byte[] payload, long now) {
        enqueueOutbox(new OutboxItem(id, communityId, groupId, kind, target, payload, now));
    }

    /** 入队一个 OutboxItem；id 已存在时返回 false 且不覆盖原记录。 */
    public boolean enqueueOutbox(OutboxItem item) {
        if (item == null) return false;
        ContentValues v = new ContentValues();
        v.put("id", item.id);
        v.put("community_id", item.communityId);
        v.put("group_id", item.groupId);
        v.put("kind", item.kind);
        v.put("target", item.target);
        v.put("payload", item.payload);
        v.put("state", item.state);
        v.put("attempts", item.attempts);
        v.put("next_attempt_at", item.nextAttemptAt);
        v.put("created_at", item.createdAt);
        v.put("updated_at", item.updatedAt);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long row = db.insertWithOnConflict("outbox", null, v, SQLiteDatabase.CONFLICT_IGNORE);
            db.setTransactionSuccessful();
            return row != -1L;
        } finally {
            db.endTransaction();
        }
    }

    /** 按 id 查询一条 outbox 记录；不存在时返回 null。 */
    public OutboxItem getOutbox(String id) {
        if (id == null) return null;
        try (Cursor c = getReadableDatabase().query("outbox", null, "id=?",
                new String[]{id}, null, null, null, "1")) {
            return c.moveToFirst() ? readOutbox(c) : null;
        }
    }

    /**
     * 取到达发送时间的待发送项：state 为 pending 或 failed，且 next_attempt_at <= now。
     * 按 next_attempt_at、created_at、id 升序返回，最多 limit 条。
     */
    public List<OutboxItem> listDueOutbox(long now, int limit) {
        List<OutboxItem> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("outbox", null,
                "state IN (?,?) AND next_attempt_at<=?",
                new String[]{OutboxItem.STATE_PENDING, OutboxItem.STATE_FAILED,
                        String.valueOf(now)},
                null, null, "next_attempt_at ASC, created_at ASC, id ASC",
                String.valueOf(Math.max(1, limit)))) {
            while (c.moveToNext()) out.add(readOutbox(c));
        }
        return out;
    }

    /** 标记发送成功：state=done，attempts+1，updated_at=now。返回是否命中记录。 */
    public boolean markOutboxSucceeded(String id, long now) {
        if (id == null) return false;
        SQLiteDatabase db = getWritableDatabase();
        SQLiteStatement st = null;
        db.beginTransaction();
        try {
            st = db.compileStatement(
                    "UPDATE outbox SET state=?, attempts=attempts+1, updated_at=? WHERE id=?");
            st.bindString(1, OutboxItem.STATE_DONE);
            st.bindLong(2, now);
            st.bindString(3, id);
            int rows = st.executeUpdateDelete();
            db.setTransactionSuccessful();
            return rows > 0;
        } finally {
            if (st != null) st.close();
            db.endTransaction();
        }
    }

    /**
     * 标记发送失败：state=failed，attempts+1，next_attempt_at=nextAttemptAt，updated_at=now。
     * nextAttemptAt 之后该记录会再次被 {@link #listDueOutbox} 取出重试。
     */
    public boolean markOutboxFailed(String id, long nextAttemptAt, long now) {
        if (id == null) return false;
        SQLiteDatabase db = getWritableDatabase();
        SQLiteStatement st = null;
        db.beginTransaction();
        try {
            st = db.compileStatement("UPDATE outbox SET state=?, attempts=attempts+1,"
                    + " next_attempt_at=?, updated_at=? WHERE id=?");
            st.bindString(1, OutboxItem.STATE_FAILED);
            st.bindLong(2, Math.max(0L, nextAttemptAt));
            st.bindLong(3, now);
            st.bindString(4, id);
            int rows = st.executeUpdateDelete();
            db.setTransactionSuccessful();
            return rows > 0;
        } finally {
            if (st != null) st.close();
            db.endTransaction();
        }
    }

    /** 只更新 next_attempt_at 与 updated_at，不改 state/attempts。返回是否命中记录。 */
    public boolean setOutboxNextAttemptAt(String id, long nextAttemptAt, long now) {
        ContentValues v = new ContentValues();
        v.put("next_attempt_at", Math.max(0L, nextAttemptAt));
        v.put("updated_at", now);
        return updateRowById("outbox", v, id);
    }

    private static OutboxItem readOutbox(Cursor c) {
        return new OutboxItem(
                c.getString(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("community_id")),
                c.getString(c.getColumnIndexOrThrow("group_id")),
                c.getString(c.getColumnIndexOrThrow("kind")),
                c.getString(c.getColumnIndexOrThrow("target")),
                c.getBlob(c.getColumnIndexOrThrow("payload")),
                c.getString(c.getColumnIndexOrThrow("state")),
                c.getInt(c.getColumnIndexOrThrow("attempts")),
                c.getLong(c.getColumnIndexOrThrow("next_attempt_at")),
                c.getLong(c.getColumnIndexOrThrow("created_at")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    // ------------------------------------------------------------------
    // endpoints（可替换传输端点）
    // ------------------------------------------------------------------

    /** 旧签名保留；按 (device_id, transport, address, port) 覆盖/插入。 */
    public void upsertEndpoint(String deviceId, String transport, String address, int port,
                               long expiresAt, byte[] signature, long now) {
        upsertEndpoint(new EndpointRecord(deviceId, transport, address, port,
                expiresAt, signature, now));
    }

    /** 按 (device_id, transport, address, port) 覆盖/插入一个端点，事务内完成。 */
    public void upsertEndpoint(EndpointRecord endpoint) {
        if (endpoint == null) throw new IllegalArgumentException("endpoint");
        ContentValues v = new ContentValues();
        v.put("device_id", endpoint.deviceId);
        v.put("transport", endpoint.transport);
        v.put("address", endpoint.address);
        v.put("port", endpoint.port);
        v.put("priority", endpoint.priority);
        v.put("expires_at", endpoint.expiresAt);
        v.put("signature", endpoint.signature);
        v.put("updated_at", endpoint.updatedAt);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertWithOnConflict("endpoints", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** 列出某个设备的全部端点（包括已过期的，调用方可用 EndpointRecord.isExpired 判断）。 */
    public List<EndpointRecord> listEndpoints(String deviceId) {
        List<EndpointRecord> out = new ArrayList<>();
        if (deviceId == null) return out;
        try (Cursor c = getReadableDatabase().query("endpoints", null, "device_id=?",
                new String[]{deviceId}, null, null,
                "updated_at DESC, transport ASC, address ASC, port ASC")) {
            while (c.moveToNext()) out.add(readEndpoint(c));
        }
        return out;
    }

    /** 删除 expires_at > 0 且已到期的端点，返回删除行数；expires_at == 0 视为永不过期。 */
    public int deleteExpiredEndpoints(long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            int deleted = db.delete("endpoints", "expires_at>0 AND expires_at<=?",
                    new String[]{String.valueOf(now)});
            db.setTransactionSuccessful();
            return deleted;
        } finally {
            db.endTransaction();
        }
    }

    private static EndpointRecord readEndpoint(Cursor c) {
        return new EndpointRecord(
                c.getString(c.getColumnIndexOrThrow("device_id")),
                c.getString(c.getColumnIndexOrThrow("transport")),
                c.getString(c.getColumnIndexOrThrow("address")),
                c.getInt(c.getColumnIndexOrThrow("port")),
                c.getInt(c.getColumnIndexOrThrow("priority")),
                c.getLong(c.getColumnIndexOrThrow("expires_at")),
                c.getBlob(c.getColumnIndexOrThrow("signature")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    // ------------------------------------------------------------------
    // sync_cursors（每个来源+群的增量游标）
    // ------------------------------------------------------------------

    /** 按 (sourceId, groupId) 读取游标；不存在时返回 null。 */
    public SyncCursor getCursor(String sourceId, String groupId) {
        if (sourceId == null || groupId == null) return null;
        try (Cursor c = getReadableDatabase().query("sync_cursors", null,
                "source_id=? AND group_id=?", new String[]{sourceId, groupId},
                null, null, null, "1")) {
            return c.moveToFirst() ? readCursor(c) : null;
        }
    }

    /** 写入/覆盖游标，事务内完成。 */
    public void putCursor(SyncCursor cursor) {
        if (cursor == null) throw new IllegalArgumentException("cursor");
        ContentValues v = new ContentValues();
        v.put("source_id", cursor.sourceId);
        v.put("group_id", cursor.groupId);
        v.put("lamport", cursor.lamport);
        v.put("author_id", cursor.authorId);
        v.put("event_id", cursor.eventId);
        v.put("updated_at", cursor.updatedAt);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertWithOnConflict("sync_cursors", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** 旧签名保留，委托给 {@link #putCursor(SyncCursor)}。 */
    public void saveCursor(String sourceId, String groupId, long lamport, String eventId, long now) {
        putCursor(new SyncCursor(sourceId, groupId, lamport, eventId, now));
    }

    public void saveCursor(String sourceId, String groupId, long lamport, String authorId,
                           String eventId, long now) {
        putCursor(new SyncCursor(sourceId, groupId, lamport, authorId, eventId, now));
    }

    /** 把同步引擎的 (lamport, authorId, id) 游标写入数据库。 */
    public void putSyncCursor(String sourceId, org.securechat.mobile.core.sync.SyncCursor cursor,
                              long now) {
        if (cursor == null) throw new IllegalArgumentException("cursor");
        putCursor(new SyncCursor(sourceId, cursor.groupId, cursor.lamport,
                cursor.authorId, cursor.id, now));
    }

    /** 读取同步引擎游标；旧 cursor 行没有 author_id，无法安全恢复时返回 null。 */
    public org.securechat.mobile.core.sync.SyncCursor getSyncCursor(String sourceId,
                                                                     String groupId) {
        SyncCursor cursor = getCursor(sourceId, groupId);
        if (cursor == null) return null;
        if (cursor.lamport == 0L && cursor.authorId.isEmpty() && cursor.eventId.isEmpty()) {
            return org.securechat.mobile.core.sync.SyncCursor.initial(groupId);
        }
        if (cursor.authorId.isEmpty() || cursor.eventId.isEmpty()) return null;
        return org.securechat.mobile.core.sync.SyncCursor.of(groupId, cursor.lamport,
                cursor.authorId, cursor.eventId);
    }

    private static SyncCursor readCursor(Cursor c) {
        return new SyncCursor(
                c.getString(c.getColumnIndexOrThrow("source_id")),
                c.getString(c.getColumnIndexOrThrow("group_id")),
                c.getLong(c.getColumnIndexOrThrow("lamport")),
                c.getString(c.getColumnIndexOrThrow("author_id")),
                c.getString(c.getColumnIndexOrThrow("event_id")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    // ------------------------------------------------------------------
    // chat_groups / group_members
    // ------------------------------------------------------------------

    /** 不存在时创建群；已存在时保持原名/原 epoch 不变（幂等）。 */
    public void ensureGroup(String groupId, String communityId, String name, long now) {
        if (groupId == null) throw new IllegalArgumentException("group id");
        ContentValues v = new ContentValues();
        v.put("id", groupId);
        v.put("community_id", communityId == null ? "" : communityId);
        v.put("name", name == null ? "" : name);
        v.put("epoch", 0L);
        v.put("created_at", now);
        v.put("updated_at", now);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertWithOnConflict("chat_groups", null, v, SQLiteDatabase.CONFLICT_IGNORE);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** 按社区列出群 id，按 created_at, id 升序；communityId 为 null 视为 ""。 */
    public List<String> listGroupIds(String communityId) {
        List<String> out = new ArrayList<>();
        String filter = communityId == null ? "" : communityId;
        try (Cursor c = getReadableDatabase().query("chat_groups", new String[]{"id"},
                "community_id=?", new String[]{filter}, null, null,
                "created_at ASC, id ASC")) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    /** 读取群名；群不存在时返回 null。 */
    public String getGroupName(String groupId) {
        return getGroupField(groupId, "name");
    }

    /** 读取群 epoch；群不存在时返回 -1。 */
    public long getGroupEpoch(String groupId) {
        if (groupId == null) return -1L;
        try (Cursor c = getReadableDatabase().query("chat_groups", new String[]{"epoch"},
                "id=?", new String[]{groupId}, null, null, null, "1")) {
            return c.moveToFirst() ? c.getLong(0) : -1L;
        }
    }

    /** 重命名群并更新时间；返回是否命中记录。 */
    public boolean renameGroup(String groupId, String name, long now) {
        ContentValues v = new ContentValues();
        v.put("name", name == null ? "" : name);
        v.put("updated_at", now);
        return updateRowById("chat_groups", v, groupId);
    }

    /** 更新群 epoch 与更新时间；返回是否命中记录。epoch 小于 0 时按 0 处理。 */
    public boolean updateGroupEpoch(String groupId, long epoch, long now) {
        ContentValues v = new ContentValues();
        v.put("epoch", Math.max(0L, epoch));
        v.put("updated_at", now);
        return updateRowById("chat_groups", v, groupId);
    }

    /** 新增或覆盖一个群成员（按 group_id, member_id）；空 role/status 落为默认值。 */
    public void upsertGroupMember(String groupId, String memberId, String role, String status,
                                  long now) {
        if (groupId == null || memberId == null) {
            throw new IllegalArgumentException("group/member id");
        }
        ContentValues v = new ContentValues();
        v.put("group_id", groupId);
        v.put("member_id", memberId);
        v.put("role", role == null || role.trim().isEmpty() ? DEFAULT_ROLE : role);
        v.put("status", status == null || status.trim().isEmpty() ? DEFAULT_STATUS : status);
        v.put("changed_at", now);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertWithOnConflict("group_members", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** 按 member_id 升序列出群成员 id。 */
    public List<String> listGroupMemberIds(String groupId) {
        List<String> out = new ArrayList<>();
        if (groupId == null) return out;
        try (Cursor c = getReadableDatabase().query("group_members",
                new String[]{"member_id"}, "group_id=?", new String[]{groupId},
                null, null, "member_id ASC")) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    /** 读取成员角色；成员不存在时返回 null。 */
    public String getGroupMemberRole(String groupId, String memberId) {
        return getGroupMemberField(groupId, memberId, "role");
    }

    /** 读取成员状态；成员不存在时返回 null。 */
    public String getGroupMemberStatus(String groupId, String memberId) {
        return getGroupMemberField(groupId, memberId, "status");
    }

    private String getGroupField(String groupId, String column) {
        if (groupId == null) return null;
        try (Cursor c = getReadableDatabase().query("chat_groups", new String[]{column},
                "id=?", new String[]{groupId}, null, null, null, "1")) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    private String getGroupMemberField(String groupId, String memberId, String column) {
        if (groupId == null || memberId == null) return null;
        try (Cursor c = getReadableDatabase().query("group_members", new String[]{column},
                "group_id=? AND member_id=?", new String[]{groupId, memberId},
                null, null, null, "1")) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    // ------------------------------------------------------------------
    // shared helpers
    // ------------------------------------------------------------------

    /** 单行按 id 更新，事务内完成；id 为空或未命中返回 false。 */
    private boolean updateRowById(String table, ContentValues values, String id) {
        if (id == null) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            int rows = db.update(table, values, "id=?", new String[]{id});
            db.setTransactionSuccessful();
            return rows > 0;
        } finally {
            db.endTransaction();
        }
    }

    private static Event readEvent(Cursor c) {
        return new Event(
                c.getString(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("community_id")),
                c.getString(c.getColumnIndexOrThrow("group_id")),
                c.getString(c.getColumnIndexOrThrow("author_id")),
                c.getLong(c.getColumnIndexOrThrow("author_seq")),
                c.getLong(c.getColumnIndexOrThrow("lamport")),
                c.getLong(c.getColumnIndexOrThrow("ts")),
                c.getString(c.getColumnIndexOrThrow("type")),
                c.getBlob(c.getColumnIndexOrThrow("payload")),
                c.getString(c.getColumnIndexOrThrow("prev_hash")),
                c.getBlob(c.getColumnIndexOrThrow("signature")));
    }
}
