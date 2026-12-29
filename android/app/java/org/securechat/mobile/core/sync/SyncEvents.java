package org.securechat.mobile.core.sync;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;

/**
 * 基于幂等排序键的事件分页查询。
 *
 * <p>EventLog 是纯内存参考实现，只提供 ordered() 全量排序快照，因此每次查询
 * 都会排序当前日志；结果数量和扫描循环都有硬上限，不会随 authorSeq 或游标
 * 间隙无限展开。生产数据库应使用
 * (group_id, lamport, author_id, id) 索引 + LIMIT 实现同等语义。</p>
 */
public final class SyncEvents {
    /** 单次增量查询的最大事件数，避免一次请求无界扩张。 */
    public static final int MAX_PAGE_SIZE = 1000;

    private SyncEvents() {}

    /**
     * 返回同群中严格排在 cursor 之后的前 limit 条事件，按 EventOrdering 排序。
     *
     * @param cursor 非空；首次同步用 {@link SyncCursor#initial(String)}
     * @param limit  1..MAX_PAGE_SIZE
     */
    public static List<Event> after(EventLog log, SyncCursor cursor, int limit) {
        if (log == null) throw new IllegalArgumentException("log");
        if (cursor == null) throw new IllegalArgumentException("cursor");
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be 1.." + MAX_PAGE_SIZE);
        }
        List<Event> out = new ArrayList<>();
        for (Event e : log.ordered()) {
            if (!cursor.groupId.equals(e.groupId)) continue;
            if (cursor.compareToEvent(e) < 0) {
                out.add(e);
                if (out.size() == limit) break;
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * 返回某群当前本地日志中排序位置最大的事件游标；没有事件时返回起点。
     *
     * <p>适合做“整库快照的最大边界”或本地已完整扫描后的续传点；它不能证明
     * 游标之前没有缺口，也不应直接当作某个远端来源的已消费游标。远端来源游标
     * 应从实际消费到的页面用 {@link SyncCursor#advance} 推进。</p>
     */
    public static SyncCursor snapshotCursor(EventLog log, String groupId) {
        if (log == null) throw new IllegalArgumentException("log");
        SyncCursor cursor = SyncCursor.initial(groupId);
        for (Event e : log.ordered()) {
            if (!groupId.equals(e.groupId)) continue;
            SyncCursor candidate = SyncCursor.fromEvent(e);
            if (candidate.compareOrdering(cursor) > 0) cursor = candidate;
        }
        return cursor;
    }
}
