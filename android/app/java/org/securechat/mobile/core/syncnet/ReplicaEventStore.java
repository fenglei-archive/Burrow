package org.securechat.mobile.core.syncnet;

import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.SyncCursor;

/**
 * 副本事件存储的最小接口，供拉取协议服务端读取事件、供调用方合并拉取结果。
 *
 * <p>游标语义与 {@link SyncCursor} 保持一致：只返回同群中严格排在 cursor
 * 之后的事件，按 (lamport, authorId, id) 升序排列，最多 limit 条。未知群返回
 * 空列表；参数非法（groupId 为空、cursor 属于其他群、limit 不在
 * 1..{@code SyncEvents.MAX_PAGE_SIZE}）应抛出 IllegalArgumentException。</p>
 *
 * <p>merge 只负责本地持久化/合并，不做网络验签；sourceId 和 now 由调用方传入，
 * 便于审计或持久化来源游标，具体实现可以按需使用。</p>
 */
public interface ReplicaEventStore {
    /**
     * 读取同群中严格排在 cursor 之后的前 limit 条事件。
     *
     * @param groupId 群 id，非空
     * @param cursor  非空，且 cursor.groupId 必须等于 groupId
     * @param limit   1..{@code SyncEvents.MAX_PAGE_SIZE}
     */
    List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit);

    /**
     * 合并一页来自 sourceId 的远端事件。
     *
     * <p>实现应区分 duplicate / conflict / invalid，不得覆盖本地已接受事件。
     * 不属于 groupId 的事件必须计入 invalid，不能写进该群存储。</p>
     *
     * @param sourceId 远端副本标识，非空
     * @param groupId  群 id，非空
     * @param page     远端事件页，可为 null
     * @param now      调用方时间（毫秒），仅作审计/持久化用途，不能作为事件排序依据
     */
    MergeResult merge(String sourceId, String groupId, List<Event> page, long now);
}
