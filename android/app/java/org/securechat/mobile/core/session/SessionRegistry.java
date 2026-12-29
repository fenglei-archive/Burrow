package org.securechat.mobile.core.session;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.util.ArrayList;
import java.util.List;

import org.securechat.mobile.core.CommunityDatabase;

/**
 * 多会话注册表（sessions 表，DB v5）。只负责持久化会话元数据，不启动/停止网络，
 * 不触碰 GroupController，也不自动切换当前会话；活跃会话由调用方显式
 * {@link #setActive(String, long)} 或 upsert 一个 active=true 的记录来指定。
 *
 * <p>不变量：任意时刻至多一条记录 active=1。所有写操作都在 SQLite 事务内完成：
 * <ul>
 *   <li>{@link #upsert(SessionRecord)}：同 id 插入或更新，保留库中原 created_at；
 *       若传入 active=true，同一事务内清除其它行的 active（仅维护唯一性，不改变网络状态）。</li>
 *   <li>{@link #setActive(String, long)}：目标存在时清其它 active 并激活目标，
 *       同时把目标 updated_at/last_active_at 记为 now；目标不存在返回 false 且不改任何行。</li>
 *   <li>{@link #clearActive(long)}：把所有 active=1 置 0，返回被清除的行数。</li>
 * </ul>
 *
 * <p>线程安全：所有公共方法在同一把实例锁内执行；跨实例和跨进程的一致性由 SQLite
 * 写事务保证（WAL 模式下读不阻塞写）。接入时应尽量在进程内共享同一个
 * CommunityDatabase 实例（或使用同一个 SessionRegistry 实例）。
 *
 * <p>config_json 只作为不透明字符串存取；序列化/解析由调用方负责。
 */
public final class SessionRegistry {
    private static final String[] COLUMNS = {
            "id", "kind", "title", "group_key", "host_onion", "host_fpr",
            "active", "config_json", "created_at", "updated_at", "last_active_at"
    };
    private static final String ORDER = "last_active_at DESC, id ASC";

    private final Object lock = new Object();
    private final CommunityDatabase database;
    private final boolean ownsDatabase;

    /** 复用已有的数据库 helper；close() 不会关闭外部传入的数据库。 */
    public SessionRegistry(CommunityDatabase database) {
        if (database == null) throw new IllegalArgumentException("database");
        this.database = database;
        this.ownsDatabase = false;
    }

    /** 用应用 Context 自建数据库 helper；close() 会一并关闭它。 */
    public SessionRegistry(Context context) {
        if (context == null) throw new IllegalArgumentException("context");
        Context app = context.getApplicationContext();
        this.database = new CommunityDatabase(app == null ? context : app);
        this.ownsDatabase = true;
    }

    /** 按 last_active_at DESC, id ASC 列出全部会话。 */
    public List<SessionRecord> listAll() {
        synchronized (lock) {
            List<SessionRecord> out = new ArrayList<>();
            try (Cursor c = database.getReadableDatabase().query("sessions", COLUMNS,
                    null, null, null, null, ORDER)) {
                while (c.moveToNext()) out.add(readSession(c));
            }
            return out;
        }
    }

    /** 返回 active=1 的会话（至多一条）；没有时返回 null。 */
    public SessionRecord getActive() {
        synchronized (lock) {
            try (Cursor c = database.getReadableDatabase().query("sessions", COLUMNS,
                    "active=1", null, null, null, ORDER, "1")) {
                return c.moveToFirst() ? readSession(c) : null;
            }
        }
    }

    /** 按 id 读取一条会话；不存在时返回 null。 */
    public SessionRecord get(String id) {
        if (id == null) return null;
        synchronized (lock) {
            try (Cursor c = database.getReadableDatabase().query("sessions", COLUMNS,
                    "id=?", new String[]{id}, null, null, null, "1")) {
                return c.moveToFirst() ? readSession(c) : null;
            }
        }
    }

