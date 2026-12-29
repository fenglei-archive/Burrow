package org.securechat.mobile.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存事件日志，供测试和协议推理使用。
 *
 * 它是未来 SQLite 事件表的内存模型：
 * - 按事件 id 去重；
 * - 同一个 (groupId, authorId, authorSeq) 只接受一个事件；
 * - 排序完全确定，不依赖手机系统时间；
 * - 能指出某作者的事件序号缺口，缺口意味着需要向其他副本补拉。
 */
public final class EventLog {
    private final LinkedHashMap<String, Event> byId = new LinkedHashMap<>();
    private final HashMap<String, String> seqIndex = new HashMap<>();
    private final ArrayList<Event> conflicts = new ArrayList<>();

    public synchronized boolean add(Event event) {
        if (event == null) return false;
        if (byId.containsKey(event.id)) return false;
        String key = key(event.groupId, event.authorId, event.authorSeq);
        if (seqIndex.containsKey(key)) {
            conflicts.add(event);
            return false;
        }
        byId.put(event.id, event);
        seqIndex.put(key, event.id);
        return true;
    }

    public synchronized int addAll(List<Event> events) {
        int added = 0;
        if (events == null) return 0;
        for (Event e : events) if (add(e)) added++;
        return added;
    }

    public synchronized List<Event> ordered() {
        List<Event> out = new ArrayList<>(byId.values());
        Collections.sort(out, EventOrdering.INSTANCE);
        return out;
    }

    /** 返回严格排在 cursor 之后的事件；cursor 为 null 时返回全部。 */
    public synchronized List<Event> after(Event cursor) {
        List<Event> ordered = ordered();
        if (cursor == null) return ordered;
        List<Event> out = new ArrayList<>();
        for (Event e : ordered) {
            if (EventOrdering.INSTANCE.compare(e, cursor) > 0) {
                out.add(e);
            }
        }
        return out;
    }

    public synchronized List<Long> missingAuthorSeqs(String groupId, String authorId) {
        long max = 0;
        for (Event e : byId.values()) {
            if (e.groupId.equals(groupId) && e.authorId.equals(authorId)) {
                max = Math.max(max, e.authorSeq);
            }
        }
        List<Long> missing = new ArrayList<>();
        if (max > 100000L) return missing; // 防止恶意超大序号耗尽内存
        for (long seq = 1; seq <= max; seq++) {
            if (!seqIndex.containsKey(key(groupId, authorId, seq))) missing.add(seq);
        }
        return missing;
    }

    public synchronized int size() {
        return byId.size();
    }

    public synchronized List<Event> conflicts() {
        return new ArrayList<>(conflicts);
    }

    private static String key(String groupId, String authorId, long seq) {
        return groupId + "\u0000" + authorId + "\u0000" + seq;
    }
}
