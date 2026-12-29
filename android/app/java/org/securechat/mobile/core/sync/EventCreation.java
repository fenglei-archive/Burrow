package org.securechat.mobile.core.sync;

import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;
import org.securechat.mobile.core.EventOrdering;

/**
 * 无副作用的本地事件创建辅助。
 *
 * <p>Lamport 时钟是节点级的：计算下一值时观察 EventLog 中所有已知事件
 * （包括其他群/社区），而不只观察当前群。这样在任何群之间复用同一逻辑时钟
 * 也不会产生“新事件的时间戳小于已知事件”的回退。</p>
 *
 * <p>{@link #observe(long, long)} 是接收远端事件时的合并半步：只取最大值，
 * 不额外加一；只有真的要创建本地事件时才需要再 tick 一次。可直接使用
 * {@link #nextLamportAfterObserve(long, long)}，或基于本地时钟和日志使用
 * {@link #nextLamport(long, EventLog)} / {@link #prepareNext}。</p>
 *
 * <p>所有方法都不修改 EventLog。若存在并发写入，调用方需保证
 * “prepareNext → 签名 → add”整体串行，否则两个新的本地事件可能拿到相同
 * authorSeq。EventLog 本身按 authorSeq 拒绝冲突，不会覆盖旧事件。</p>
 */
public final class EventCreation {
    private EventCreation() {}

    /**
     * 接收远端事件后的本地时钟：max(localClock, remoteLamport)，负数按 0 处理。
     * 本方法不创建事件，所以不执行 +1。
     */
    public static long observe(long localClock, long remoteLamport) {
        return Math.max(0L, Math.max(localClock, remoteLamport));
    }

    /**
     * 在合并了一个远端 Lamport 之后，下一条本地事件应使用的 Lamport：
     * max(localClock, remoteLamport) + 1。溢出时抛出 IllegalStateException。
     */
    public static long nextLamportAfterObserve(long localClock, long remoteLamport) {
        return increment(observe(localClock, remoteLamport), "lamport overflow");
    }

    /**
     * 下一条本地事件的 Lamport：max(localClock, 日志中所有事件的 lamport) + 1。
     * 这里观察的是整个 EventLog，而非单个群。
     */
    public static long nextLamport(long localClock, EventLog log) {
        if (log == null) throw new IllegalArgumentException("log");
        long highest = 0L;
        List<Event> ordered = log.ordered();
        for (Event e : ordered) {
            if (e.lamport > highest) highest = e.lamport;
        }
        return increment(observe(localClock, highest), "lamport overflow");
    }

    /**
     * 某个 (groupId, authorId) 的下一个 authorSeq。
     * 没有历史事件时为 1；否则为已知最大 authorSeq + 1。
     */
    public static long nextAuthorSeq(EventLog log, String groupId, String authorId) {
        Event last = lastAuthorEvent(log, groupId, authorId);
        if (last == null) return 1L;
        return increment(last.authorSeq, "authorSeq overflow");
    }

    /**
     * 该作者在群内 authorSeq 最大的已知事件；没有则为 null。
     * 注意作者链按 authorSeq 而不是 Lamport/排序键寻找上一条。
     */
    public static Event lastAuthorEvent(EventLog log, String groupId, String authorId) {
        requireLogAndIds(log, groupId, authorId);
        Event tip = null;
        for (Event e : log.ordered()) {
            if (!e.groupId.equals(groupId) || !e.authorId.equals(authorId)) continue;
            if (tip == null || e.authorSeq > tip.authorSeq
                    || (e.authorSeq == tip.authorSeq
                    && EventOrdering.INSTANCE.compare(e, tip) > 0)) {
                tip = e;
            }
        }
        return tip;
    }

    /**
     * 下一条同作者事件的 prevHash。没有历史事件时返回空串（链起点）。
     */
    public static String nextPrevHash(EventLog log, String groupId, String authorId) {
        Event last = lastAuthorEvent(log, groupId, authorId);
        return last == null ? "" : EventHasher.hashEvent(last);
    }

    /**
     * 一次一致快照下计算下一条事件所需的全部字段，不修改日志。
     *
     * <p>authorSeq 始终是已知最大序号 + 1；即使日志中间有缺口也不会回填缺口，
     * 否则会和尚未拉取的远端事件撞 authorSeq。缺口由 {@link SyncGaps} 单独报告。</p>
     */
    public static NextEvent prepareNext(EventLog log, String groupId, String authorId,
                                        long localClock) {
        requireLogAndIds(log, groupId, authorId);
        Event tip = null;
        long highestLamport = 0L;
        List<Event> ordered = log.ordered();
        for (Event e : ordered) {
            if (e.lamport > highestLamport) highestLamport = e.lamport;
            if (e.groupId.equals(groupId) && e.authorId.equals(authorId)) {
                if (tip == null || e.authorSeq > tip.authorSeq
                        || (e.authorSeq == tip.authorSeq
                        && EventOrdering.INSTANCE.compare(e, tip) > 0)) {
                    tip = e;
                }
            }
        }
        long seq = tip == null ? 1L : increment(tip.authorSeq, "authorSeq overflow");
        String prevHash = tip == null ? "" : EventHasher.hashEvent(tip);
        long lamport = increment(observe(localClock, highestLamport), "lamport overflow");
        return new NextEvent(groupId, authorId, seq, prevHash, lamport);
    }

    private static long increment(long value, String message) {
        if (value == Long.MAX_VALUE) throw new IllegalStateException(message);
        return value + 1L;
    }

    private static void requireLogAndIds(EventLog log, String groupId, String authorId) {
        if (log == null) throw new IllegalArgumentException("log");
        requireText(groupId, "groupId");
        requireText(authorId, "authorId");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }
}
