package org.securechat.mobile.core;

import java.util.Comparator;

/**
 * 本地确定性排序：先 Lamport，再作者、事件 id。
 * 不拿手机系统时间做最终排序依据，避免时钟偏差导致副本分叉。
 */
public final class EventOrdering implements Comparator<Event> {
    public static final EventOrdering INSTANCE = new EventOrdering();

    private EventOrdering() {}

    @Override
    public int compare(Event a, Event b) {
        int c = Long.compare(a.lamport, b.lamport);
        if (c != 0) return c;
        c = a.authorId.compareTo(b.authorId);
        if (c != 0) return c;
        return a.id.compareTo(b.id);
    }
}
