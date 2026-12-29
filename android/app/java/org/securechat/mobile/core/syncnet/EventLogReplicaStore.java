package org.securechat.mobile.core.syncnet;

import java.util.ArrayList;
import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;
import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.ReplicationMerge;
import org.securechat.mobile.core.sync.SyncCursor;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * {@link ReplicaEventStore} 的内存 EventLog 适配器。
 *
 * <p>查询直接委托 {@link SyncEvents#after}；合并委托
 * {@link ReplicationMerge#merge}，因此 duplicate / conflict / invalid 与 core
 * 语义完全一致。本类在合并前先过滤跨群事件并计入 invalid，避免把别的群的事件
 * 写进本群存储。null 页按空页处理（与 ReplicationMerge 对 null 集合的约定一致）。</p>
 *
 * <p>sourceId 与 now 在本适配器中不参与状态修改：EventLog 既没有来源审计字段，
 * 也没有时间戳字段；保留参数是为了接口一致以及后续 SQLite 实现记录来源游标。
 * 本类不做签名或 prevHash 链校验，验签由调用方在 merge 前完成。</p>
 */
public final class EventLogReplicaStore implements ReplicaEventStore {
    private final EventLog log;

    public EventLogReplicaStore(EventLog log) {
        if (log == null) throw new IllegalArgumentException("log");
        this.log = log;
    }

    public EventLogReplicaStore() {
        this(new EventLog());
    }

    /** 供调用方读取本适配器底层日志（例如检查 size/conflicts）。 */
    public EventLog eventLog() {
        return log;
    }

    @Override
    public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
        requireText(groupId, "groupId");
        if (cursor == null) throw new IllegalArgumentException("cursor");
        if (!groupId.equals(cursor.groupId)) {
            throw new IllegalArgumentException("cursor group does not match groupId");
        }
        return SyncEvents.after(log, cursor, limit);
    }

    @Override
    public MergeResult merge(String sourceId, String groupId, List<Event> page, long now) {
        requireText(sourceId, "sourceId");
        requireText(groupId, "groupId");

        List<Event> accepted = new ArrayList<>();
        int invalid = 0;
        if (page != null) {
            for (Event event : page) {
                if (event == null || !groupId.equals(event.groupId)) {
                    invalid++;
                } else {
                    accepted.add(event);
                }
            }
        }
        MergeResult result = ReplicationMerge.merge(log, accepted);
        return new MergeResult(result.added, result.duplicate, result.conflict,
                result.invalid + invalid);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
