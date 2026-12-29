package org.securechat.mobile.core.sync;

import java.util.Collection;

import org.securechat.mobile.core.Event;

/**
 * 群内事件排序游标：排序键为 (lamport, authorId, id)，与 EventOrdering 一致。
 *
 * <p>游标只推进、不回退。它表示某来源已消费到的排序位置，不表示作者链完整；
 * 作者序号缺口由 {@link SyncGaps} 另行报告。</p>
 */
public final class SyncCursor {
    public final String groupId;
    public final long lamport;
    public final String authorId;
    public final String id;

    private SyncCursor(String groupId, long lamport, String authorId, String id) {
        this.groupId = groupId;
        this.lamport = lamport;
        this.authorId = authorId;
        this.id = id;
    }

    /** 某群排序起点，严格排在所有真实事件之前。 */
    public static SyncCursor initial(String groupId) {
        requireText(groupId, "groupId");
        return new SyncCursor(groupId, 0L, "", "");
    }

    /** 用最后一条已消费事件构造游标。 */
    public static SyncCursor fromEvent(Event event) {
        if (event == null) throw new IllegalArgumentException("event");
        return new SyncCursor(event.groupId, event.lamport, event.authorId, event.id);
    }

    /**
     * 直接使用排序键构造游标（用于从 sync_cursors 等存储恢复）。
     * 起点请使用 {@link #initial(String)}。
     */
    public static SyncCursor of(String groupId, long lamport, String authorId, String id) {
        requireText(groupId, "groupId");
        if (lamport < 0L) throw new IllegalArgumentException("lamport");
        requireText(authorId, "authorId");
        requireText(id, "id");
        return new SyncCursor(groupId, lamport, authorId, id);
    }

    /**
     * 消费一批事件后，把游标单调推进到这批事件中的最大排序键。
     *
     * <p>远端按序返回时这等价于“最后一条事件”；即使输入乱序，结果也只取决于
     * 排序键最大值，并且永远不会回退。null 条目被忽略；跨群事件会抛出
     * IllegalArgumentException，避免把不同群的排序键混在一起。</p>
     */
    public static SyncCursor advance(SyncCursor current, Collection<Event> events) {
        if (current == null) throw new IllegalArgumentException("current");
        SyncCursor result = current;
        if (events == null) return result;
        for (Event e : events) {
            if (e == null) continue;
            if (!current.groupId.equals(e.groupId)) {
                throw new IllegalArgumentException("event group does not match cursor");
            }
            SyncCursor candidate = fromEvent(e);
            if (candidate.compareOrdering(result) > 0) result = candidate;
        }
        return result;
    }

    public boolean isInitial() {
        return lamport == 0L && authorId.isEmpty() && id.isEmpty();
    }

    /**
     * 与另一个同群游标比较排序键。不同群不可比较。
     */
    public int compareOrdering(SyncCursor other) {
        if (other == null) throw new IllegalArgumentException("other");
        requireSameGroup(other.groupId);
        int c = Long.compare(lamport, other.lamport);
        if (c != 0) return c;
        c = authorId.compareTo(other.authorId);
        if (c != 0) return c;
        return id.compareTo(other.id);
    }

    /**
     * 比较游标与同群事件的排序位置：负数表示游标排在事件之前。
     */
    public int compareToEvent(Event event) {
        if (event == null) throw new IllegalArgumentException("event");
        if (!groupId.equals(event.groupId)) {
            throw new IllegalArgumentException("event group does not match cursor");
        }
        int c = Long.compare(lamport, event.lamport);
        if (c != 0) return c;
        c = authorId.compareTo(event.authorId);
        if (c != 0) return c;
        return id.compareTo(event.id);
    }

    private void requireSameGroup(String otherGroupId) {
        if (!groupId.equals(otherGroupId)) {
            throw new IllegalArgumentException("cursor group mismatch");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SyncCursor)) return false;
        SyncCursor that = (SyncCursor) o;
        return lamport == that.lamport
                && groupId.equals(that.groupId)
                && authorId.equals(that.authorId)
                && id.equals(that.id);
    }

    @Override
    public int hashCode() {
        int h = groupId.hashCode();
        h = 31 * h + (int) (lamport ^ (lamport >>> 32));
        h = 31 * h + authorId.hashCode();
        h = 31 * h + id.hashCode();
        return h;
    }

    @Override
    public String toString() {
        return "SyncCursor{group=" + groupId + ", lamport=" + lamport
                + ", author=" + authorId + ", id=" + id + "}";
    }
}
