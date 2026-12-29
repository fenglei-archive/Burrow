package org.securechat.mobile.core.syncnet;

import org.securechat.mobile.core.sync.SyncCursor;

/**
 * 按 (sourceId, groupId) 持久化副本来源游标的存储抽象。
 *
 * <p>{@link #get} 在没有已保存游标时返回 null；调用方应使用
 * {@link SyncCursor#initial(String)} 作为起点。实现必须拒绝空的 sourceId/groupId，
 * 并保证返回游标的 groupId 等于请求的 groupId。{@link #put} 写入的游标必须属于
 * 传入的 groupId，now 仅用于审计/更新时间，不参与事件排序。</p>
 */
public interface SyncCursorStore {
    /** 读取来源游标；不存在时返回 null。 */
    SyncCursor get(String sourceId, String groupId);

    /** 覆盖写入该来源游标。 */
    void put(String sourceId, String groupId, SyncCursor cursor, long now);
}
