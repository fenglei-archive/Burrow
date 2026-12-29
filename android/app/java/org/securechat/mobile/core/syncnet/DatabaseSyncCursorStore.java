package org.securechat.mobile.core.syncnet;

import org.securechat.mobile.core.CommunityDatabase;
import org.securechat.mobile.core.sync.SyncCursor;

/**
 * {@link SyncCursorStore} 的 CommunityDatabase 适配器。
 *
 * <p>get 直接委托 {@link CommunityDatabase#getSyncCursor(String, String)}：
 * 未保存或旧行缺少 author/event id 时返回 null，协调器会按 initial 游标重新拉取；
 * lamport=0 且 author/event 为空的 initial 行会还原为
 * {@link SyncCursor#initial(String)}。put 委托
 * {@link CommunityDatabase#putSyncCursor(String, SyncCursor, long)}，写入前校验群归属。
 * 底层 putCursor 使用单个 SQLite 事务覆盖该来源行。本类依赖 Android SQLite，
 * 不能在纯 JVM 中直接运行。</p>
 */
public final class DatabaseSyncCursorStore implements SyncCursorStore {
    private final CommunityDatabase database;

    public DatabaseSyncCursorStore(CommunityDatabase database) {
        if (database == null) throw new IllegalArgumentException("database");
        this.database = database;
    }

    @Override
    public SyncCursor get(String sourceId, String groupId) {
        requireText(sourceId, "sourceId");
        requireText(groupId, "groupId");
        return database.getSyncCursor(sourceId, groupId);
    }

    @Override
    public void put(String sourceId, String groupId, SyncCursor cursor, long now) {
        requireText(sourceId, "sourceId");
        requireText(groupId, "groupId");
        if (cursor == null) throw new IllegalArgumentException("cursor");
        if (!groupId.equals(cursor.groupId)) {
            throw new IllegalArgumentException("cursor group does not match groupId");
        }
        database.putSyncCursor(sourceId, cursor, now);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
