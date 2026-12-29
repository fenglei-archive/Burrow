package org.securechat.mobile.core;

import java.util.List;

/** 纯 JVM 测试：不依赖 Android，验证事件模型的第一阶段不变量。 */
public final class EventLogTest {
    static int checks = 0;

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static Event event(String id, String group, String author, long seq, long lamport) {
        return new Event(id, "community-1", group, author, seq, lamport,
                1700000000000L + lamport, Event.TYPE_MESSAGE,
                ("payload-" + id).getBytes(), "prev", new byte[]{1, 2, 3});
    }

    public static void main(String[] args) {
        EventLog log = new EventLog();
        Event a1 = event("id-a1", "g1", "alice", 1, 1);
        Event b1 = event("id-b1", "g1", "bob", 1, 2);
        Event a2 = event("id-a2", "g1", "alice", 2, 3);
        Event a1again = event("id-a1-dup", "g1", "alice", 1, 4);

        check(log.size() == 0, "empty log");
        check(log.add(a2), "add a2 before a1 (out of order)");
        check(log.add(b1), "add b1");
        check(log.add(a1), "add a1");
        check(!log.add(a1), "duplicate event id ignored");
        check(log.size() == 3, "size after duplicate");
        check(!log.add(a1again), "same author/seq conflict ignored");
        check(log.conflicts().size() == 1, "conflict recorded");

        List<Event> ordered = log.ordered();
        check(ordered.get(0).id.equals("id-a1"), "order first");
        check(ordered.get(1).id.equals("id-b1"), "order second");
        check(ordered.get(2).id.equals("id-a2"), "order third");

        List<Long> missing = log.missingAuthorSeqs("g1", "alice");
        check(missing.isEmpty(), "no sequence gap");
        check(!log.missingAuthorSeqs("g1", "bob").contains(1L), "bob seq 1 present");

        List<Event> afterFirst = log.after(a1);
        check(afterFirst.size() == 2, "events after first");
        check(afterFirst.get(0).id.equals("id-b1"), "events after first order");

        List<Event> other = log.after(a2);
        check(other.isEmpty(), "nothing after last");

        Event a3 = event("id-a3", "g1", "alice", 4, 5);
        check(log.add(a3), "add a3 with gap");
        List<Long> gap = log.missingAuthorSeqs("g1", "alice");
        check(gap.size() == 1 && gap.get(0) == 3L, "gap detected");
        System.out.println("EVENT_LOG_TEST_OK checks=" + checks);
    }
}
