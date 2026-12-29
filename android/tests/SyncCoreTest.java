package org.securechat.mobile.core.sync;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;

/**
 * 纯 JVM 测试：只编译 core 的事件模型 + core.sync，不依赖 Android / 网络 / 外部库。
 * 运行方式见文件末尾注释或构建命令。
 */
public final class SyncCoreTest {
    static int checks = 0;

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static void equal(Object actual, Object expected, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    static void checkLong(long actual, long expected, String label) {
        if (actual != expected) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    static void expectThrows(Class<? extends Throwable> expected, Runnable action, String label) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                checks++;
                return;
            }
            throw new AssertionError("CHECK FAILED: " + label
                    + " wrong exception=" + t, t);
        }
        throw new AssertionError("CHECK FAILED: " + label + " did not throw");
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static Event ev(String id, String group, String author, long seq, long lamport,
                    String prevHash, String payload) {
        return new Event(id, "community-1", group, author, seq, lamport,
                1700000000000L + lamport, Event.TYPE_MESSAGE, bytes(payload),
                prevHash, new byte[]{1, 2, 3});
    }

    static String ids(List<Event> events) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).id);
        }
        return sb.toString();
    }

    public static void main(String[] args) {
        hashing();
        lamportObserve();
        authorChainAndCreation();
        replicationMerge();
        cursorAndPaging();
        gaps();
        System.out.println("SYNC_CORE_TEST_OK checks=" + checks);
    }

    static void hashing() {
        equal(EventHasher.sha256Hex(new byte[0]),
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                "SHA-256 empty vector");
        equal(EventHasher.sha256Hex(bytes("abc")),
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                "SHA-256 abc vector");
        equal(EventHasher.hashPayload(null), EventHasher.hashPayload(new byte[0]),
                "null payload equals empty payload");
        equal(EventHasher.hashPayload(bytes("hello")),
                EventHasher.sha256Hex(bytes("hello")), "payload hash");

        Event h1 = new Event("h1", "community-1", "g1", "alice", 1, 7, 1234L,
                Event.TYPE_MESSAGE, bytes("hello"), "", new byte[]{1});
        String hash = EventHasher.hashEvent(h1);
        checkLong(hash.length(), 64, "event hash hex length");
        check(hash.matches("[0-9a-f]{64}"), "event hash lowercase hex");
        equal(hash, EventHasher.sha256Hex(h1.signingMaterial()),
                "event hash is SHA-256 of signingMaterial");
        equal(EventHasher.hashPrev(h1), hash, "hashPrev alias");
        equal(EventHasher.hashEvent(h1), hash, "event hash stable across calls");

        Event sameWithoutSignature = new Event("h1", "community-1", "g1", "alice",
                1, 7, 1234L, Event.TYPE_MESSAGE, bytes("hello"), "",
                new byte[]{9, 9, 9});
        equal(EventHasher.hashEvent(sameWithoutSignature), hash,
                "signature bytes do not change event hash");
        Event differentPayload = new Event("h1", "community-1", "g1", "alice",
                1, 7, 1234L, Event.TYPE_MESSAGE, bytes("HELLO"), "",
                new byte[]{1});
        check(!EventHasher.hashEvent(differentPayload).equals(hash),
                "different payload changes event hash");
        Event differentIdSameFields = new Event("h1-copy", "community-1", "g1", "alice",
                1, 7, 1234L, Event.TYPE_MESSAGE, bytes("hello"), "",
                new byte[]{1});
        equal(EventHasher.hashEvent(differentIdSameFields), hash,
                "id is not part of signing material/hash");
        expectThrows(IllegalArgumentException.class,
                () -> EventHasher.hashEvent(null), "hashEvent null");
        expectThrows(IllegalArgumentException.class,
                () -> EventHasher.sha256Hex(null), "sha256Hex null");
    }

    static void lamportObserve() {
        checkLong(EventCreation.observe(3L, 7L), 7L, "observe remote wins");
        checkLong(EventCreation.observe(9L, 4L), 9L, "observe local wins");
        checkLong(EventCreation.observe(-5L, -1L), 0L, "observe clamps negatives");
        checkLong(EventCreation.observe(Long.MAX_VALUE, 1L), Long.MAX_VALUE,
                "observe max boundary");
        checkLong(EventCreation.nextLamportAfterObserve(3L, 7L), 8L,
                "next lamport after remote observe");
        checkLong(EventCreation.nextLamportAfterObserve(9L, 4L), 10L,
                "next lamport after local-dominant observe");
        checkLong(EventCreation.nextLamport(0L, new EventLog()), 1L,
                "first lamport");

        EventLog log = new EventLog();
        log.add(ev("remote-1", "g2", "bob", 1, 10, "", "remote"));
        checkLong(EventCreation.nextLamport(2L, log), 11L,
                "nextLamport observes known event in another group");
        checkLong(EventCreation.nextLamport(20L, log), 21L,
                "local clock dominates known events");

        final EventLog maxLog = new EventLog();
        maxLog.add(ev("remote-max", "g3", "zoe", 1, Long.MAX_VALUE, "", "max"));
        expectThrows(IllegalStateException.class,
                () -> EventCreation.nextLamport(0L, maxLog),
                "lamport overflow from log");
        expectThrows(IllegalStateException.class,
                () -> EventCreation.nextLamportAfterObserve(Long.MAX_VALUE, 0L),
                "lamport overflow after observe");
        expectThrows(IllegalArgumentException.class,
                () -> EventCreation.nextLamport(0L, null), "null log");
    }

    static void authorChainAndCreation() {
        EventLog log = new EventLog();
        check(EventCreation.lastAuthorEvent(log, "g1", "alice") == null,
                "empty log has no author tip");
        checkLong(EventCreation.nextAuthorSeq(log, "g1", "alice"), 1L,
                "empty author starts at seq 1");
        equal(EventCreation.nextPrevHash(log, "g1", "alice"), "",
                "genesis prevHash is empty");

        NextEvent n1 = EventCreation.prepareNext(log, "g1", "alice", 0L);
        checkLong(n1.authorSeq, 1L, "genesis seq");
        equal(n1.prevHash, "", "genesis prevHash");
        checkLong(n1.lamport, 1L, "genesis lamport");
        checkLong(log.size(), 0, "prepareNext has no side effects");
        checkLong(EventCreation.nextAuthorSeq(log, "g1", "alice"), 1L,
                "nextAuthorSeq no side effects");

        Event e1 = n1.toEvent("a1", "community-1", 1000L, Event.TYPE_MESSAGE,
                bytes("p1"), new byte[]{1});
        check(log.add(e1), "add e1");
        String h1 = EventHasher.hashEvent(e1);

        NextEvent n2 = EventCreation.prepareNext(log, "g1", "alice", 0L);
        checkLong(n2.authorSeq, 2L, "second event seq");
        equal(n2.prevHash, h1, "second event prevHash points to e1");
        checkLong(n2.lamport, 2L, "second event lamport");
        Event e2 = n2.toEvent("a2", "community-1", 1001L, Event.TYPE_MESSAGE,
                bytes("p2"), new byte[]{2});
        check(log.add(e2), "add e2");
        String h2 = EventHasher.hashEvent(e2);
        check(!h1.equals(h2), "successive event hashes differ");

        NextEvent n3AfterObserve = EventCreation.prepareNext(log, "g1", "alice", 50L);
        checkLong(n3AfterObserve.authorSeq, 3L, "seq after observe");
        equal(n3AfterObserve.prevHash, h2, "prev after observe");
        checkLong(n3AfterObserve.lamport, 51L, "local clock observe + tick");
        checkLong(log.size(), 2, "prepareNext with local clock has no side effects");

        NextEvent n3 = EventCreation.prepareNext(log, "g1", "alice", 0L);
        checkLong(n3.authorSeq, 3L, "third event seq");
        equal(n3.prevHash, h2, "third event prevHash points to e2");
        checkLong(n3.lamport, 3L, "third event lamport");
        Event e3 = n3.toEvent("a3", "community-1", 1002L, Event.TYPE_MESSAGE,
                bytes("p3"), new byte[]{3});
        check(log.add(e3), "add e3");
        String h3 = EventHasher.hashEvent(e3);

        NextEvent bob = EventCreation.prepareNext(log, "g1", "bob", 0L);
        checkLong(bob.authorSeq, 1L, "bob independent seq");
        equal(bob.prevHash, "", "bob genesis prevHash");
        checkLong(bob.lamport, 4L, "bob sees alice events");
        Event b1 = bob.toEvent("b1", "community-1", 1003L, Event.TYPE_MESSAGE,
                bytes("b1"), new byte[]{4});
        check(log.add(b1), "add b1");

        NextEvent aliceOtherGroup = EventCreation.prepareNext(log, "g2", "alice", 0L);
        checkLong(aliceOtherGroup.authorSeq, 1L, "author chain is per group");
        equal(aliceOtherGroup.prevHash, "", "other group genesis prevHash");
        checkLong(aliceOtherGroup.lamport, 5L, "shared node lamport clock");
        Event g2a1 = aliceOtherGroup.toEvent("g2-a1", "community-1", 1004L,
                Event.TYPE_MESSAGE, bytes("g2"), new byte[]{5});
        check(log.add(g2a1), "add g2-a1");

        Event remoteHigh = ev("remote-high", "g3", "mallory", 1, 100L, "", "remote");
        check(log.add(remoteHigh), "add high-lamport remote");

        NextEvent n4 = EventCreation.prepareNext(log, "g1", "alice", 0L);
        checkLong(n4.authorSeq, 4L, "fourth event seq");
        equal(n4.prevHash, h3, "fourth event prevHash points to e3");
        checkLong(n4.lamport, 101L, "remote event observed for next local event");
        Event e4 = n4.toEvent("a4", "community-1", 1005L, Event.TYPE_MESSAGE,
                bytes("p4"), new byte[]{6});
        check(log.add(e4), "add e4");
        String h4 = EventHasher.hashEvent(e4);

        equal(EventCreation.lastAuthorEvent(log, "g1", "alice").id, "a4",
                "alice tip by authorSeq, not lamport");
        checkLong(EventCreation.nextAuthorSeq(log, "g1", "alice"), 5L,
                "next seq after chain");
        equal(EventCreation.nextPrevHash(log, "g1", "alice"), h4,
                "next prevHash after chain");
        checkLong(EventCreation.nextLamport(0L, log), 102L,
                "next lamport from highest known");
        checkLong(EventCreation.nextLamport(200L, log), 201L,
                "next lamport from local clock");

        equal(e2.prevHash, h1, "e2 links to e1");
        equal(e3.prevHash, h2, "e3 links to e2");
        equal(e4.prevHash, h3, "e4 links to e3");
        equal(EventCreation.lastAuthorEvent(log, "g2", "alice").id, "g2-a1",
                "other group alice chain independent");
        equal(EventCreation.lastAuthorEvent(log, "g1", "bob").id, "b1",
                "bob chain independent");

        int before = log.size();
        NextEvent n5 = EventCreation.prepareNext(log, "g1", "alice", 0L);
        checkLong(n5.authorSeq, 5L, "next seq after e4");
        equal(n5.prevHash, h4, "next prev after e4");
        checkLong(n5.lamport, 102L, "next lamport after e4");
        checkLong(log.size(), before, "repeated prepareNext pure");

        EventLog gapLog = new EventLog();
        Event gap1 = ev("gap1", "g1", "alice", 1, 1, "", "one");
        Event gap4 = ev("gap4", "g1", "alice", 4, 4, "", "four");
        gapLog.add(gap1);
        gapLog.add(gap4);
        checkLong(EventCreation.nextAuthorSeq(gapLog, "g1", "alice"), 5L,
                "gap does not make creation fill missing seq");
        equal(EventCreation.nextPrevHash(gapLog, "g1", "alice"),
                EventHasher.hashEvent(gap4), "prevHash follows highest known seq");
        NextEvent gapNext = EventCreation.prepareNext(gapLog, "g1", "alice", 0L);
        checkLong(gapNext.authorSeq, 5L, "prepareNext uses max seq + 1");
        checkLong(gapNext.lamport, 5L, "prepareNext lamport over gap log");
        equal(gapNext.prevHash, EventHasher.hashEvent(gap4),
                "prepareNext prevHash over gap log");

        expectThrows(IllegalArgumentException.class,
                () -> EventCreation.prepareNext(null, "g1", "alice", 0L),
                "prepareNext null log");
        expectThrows(IllegalArgumentException.class,
                () -> EventCreation.nextAuthorSeq(new EventLog(), "", "alice"),
                "prepareNext blank group");
        expectThrows(IllegalArgumentException.class,
                () -> EventCreation.nextAuthorSeq(new EventLog(), "g1", " "),
                "prepareNext blank author");
    }

    static void replicationMerge() {
        EventLog log = new EventLog();
        Event a1 = ev("a1", "g1", "alice", 1, 1, "", "a1");
        Event a2 = new Event("a2", "community-1", "g1", "alice", 2, 2,
                1700000000002L, Event.TYPE_MESSAGE, bytes("a2"),
                EventHasher.hashEvent(a1), new byte[]{1});
        Event b1 = ev("b1", "g1", "bob", 1, 3, "", "b1");
        check(log.add(a1), "merge fixture add a1");
        check(log.add(a2), "merge fixture add a2");
        check(log.add(b1), "merge fixture add b1");

        Event a1SameIdDifferentContent = ev("a1", "g1", "alice", 9, 9, "", "evil");
        Event a3 = new Event("a3", "community-1", "g1", "alice", 3, 4,
                1700000000004L, Event.TYPE_MESSAGE, bytes("a3"),
                EventHasher.hashEvent(a2), new byte[]{1});
        Event a2Conflict = ev("a2-conflict", "g1", "alice", 2, 5, "", "conflict");
        Event b2 = new Event("b2", "community-1", "g1", "bob", 2, 6,
                1700000000006L, Event.TYPE_MESSAGE, bytes("b2"),
                EventHasher.hashEvent(b1), new byte[]{1});

        List<Event> remote = Arrays.asList(a1, a1SameIdDifferentContent, a3,
                a2Conflict, b2, null);
        MergeResult result = ReplicationMerge.merge(log, remote);
        checkLong(result.added, 2L, "merge added");
        checkLong(result.duplicate, 2L, "merge duplicate by id");
        checkLong(result.conflict, 1L, "merge conflict");
        checkLong(result.invalid, 1L, "merge null invalid");
        checkLong(result.total(), 6L, "merge total");
        check(result.changed(), "merge changed");
        checkLong(log.size(), 5L, "merge log size");
        equal(ids(log.ordered()), "a1,a2,b1,a3,b2",
                "merge preserves deterministic ordering");
        checkLong(log.conflicts().size(), 1L, "conflict recorded exactly once");
        equal(log.conflicts().get(0).id, "a2-conflict", "conflict event recorded");
        equal(new String(log.ordered().get(1).payload, StandardCharsets.UTF_8), "a2",
                "local a2 still present");
        check(Long.compare(log.ordered().get(4).lamport, 6L) == 0,
                "b2 lamport at end");
        check(log.conflicts().get(0).authorSeq == 2L, "conflict keeps loser seq");
        check(!ids(log.ordered()).contains("a2-conflict"),
                "conflicting event not in accepted log");

        MergeResult repeat = ReplicationMerge.merge(log, remote);
        checkLong(repeat.added, 0L, "repeat merge adds nothing");
        checkLong(repeat.duplicate, 4L, "repeat merge duplicates");
        checkLong(repeat.conflict, 1L, "repeat conflict retried (EventLog semantics)");
        checkLong(repeat.invalid, 1L, "repeat null invalid");
        checkLong(log.size(), 5L, "repeat merge size stable");
        checkLong(log.conflicts().size(), 2L, "EventLog conflict log grows on retry");

        Event late = ev("late", "g1", "alice", 1, 5, "", "late");
        Event early = ev("early", "g1", "alice", 1, 2, "", "early");
        Event zed = ev("zed", "g1", "bob", 1, 1, "", "zed");
        EventLog logA = new EventLog();
        EventLog logB = new EventLog();
        MergeResult resA = ReplicationMerge.merge(logA, Arrays.asList(late, early, zed));
        MergeResult resB = ReplicationMerge.merge(logB, Arrays.asList(zed, late, early));
        checkLong(resA.added, 2L, "permuted batch A added");
        checkLong(resA.conflict, 1L, "permuted batch A conflict");
        checkLong(resB.added, 2L, "permuted batch B added");
        checkLong(resB.conflict, 1L, "permuted batch B conflict");
        equal(ids(logA.ordered()), "zed,early", "permuted batch A winners");
        equal(ids(logB.ordered()), ids(logA.ordered()), "batch order-independent set");
        equal(logA.conflicts().get(0).id, "late", "higher ordering key loses conflict");
        equal(logB.conflicts().get(0).id, "late", "same loser regardless of input order");

        EventLog localWins = new EventLog();
        Event localHigh = ev("local-high", "g1", "alice", 1, 5, "", "local");
        check(localWins.add(localHigh), "local high add");
        MergeResult localWinsResult = ReplicationMerge.merge(localWins,
                Collections.singletonList(early));
        checkLong(localWinsResult.added, 0L, "local wins added");
        checkLong(localWinsResult.conflict, 1L, "local wins conflict");
        equal(ids(localWins.ordered()), "local-high", "local event never overwritten");
        equal(localWins.conflicts().get(0).id, "early", "remote lower key quarantined");

        EventLog crossGroup = new EventLog();
        MergeResult crossResult = ReplicationMerge.merge(crossGroup, Arrays.asList(
                ev("g1-a1", "g1", "alice", 1, 1, "", "g1"),
                ev("g2-a1", "g2", "alice", 1, 2, "", "g2")));
        checkLong(crossResult.added, 2L, "same author/seq in distinct groups both accepted");
        checkLong(crossResult.conflict, 0L, "distinct groups do not conflict");
        checkLong(crossGroup.size(), 2L, "cross-group log size");

        MergeResult empty = ReplicationMerge.merge(new EventLog(), null);
        checkLong(empty.total(), 0L, "null remote collection is empty");
        check(!empty.changed(), "empty merge unchanged");
        expectThrows(IllegalArgumentException.class,
                () -> ReplicationMerge.merge(null, Collections.<Event>emptyList()),
                "null merge log");
    }

    static void cursorAndPaging() {
        EventLog log = new EventLog();
        Event e1 = ev("e1", "g1", "alice", 1, 1, "", "e1");
        Event e2 = ev("e2", "g1", "bob", 1, 2, "", "e2");
        Event e3 = ev("e3", "g1", "carol", 1, 2, "", "e3");
        Event e4 = ev("e4", "g1", "alice", 2, 3, "", "e4");
        Event other = ev("x1", "g2", "alice", 1, 2, "", "x1");
        log.addAll(Arrays.asList(e4, e3, other, e1, e2));
        equal(ids(log.ordered()), "e1,x1,e2,e3,e4", "global ordering fixture");
        equal(ids(SyncEvents.after(log, SyncCursor.initial("g1"), 10)),
                "e1,e2,e3,e4", "after initial is group-filtered and ordered");

        SyncCursor initial = SyncCursor.initial("g1");
        check(initial.groupId.equals("g1"), "initial group");
        checkLong(initial.lamport, 0L, "initial lamport");
        equal(initial.authorId, "", "initial author");
        equal(initial.id, "", "initial id");
        check(initial.isInitial(), "initial marker");

        List<Event> all = SyncEvents.after(log, initial, 10);
        checkLong(all.size(), 4L, "initial page size");
        equal(ids(SyncEvents.after(log, initial, 2)), "e1,e2", "bounded first page");
        equal(ids(SyncEvents.after(log, SyncCursor.fromEvent(e1), 2)), "e2,e3",
                "page strictly after e1");
        equal(ids(SyncEvents.after(log, SyncCursor.fromEvent(e2), 10)), "e3,e4",
                "page after tie-break key e2");
        List<Event> afterLast = SyncEvents.after(log, SyncCursor.fromEvent(e4), 10);
        check(afterLast.isEmpty(), "nothing after last event");
        checkLong(SyncEvents.after(log, initial, SyncEvents.MAX_PAGE_SIZE).size(), 4L,
                "hard max page size accepted");
        expectThrows(IllegalArgumentException.class,
                () -> SyncEvents.after(log, initial, 0), "limit zero");
        expectThrows(IllegalArgumentException.class,
                () -> SyncEvents.after(log, initial, SyncEvents.MAX_PAGE_SIZE + 1),
                "limit above hard max");
        expectThrows(UnsupportedOperationException.class,
                () -> all.add(e1), "returned page is unmodifiable");
        expectThrows(IllegalArgumentException.class,
                () -> SyncEvents.after(null, initial, 1), "null log paging");
        expectThrows(IllegalArgumentException.class,
                () -> SyncEvents.after(log, null, 1), "null cursor paging");

        SyncCursor c2 = SyncCursor.fromEvent(e2);
        equal(SyncCursor.of("g1", 2L, "bob", "e2"), c2, "ordering-key constructor");
        equal(c2.hashCode(), SyncCursor.fromEvent(e2).hashCode(), "cursor hashCode");
        check(!c2.equals(SyncCursor.fromEvent(e1)), "different cursors are not equal");
        check(SyncCursor.initial("g1").compareToEvent(e1) < 0, "initial before first");
        check(c2.compareToEvent(e3) < 0, "same lamport lower author first");
        check(SyncCursor.fromEvent(e3).compareToEvent(e4) < 0,
                "lamport dominates author tie-break");

        Event zero = ev("zero", "g0", "alice", 1, 0, "", "zero");
        check(SyncCursor.initial("g0").compareToEvent(zero) < 0,
                "initial precedes even lamport-zero event");

        SyncCursor advanced = SyncCursor.advance(initial, Arrays.asList(e3, e2));
        equal(advanced, SyncCursor.fromEvent(e3), "advance picks max ordering key");
        SyncCursor noRewind = SyncCursor.advance(advanced, Arrays.asList(e1, e2));
        equal(noRewind, advanced, "advance never rewinds");
        equal(SyncCursor.advance(advanced, null), advanced, "null page keeps cursor");
        equal(SyncCursor.advance(initial, Arrays.asList(null, e1)),
                SyncCursor.fromEvent(e1), "null event ignored in advance");
        SyncCursor sortedPageAdvance = SyncCursor.advance(initial,
                Arrays.asList(e3, e4));
        equal(sortedPageAdvance, SyncCursor.fromEvent(e4),
                "ordered page cursor is last event");

        equal(SyncEvents.snapshotCursor(log, "g1"), SyncCursor.fromEvent(e4),
                "snapshot cursor is local max");
        equal(SyncEvents.snapshotCursor(log, "g2"), SyncCursor.fromEvent(other),
                "snapshot cursor per group");
        SyncCursor emptySnapshot = SyncEvents.snapshotCursor(log, "missing-group");
        check(emptySnapshot.isInitial(), "empty group snapshot is initial");
        equal(emptySnapshot.groupId, "missing-group", "empty snapshot group");

        expectThrows(IllegalArgumentException.class,
                () -> c2.compareToEvent(other), "cross-group cursor/event compare");
        expectThrows(IllegalArgumentException.class,
                () -> c2.compareOrdering(SyncCursor.initial("g2")),
                "cross-group cursor compare");
        expectThrows(IllegalArgumentException.class,
                () -> SyncCursor.advance(c2, Collections.singletonList(other)),
                "cross-group advance");
        expectThrows(IllegalArgumentException.class,
                () -> SyncCursor.of("g1", -1L, "alice", "id"), "negative cursor lamport");
        expectThrows(IllegalArgumentException.class,
                () -> SyncCursor.of("g1", 1L, "", "id"), "blank cursor author");
        expectThrows(IllegalArgumentException.class,
                () -> SyncCursor.fromEvent(null), "null cursor event");
        expectThrows(IllegalArgumentException.class,
                () -> SyncCursor.initial(" "), "blank cursor group");
    }

    static void gaps() {
        EventLog log = new EventLog();
        log.add(ev("alice-1", "g1", "alice", 1, 1, "", "a1"));
        log.add(ev("alice-2", "g1", "alice", 2, 2, "", "a2"));
        log.add(ev("alice-5", "g1", "alice", 5, 5, "", "a5"));
        log.add(ev("bob-2", "g1", "bob", 2, 3, "", "b2"));
        log.add(ev("bob-4", "g1", "bob", 4, 4, "", "b4"));
        log.add(ev("carol-1", "g1", "carol", 1, 6, "", "c1"));
        log.add(ev("carol-2", "g1", "carol", 2, 7, "", "c2"));
        log.add(ev("carol-3", "g1", "carol", 3, 8, "", "c3"));
        log.add(ev("g2-alice-2", "g2", "alice", 2, 9, "", "g2a2"));

        List<SyncGap> inGroup = SyncGaps.inGroup(log, "g1", 10);
        checkLong(inGroup.size(), 2L, "only authors with gaps are returned");
        checkLong(SyncGaps.inGroup(log, "g1").size(), 2L,
                "default gap range limit overload");
        equal(SyncGaps.forAuthor(log, "g1", "alice").toString(),
                SyncGaps.forAuthor(log, "g1", "alice", SyncGaps.DEFAULT_MAX_RANGES)
                        .toString(), "default single-author gap overload");
        SyncGap aliceGap = inGroup.get(0);
        equal(aliceGap.groupId, "g1", "alice gap group");
        equal(aliceGap.authorId, "alice", "gap authors sorted");
        checkLong(aliceGap.maxAuthorSeq, 5L, "alice max seq");
        checkLong(aliceGap.missingCount, 2L, "alice missing count");
        check(aliceGap.needsBackfill(), "alice needs backfill");
        check(!aliceGap.rangesTruncated, "alice ranges complete");
        checkLong(aliceGap.missingRanges.size(), 1L, "alice one range");
        equal(aliceGap.missingRanges.get(0), new SeqRange(3L, 4L),
                "alice missing range 3..4");
        checkLong(aliceGap.firstMissingSeq(), 3L, "alice first missing");

        SyncGap bobGap = inGroup.get(1);
        equal(bobGap.authorId, "bob", "bob gap author");
        checkLong(bobGap.maxAuthorSeq, 4L, "bob max seq");
        checkLong(bobGap.missingCount, 2L, "bob missing count");
        checkLong(bobGap.missingRanges.size(), 2L, "bob two ranges");
        equal(bobGap.missingRanges.get(0), new SeqRange(1L, 1L), "bob range 1");
        equal(bobGap.missingRanges.get(1), new SeqRange(3L, 3L), "bob range 3");
        checkLong(bobGap.firstMissingSeq(), 1L, "bob first missing");

        SyncGap carolGap = SyncGaps.forAuthor(log, "g1", "carol", 10);
        check(!carolGap.needsBackfill(), "carol no gap");
        checkLong(carolGap.maxAuthorSeq, 3L, "carol max seq");
        checkLong(carolGap.missingCount, 0L, "carol missing zero");
        check(carolGap.missingRanges.isEmpty(), "carol no ranges");
        checkLong(carolGap.firstMissingSeq(), 0L, "carol first missing sentinel");
        check(!carolGap.rangesTruncated, "carol not truncated");

        SyncGap noEvents = SyncGaps.forAuthor(log, "g1", "nobody", 10);
        check(!noEvents.needsBackfill(), "unknown author no gap");
        checkLong(noEvents.maxAuthorSeq, 0L, "unknown author max zero");
        checkLong(noEvents.missingCount, 0L, "unknown author missing zero");

        SyncGap g2Alice = SyncGaps.forAuthor(log, "g2", "alice", 10);
        check(g2Alice.needsBackfill(), "g2 alice needs backfill");
        checkLong(g2Alice.maxAuthorSeq, 2L, "g2 alice max");
        checkLong(g2Alice.missingCount, 1L, "g2 alice missing count");
        equal(g2Alice.missingRanges.get(0), new SeqRange(1L, 1L),
                "g2 alice range is group-local");

        List<SyncGap> capped = SyncGaps.inGroup(log, "g1", 1);
        checkLong(capped.size(), 2L, "capped author count");
        check(!capped.get(0).rangesTruncated, "alice one range not truncated at cap 1");
        SyncGap cappedBob = capped.get(1);
        check(cappedBob.rangesTruncated, "bob ranges truncated at cap 1");
        checkLong(cappedBob.missingRanges.size(), 1L, "bob only first range kept");
        equal(cappedBob.missingRanges.get(0), new SeqRange(1L, 1L),
                "bob kept first range");
        checkLong(cappedBob.missingCount, 2L, "truncation still reports full count");
        check(cappedBob.needsBackfill(), "truncated gap still needs backfill");
        checkLong(cappedBob.firstMissingSeq(), 1L, "truncated first missing");

        SyncGap aliceCapped = SyncGaps.forAuthor(log, "g1", "alice", 1);
        equal(aliceCapped.missingRanges.get(0), new SeqRange(3L, 4L),
                "single author cap keeps range");

        check(SyncGaps.inGroup(log, "no-events", 10).isEmpty(),
                "group without events has no gap report");
        expectThrows(IllegalArgumentException.class,
                () -> SyncGaps.forAuthor(log, "g1", "alice", 0),
                "gap range limit zero");
        expectThrows(IllegalArgumentException.class,
                () -> SyncGaps.forAuthor(log, "g1", "alice",
                        SyncGaps.MAX_RANGES_LIMIT + 1),
                "gap range limit above hard max");
        expectThrows(IllegalArgumentException.class,
                () -> SyncGaps.inGroup(null, "g1", 1), "gap null log");
        expectThrows(IllegalArgumentException.class,
                () -> SyncGaps.forAuthor(log, "g1", "", 1), "gap blank author");

        EventLog huge = new EventLog();
        huge.add(ev("huge-1", "g1", "mallory", 1, 1, "", "m1"));
        huge.add(ev("huge-2", "g1", "mallory", 2000000000L, 2, "", "m2"));
        SyncGap hugeGap = SyncGaps.forAuthor(huge, "g1", "mallory", 10);
        checkLong(hugeGap.maxAuthorSeq, 2000000000L, "huge gap max seq");
        checkLong(hugeGap.missingCount, 1999999998L, "huge gap missing count");
        checkLong(hugeGap.missingRanges.size(), 1L, "huge gap stays one range");
        SeqRange hugeRange = hugeGap.missingRanges.get(0);
        checkLong(hugeRange.from, 2L, "huge range from");
        checkLong(hugeRange.to, 1999999999L, "huge range to");
        checkLong(hugeRange.count(), 1999999998L, "huge range count");
        checkLong(hugeGap.firstMissingSeq(), 2L, "huge first missing");
        check(hugeGap.needsBackfill(), "huge gap needs backfill");
        check(!hugeGap.rangesTruncated, "huge gap not truncated");

        EventLog extreme = new EventLog();
        extreme.add(ev("max-1", "g1", "eve", 1, 1, "", "e1"));
        extreme.add(new Event("max-2", "community-1", "g1", "eve",
                Long.MAX_VALUE, 2, 1700000000002L, Event.TYPE_MESSAGE,
                bytes("emax"), "", new byte[]{1}));
        SyncGap extremeGap = SyncGaps.forAuthor(extreme, "g1", "eve", 10);
        checkLong(extremeGap.maxAuthorSeq, Long.MAX_VALUE, "extreme gap max seq");
        checkLong(extremeGap.missingCount, Long.MAX_VALUE - 2L,
                "extreme gap missing count");
        checkLong(extremeGap.missingRanges.get(0).from, 2L,
                "extreme range from");
        checkLong(extremeGap.missingRanges.get(0).to, Long.MAX_VALUE - 1L,
                "extreme range to");
        checkLong(extremeGap.missingRanges.get(0).count(), Long.MAX_VALUE - 2L,
                "extreme range count");

        EventLog chainGap = new EventLog();
        Event cg1 = ev("cg1", "g1", "alice", 1, 1, "", "one");
        Event cg4 = ev("cg4", "g1", "alice", 4, 4, "", "four");
        chainGap.add(cg1);
        chainGap.add(cg4);
        checkLong(EventCreation.nextAuthorSeq(chainGap, "g1", "alice"), 5L,
                "creation helper reports next seq past gap");
        equal(EventCreation.nextPrevHash(chainGap, "g1", "alice"),
                EventHasher.hashEvent(cg4), "creation helper prevHash over gap");
        SyncGap chainGapReport = SyncGaps.forAuthor(chainGap, "g1", "alice", 10);
        check(chainGapReport.needsBackfill(), "gap report flags backfill");
        equal(chainGapReport.missingRanges.get(0), new SeqRange(2L, 3L),
                "gap report range for chain fixture");
    }

    /*
     * 编译/运行（Java 8 目标，仅 core + sync + 本测试）：
     *
     *   rm -rf /tmp/burrow-sync-classes
     *   mkdir -p /tmp/burrow-sync-classes
     *   javac --release 8 -encoding UTF-8 -d /tmp/burrow-sync-classes \
     *     app/java/org/securechat/mobile/core/Event.java \
     *     app/java/org/securechat/mobile/core/EventOrdering.java \
     *     app/java/org/securechat/mobile/core/EventLog.java \
     *     app/java/org/securechat/mobile/core/sync/*.java \
     *     tests/SyncCoreTest.java
     *   java -cp /tmp/burrow-sync-classes org.securechat.mobile.core.sync.SyncCoreTest
     */
}
