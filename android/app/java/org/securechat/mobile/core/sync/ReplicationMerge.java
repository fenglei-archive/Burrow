package org.securechat.mobile.core.sync;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;
import org.securechat.mobile.core.EventOrdering;

/**
 * 把远端事件集合合并进本机 EventLog 的纯 Java 逻辑。
 *
 * <p>远端集合先按 {@link EventOrdering} 排序，再逐个交给 EventLog.add，
 * 因此结果不依赖网络到达顺序或调用方提供集合的迭代顺序。冲突仍遵循
 * EventLog 语义：id 优先去重；同一个 (groupId, authorId, authorSeq) 只接受
 * 第一条，后续不同 id 的事件被拒绝并记入 EventLog.conflicts()；本机已存在的
 * 事件永远不会被远端覆盖。</p>
 *
 * <p>本类不做签名、加密正文或 prevHash 链校验，这些应由上层身份/协议层在
 * 调用 merge 前完成。调用方也不要对同一事件集合的冲突结果期待幂等计数：
 * 冲突事件不会进入 EventLog，重试传入仍会再次被记为 conflict。</p>
 */
public final class ReplicationMerge {
    private ReplicationMerge() {}

    /**
     * 合并远端事件。null 集合按空集合处理；集合内的 null 条目计入 invalid。
     * log 为 null 时抛出 IllegalArgumentException。
     */
    public static MergeResult merge(EventLog log, Collection<Event> remoteEvents) {
        if (log == null) throw new IllegalArgumentException("log");
        List<Event> sorted = new ArrayList<>();
        int invalid = 0;
        if (remoteEvents != null) {
            for (Event e : remoteEvents) {
                if (e == null) invalid++;
                else sorted.add(e);
            }
        }
        if (sorted.isEmpty()) {
            return new MergeResult(0, 0, 0, invalid);
        }
        Collections.sort(sorted, EventOrdering.INSTANCE);

        // EventLog 的所有方法都在 log 实例锁上同步；这里锁住整个分类+追加过程，
        // 让“先看快照再 add”与其它写入者互斥。
        synchronized (log) {
            Set<String> ids = new HashSet<>();
            Set<String> seqKeys = new HashSet<>();
            for (Event e : log.ordered()) {
                ids.add(e.id);
                seqKeys.add(seqKey(e.groupId, e.authorId, e.authorSeq));
            }

            int added = 0;
            int duplicate = 0;
            int conflict = 0;
            for (Event e : sorted) {
                if (ids.contains(e.id)) {
                    duplicate++;
                    continue;
                }
                String key = seqKey(e.groupId, e.authorId, e.authorSeq);
                boolean seqOccupied = seqKeys.contains(key);
                boolean accepted = log.add(e);
                if (accepted) {
                    ids.add(e.id);
                    seqKeys.add(key);
                    added++;
                } else if (seqOccupied) {
                    conflict++;
                } else {
                    // 防御性分支：锁内快照不应漏掉 id；若 EventLog 实现了额外拒绝规则，
                    // 同样按“未追加且未占作者序号”归为 duplicate，绝不覆盖本机事件。
                    duplicate++;
                }
            }
            return new MergeResult(added, duplicate, conflict, invalid);
        }
    }

    /** 与 EventLog 内部使用的键格式保持一致，确保冲突语义完全相同。 */
    private static String seqKey(String groupId, String authorId, long authorSeq) {
        return groupId + "\u0000" + authorId + "\u0000" + authorSeq;
    }
}
