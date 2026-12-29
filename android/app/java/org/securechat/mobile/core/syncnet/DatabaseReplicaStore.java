package org.securechat.mobile.core.syncnet;

import java.util.List;

import org.securechat.mobile.core.CommunityDatabase;
import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.SyncCursor;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * {@link ReplicaEventStore} 的 Android SQLite 适配器。
 *
 * <p>eventsAfter 校验参数后委托给
 * {@link CommunityDatabase#eventsAfter(String, long, String, String, int)}，
 * 使用 (group_id, lamport, author_id, id) 索引和 LIMIT，游标语义与
 * {@link SyncCursor} 一致（initial 游标可匹配 lamport=0 的真实事件）。
 * merge 委托 {@link CommunityDatabase#mergeRemoteEvents(String, String, List, long)}，
 * 跨群/null 事件计入 invalid，不写入本群。</p>
 *
 * <p><b>Android SQLite 事务行为：</b>CommunityDatabase.mergeRemoteEvents 在一个
 * {@code beginTransaction()} 事务内完成事件 id 去重、author_seq 冲突记录、事件插入
 * 以及该来源游标的推进；事务提交前其他读连接看不到半页数据，回滚会同时撤销事件
 * 与游标。数据库启用了 WAL，eventsAfter 的读查询看到的是一个提交快照。协调器的
 * merge 与单独的游标 put 是两次调用，不在同一事务内；若进程在两者之间退出，可能
 * 出现“事件已合并、来源游标尚未更新”的窗口，下一次拉取会重复收到同一页并依赖
 * 幂等 merge 去重，不会丢事件。本适配器不做签名、解密或 prevHash 链校验，验签由
 * 调用方/协调器在 merge 前完成。</p>
 *
 * <p>本类依赖 Android SQLiteDatabase，不能在纯 JVM 中直接运行。</p>
 */
public final class DatabaseReplicaStore implements ReplicaEventStore {
    private final CommunityDatabase database;

    public DatabaseReplicaStore(CommunityDatabase database) {
        if (database == null) throw new IllegalArgumentException("database");
        this.database = database;
    }

    @Override
    public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
        requireText(groupId, "groupId");
        if (cursor == null) throw new IllegalArgumentException("cursor");
        if (!groupId.equals(cursor.groupId)) {
            throw new IllegalArgumentException("cursor group does not match groupId");
        }
        if (limit < 1 || limit > SyncEvents.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be 1.." + SyncEvents.MAX_PAGE_SIZE);
        }
        return database.eventsAfter(groupId, cursor.lamport, cursor.authorId, cursor.id, limit);
    }

    @Override
    public MergeResult merge(String sourceId, String groupId, List<Event> page, long now) {
        requireText(sourceId, "sourceId");
        requireText(groupId, "groupId");
        return database.mergeRemoteEvents(sourceId, groupId, page, now);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
