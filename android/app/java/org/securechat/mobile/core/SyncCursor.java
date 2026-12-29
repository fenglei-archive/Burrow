package org.securechat.mobile.core;

/**
 * 某个同步来源在某个群上的增量游标，对应 sync_cursors 表一行。
 *
 * lamport / eventId 对应 EventOrdering 的确定性事件顺序游标，
 * 不依赖本机系统时间，也不代表某个可信时钟。
 */
public final class SyncCursor {
    public final String sourceId;
    public final String groupId;
    public final long lamport;
    public final String authorId;
    public final String eventId;
    public final long updatedAt;

    public SyncCursor(String sourceId, String groupId, long lamport,
                      String eventId, long updatedAt) {
        this(sourceId, groupId, lamport, "", eventId, updatedAt);
    }

    public SyncCursor(String sourceId, String groupId, long lamport, String authorId,
                      String eventId, long updatedAt) {
        if (sourceId == null || sourceId.trim().isEmpty()) {
            throw new IllegalArgumentException("source id");
        }
        if (groupId == null || groupId.trim().isEmpty()) {
            throw new IllegalArgumentException("group id");
        }
        this.sourceId = sourceId;
        this.groupId = groupId;
        this.lamport = Math.max(0L, lamport);
        this.authorId = authorId == null ? "" : authorId;
        this.eventId = eventId == null ? "" : eventId;
        this.updatedAt = updatedAt;
    }
}