    /**
     * 插入或更新一条会话（事务内）。已存在时保留数据库中的 created_at，
     * 用传入记录覆盖其余字段（含 updated_at、last_active_at）。
     * 若记录 active=true，同一事务内把其它记录的 active 清 0，保证至多一条 active。
     */
    public void upsert(SessionRecord record) {
        if (record == null) throw new IllegalArgumentException("record");
        synchronized (lock) {
            SQLiteDatabase db = database.getWritableDatabase();
            db.beginTransaction();
            try {
                boolean exists = rowExists(db, record.id);
                ContentValues v = new ContentValues();
                v.put("id", record.id);
                v.put("kind", record.kind);
                v.put("title", record.title);
                v.put("group_key", record.groupKey);
                v.put("host_onion", record.hostOnion);
                v.put("host_fpr", record.hostFpr);
                v.put("active", record.active ? 1 : 0);
                v.put("config_json", record.configJson);
                v.put("updated_at", record.updatedAt);
                v.put("last_active_at", record.lastActiveAt);
                if (record.active) {
                    ContentValues cleared = new ContentValues();
                    cleared.put("active", 0);
                    cleared.put("updated_at", record.updatedAt);
                    db.update("sessions", cleared, "active=1 AND id<>?",
                            new String[]{record.id});
                }
                if (exists) {
                    db.update("sessions", v, "id=?", new String[]{record.id});
                } else {
                    v.put("created_at", record.createdAt);
                    db.insertOrThrow("sessions", null, v);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
    }

    /**
     * 将指定会话设为当前激活：事务内把其它 active 置 0 并更新其 updated_at，
     * 目标置 active=1 并更新 updated_at、last_active_at=now。
     * 目标不存在时返回 false，且不改动任何记录。
     */
    public boolean setActive(String id, long now) {
        if (id == null) return false;
        synchronized (lock) {
            SQLiteDatabase db = database.getWritableDatabase();
            db.beginTransaction();
            try {
                if (!rowExists(db, id)) return false;
                ContentValues cleared = new ContentValues();
                cleared.put("active", 0);
                cleared.put("updated_at", now);
                db.update("sessions", cleared, "active=1 AND id<>?", new String[]{id});
                ContentValues target = new ContentValues();
                target.put("active", 1);
                target.put("updated_at", now);
                target.put("last_active_at", now);
                db.update("sessions", target, "id=?", new String[]{id});
                db.setTransactionSuccessful();
                return true;
            } finally {
                db.endTransaction();
            }
        }
    }

    /** 清除当前激活标记（不自动选择下一条）；返回被清除的行数。 */
    public int clearActive(long now) {
        synchronized (lock) {
            SQLiteDatabase db = database.getWritableDatabase();
            db.beginTransaction();
            try {
                ContentValues v = new ContentValues();
                v.put("active", 0);
                v.put("updated_at", now);
                int rows = db.update("sessions", v, "active=1", null);
                db.setTransactionSuccessful();
                return rows;
            } finally {
                db.endTransaction();
            }
        }
    }

    /** 删除指定会话（包含 active 行时不会自动切换 active）；返回是否删除了记录。 */
    public boolean delete(String id) {
        if (id == null) return false;
        synchronized (lock) {
            SQLiteDatabase db = database.getWritableDatabase();
            db.beginTransaction();
            try {
                int rows = db.delete("sessions", "id=?", new String[]{id});
                db.setTransactionSuccessful();
                return rows > 0;
            } finally {
                db.endTransaction();
            }
        }
    }

    /** 注册表中的会话总数。 */
    public int count() {
        synchronized (lock) {
            try (Cursor c = database.getReadableDatabase().query("sessions",
                    new String[]{"COUNT(*)"}, null, null, null, null, null)) {
                return c.moveToFirst() ? c.getInt(0) : 0;
            }
        }
    }

    /** 关闭注册表；仅当数据库 helper 由本实例创建时才关闭它。 */
    public void close() {
        synchronized (lock) {
            if (ownsDatabase) database.close();
        }
    }

    private static boolean rowExists(SQLiteDatabase db, String id) {
        try (Cursor c = db.query("sessions", new String[]{"id"}, "id=?",
                new String[]{id}, null, null, null, "1")) {
            return c.moveToFirst();
        }
    }

    private static SessionRecord readSession(Cursor c) {
        return new SessionRecord(
                c.getString(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("kind")),
                c.getString(c.getColumnIndexOrThrow("title")),
                c.getString(c.getColumnIndexOrThrow("group_key")),
                c.getString(c.getColumnIndexOrThrow("host_onion")),
                c.getString(c.getColumnIndexOrThrow("host_fpr")),
                c.getInt(c.getColumnIndexOrThrow("active")) != 0,
                c.getString(c.getColumnIndexOrThrow("config_json")),
                c.getLong(c.getColumnIndexOrThrow("created_at")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")),
                c.getLong(c.getColumnIndexOrThrow("last_active_at")));
    }
}
