package org.securechat.mobile.core;

/**
 * 持久化 outbox 中一行的纯数据模型，不依赖 Android API。
 *
 * state 约定：
 * - {@link #STATE_PENDING}：等待首次发送；
 * - {@link #STATE_FAILED}：最近一次发送失败，到达 nextAttemptAt 后重试；
 * - {@link #STATE_DONE}：已成功发送。
 *
 * 只有 pending / failed 且 nextAttemptAt <= now 的项会被 CommunityDatabase 取为待发送项。
 */
public final class OutboxItem {
    public static final String STATE_PENDING = "pending";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_DONE = "done";

    public final String id;
    public final String communityId;
    public final String groupId;
    public final String kind;
    public final String target;
    public final byte[] payload;
    public final String state;
    public final int attempts;
    public final long nextAttemptAt;
    public final long createdAt;
    public final long updatedAt;

    /** 新建待发送项：state=pending，attempts=0，nextAttemptAt=createdAt=updatedAt=now。 */
    public OutboxItem(String id, String communityId, String groupId, String kind,
                      String target, byte[] payload, long now) {
        this(id, communityId, groupId, kind, target, payload,
                STATE_PENDING, 0, now, now, now);
    }

    public OutboxItem(String id, String communityId, String groupId, String kind,
                      String target, byte[] payload, String state, int attempts,
                      long nextAttemptAt, long createdAt, long updatedAt) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("outbox id");
        }
        this.id = id;
        this.communityId = communityId == null ? "" : communityId;
        this.groupId = groupId == null ? "" : groupId;
        this.kind = kind == null ? "" : kind;
        this.target = target == null ? "" : target;
        this.payload = payload == null ? new byte[0] : payload.clone();
        this.state = state == null || state.trim().isEmpty() ? STATE_PENDING : state;
        this.attempts = Math.max(0, attempts);
        this.nextAttemptAt = nextAttemptAt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    /** 该条目当前是否已到发送时间（state 为 pending/failed 且到达 nextAttemptAt）。 */
    public boolean isDue(long now) {
        return (STATE_PENDING.equals(state) || STATE_FAILED.equals(state))
                && nextAttemptAt <= now;
    }
}
