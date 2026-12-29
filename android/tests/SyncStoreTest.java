import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;
import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.SyncCursor;
import org.securechat.mobile.core.sync.SyncEvents;
import org.securechat.mobile.core.syncnet.AuthorKeyProvider;
import org.securechat.mobile.core.syncnet.Ed25519EventValidator;
import org.securechat.mobile.core.syncnet.EventLogReplicaStore;
import org.securechat.mobile.core.syncnet.EventValidationException;
import org.securechat.mobile.core.syncnet.EventValidator;
import org.securechat.mobile.core.syncnet.ReplicaEventStore;
import org.securechat.mobile.core.syncnet.ReplicaSyncClient;
import org.securechat.mobile.core.syncnet.ReplicaSyncCoordinator;
import org.securechat.mobile.core.syncnet.ReplicaSyncServer;
import org.securechat.mobile.core.syncnet.StructuralEventValidator;
import org.securechat.mobile.core.syncnet.SyncCursorStore;
import org.securechat.mobile.core.syncnet.SyncWire;
import org.securechat.mobile.core.syncnet.SyncWireException;
import org.securechat.mobile.crypto.Identity;
import org.securechat.mobile.crypto.Primitives;

/**
 * 纯 JVM 测试：ReplicaSyncCoordinator + 游标存储 + 校验器 + 真实 ReplicaSyncClient/Server。
 *
 * 只使用 127.0.0.1 回环 socket；不连接外网，不依赖 Android 运行时。
 * Android SQLite 适配器（DatabaseReplicaStore/DatabaseSyncCursorStore）只做编译验证，
 * 本测试用内存 ReplicaEventStore/SyncCursorStore 覆盖协调器语义。
 */
public final class SyncStoreTest {
    static int checks = 0;

    public static void main(String[] args) throws Exception {
        structuralValidation();
        paginationPersistenceAndIdempotency();
        maxPagesResume();
        networkFailureKeepsCommittedCursor();
        invalidSignaturePageDoesNotAdvanceCursor();
        crossGroupPageRejectedWithoutCursorMove();
        ed25519Validation();
        constructorAndArgumentValidation();
        System.out.println("SYNC_STORE_TEST_OK checks=" + checks);
    }

    // ------------------------------------------------------------------ tests

    static void structuralValidation() {
        StructuralEventValidator validator = new StructuralEventValidator();
        Event ok = ev("s1", "g1", "alice", 1, 0, "");
        validator.validate("g1", ok);
        checks++;
        expectThrows(EventValidationException.class,
                () -> validator.validate("g2", ok), "structural rejects cross-group");
        expectThrows(EventValidationException.class,
                () -> validator.validate("g1", null), "structural rejects null");
        expectThrows(IllegalArgumentException.class,
                () -> validator.validate(" ", ok), "structural rejects blank expected group");
    }

    static void paginationPersistenceAndIdempotency() throws Exception {
        EventLog source = new EventLog();
        Event e1 = ev("e1", "g1", "alice", 1, 1, "one");
        Event e2 = ev("e2", "g1", "bob", 1, 2, "two");
        Event e3 = ev("e3", "g1", "carol", 1, 2, "three");
        Event e4 = ev("e4", "g1", "alice", 2, 3, "four");
        Event e5 = ev("e5", "g1", "bob", 2, 3, "five");
        Event x1 = ev("x1", "g2", "zoe", 1, 2, "other-group");
        source.addAll(Arrays.asList(e5, e3, x1, e1, e4, e2));

        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        ReplicaSyncCoordinator coordinator =
                new ReplicaSyncCoordinator(dest, cursors, "source-a");
        ServerHarness harness = ServerHarness.start(new EventLogReplicaStore(source),
                2000, 64);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                // 本地参数错误必须在发起任何网络帧前失败。
                expectThrows(IllegalArgumentException.class,
                        () -> coordinator.pullFrom(client, "g1", 0, 5),
                        "pageSize zero");
                expectThrows(IllegalArgumentException.class,
                        () -> coordinator.pullFrom(client, "g1",
                                SyncEvents.MAX_PAGE_SIZE + 1, 5),
                        "pageSize above cap");
                expectThrows(IllegalArgumentException.class,
                        () -> coordinator.pullFrom(client, "g1", 1, 0),
                        "maxPages zero");
                expectThrows(IllegalArgumentException.class,
                        () -> coordinator.pullFrom(client, "g1", 1,
                                ReplicaSyncCoordinator.MAX_PAGES + 1),
                        "maxPages above cap");
                expectThrows(IllegalArgumentException.class,
                        () -> coordinator.pullFrom(client, " ", 1, 1),
                        "blank group");
                cursors.force("source-a", "g1", SyncCursor.initial("g2"));
                expectThrows(IllegalArgumentException.class,
                        () -> coordinator.pullFrom(client, "g1", 1, 1),
                        "stored cursor of another group rejected before I/O");
                cursors.clear();
                checkLong(dest.mergeCalls, 0, "no merge after local argument failures");

                ReplicaSyncCoordinator.PullSummary first =
                        coordinator.pullFrom(client, "g1", 2, 10);
                equal(first.sourceId, "source-a", "summary sourceId");
                equal(first.groupId, "g1", "summary groupId");
                checkLong(first.pages, 4, "pages include final empty page");
                checkLong(first.fetched, 5, "fetched events");
                checkLong(first.added, 5, "added events");
                checkLong(first.duplicate, 0, "first pull duplicates");
                checkLong(first.conflict, 0, "first pull conflicts");
                checkLong(first.invalid, 0, "first pull invalid");
                equal(first.cursor, SyncCursor.fromEvent(e5), "final cursor e5");
                check(first.reachedEnd, "first pull reached empty page");
                equal(ids(eventsOf(dest, "g1")), "e1,e2,e3,e4,e5",
                        "destination has only g1 in order");
                check(eventsOf(dest, "g2").isEmpty(), "destination did not accept g2");
                equal(cursors.get("source-a", "g1"), SyncCursor.fromEvent(e5),
                        "cursor persisted after success");
                checkLong(cursors.puts, 3, "cursor persisted once per advanced page");
                equal(cursorIds(cursors.history), "e2,e4,e5",
                        "persisted cursor progression");

                // 同一游标再次拉取：只收到空页，不重复 merge，不重写游标。
                ReplicaSyncCoordinator.PullSummary repeat =
                        coordinator.pullFrom(client, "g1", 2, 10);
                checkLong(repeat.pages, 1, "repeat pull one empty page");
                checkLong(repeat.fetched, 0, "repeat pull fetched none");
                checkLong(repeat.added, 0, "repeat pull added none");
                checkLong(dest.mergeCalls, 3, "empty page did not trigger a merge");
                checkLong(cursors.puts, 3, "empty page did not rewrite cursor");
                equal(repeat.cursor, SyncCursor.fromEvent(e5), "repeat cursor unchanged");
                check(repeat.reachedEnd, "repeat reached end");
                equal(ids(eventsOf(dest, "g1")), "e1,e2,e3,e4,e5",
                        "repeat pull did not duplicate events");

                // 模拟游标丢失后从 initial 重拉：重复事件必须由幂等 merge 吃掉。
                cursors.clear();
                ReplicaSyncCoordinator.PullSummary replay =
                        coordinator.pullFrom(client, "g1", 2, 10);
                checkLong(replay.pages, 4, "replay pages");
                checkLong(replay.fetched, 5, "replay fetched all");
                checkLong(replay.added, 0, "replay added none");
                checkLong(replay.duplicate, 5, "replay all duplicates");
                equal(ids(eventsOf(dest, "g1")), "e1,e2,e3,e4,e5",
                        "replay kept single copy");
                checkLong(cursors.puts, 6, "replay persisted advanced pages again");
                equal(cursors.get("source-a", "g1"), SyncCursor.fromEvent(e5),
                        "replay final cursor");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void maxPagesResume() throws Exception {
        EventLog source = new EventLog();
        source.addAll(Arrays.asList(
                ev("m1", "g1", "alice", 1, 1, "1"),
                ev("m2", "g1", "alice", 2, 2, "2"),
                ev("m3", "g1", "bob", 1, 2, "3"),
                ev("m4", "g1", "carol", 1, 3, "4"),
                ev("m5", "g1", "alice", 3, 4, "5")));
        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        ReplicaSyncCoordinator coordinator =
                new ReplicaSyncCoordinator(dest, cursors, "source-m");
        ServerHarness harness = ServerHarness.start(new EventLogReplicaStore(source),
                2000, 64);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                ReplicaSyncCoordinator.PullSummary limited =
                        coordinator.pullFrom(client, "g1", 2, 2);
                checkLong(limited.pages, 2, "maxPages limits pages");
                checkLong(limited.fetched, 4, "maxPages fetches 4");
                checkLong(limited.added, 4, "maxPages adds 4");
                check(!limited.reachedEnd, "maxPages stop before empty page");
                equal(limited.cursor, SyncCursor.fromEvent(
                        ev("m4", "g1", "carol", 1, 3, "4")), "cursor after maxPages");
                equal(cursors.get("source-m", "g1"), limited.cursor,
                        "maxPages cursor persisted");
                equal(ids(eventsOf(dest, "g1")), "m1,m2,m3,m4", "destination partial set");

                ReplicaSyncCoordinator.PullSummary resumed =
                        coordinator.pullFrom(client, "g1", 2, 10);
                checkLong(resumed.pages, 2, "resume sees m5 + empty page");
                checkLong(resumed.fetched, 1, "resume fetches remaining one");
                checkLong(resumed.added, 1, "resume adds one");
                check(resumed.reachedEnd, "resume reaches end");
                equal(resumed.cursor, SyncCursor.fromEvent(
                        ev("m5", "g1", "alice", 3, 4, "5")), "resume final cursor");
                equal(ids(eventsOf(dest, "g1")), "m1,m2,m3,m4,m5",
                        "resume completes without gaps");
                checkLong(cursors.puts, 3, "cursor written for m2,m4,m5");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void networkFailureKeepsCommittedCursor() throws Exception {
        EventLog source = new EventLog();
        source.addAll(Arrays.asList(
                ev("n1", "g1", "alice", 1, 1, "1"),
                ev("n2", "g1", "alice", 2, 2, "2"),
                ev("n3", "g1", "alice", 3, 3, "3")));
        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        ReplicaSyncCoordinator coordinator =
                new ReplicaSyncCoordinator(dest, cursors, "source-n");
        // 每个连接只允许 1 个请求：第二页请求得到 LIMIT_EXCEEDED 并断开。
        ServerHarness harness = ServerHarness.start(new EventLogReplicaStore(source),
                2000, 1);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                final ReplicaSyncClient live = client;
                SyncWireException error = expectThrows(SyncWireException.class,
                        () -> coordinator.pullFrom(live, "g1", 1, 5),
                        "second page network/protocol failure");
                checkLong(error.getStatus(), SyncWire.STATUS_LIMIT_EXCEEDED,
                        "failure status LIMIT_EXCEEDED");
                equal(ids(eventsOf(dest, "g1")), "n1",
                        "only committed page merged");
                checkLong(dest.mergeCalls, 1, "failed page never merged");
                equal(cursors.get("source-n", "g1"),
                        SyncCursor.fromEvent(ev("n1", "g1", "alice", 1, 1, "1")),
                        "cursor stays at last successful page");
                checkLong(cursors.puts, 1, "failed page cursor not persisted");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void invalidSignaturePageDoesNotAdvanceCursor() throws Exception {
        Identity alice = Identity.generate();
        Identity bob = Identity.generate();
        Event valid = signed(ev("v1", "g1", "alice", 1, 1, "one"), alice);
        Event bad = new Event("v2", "community-1", "g1", "alice", 2, 2,
                1700000000002L, Event.TYPE_MESSAGE, bytes("tampered"),
                "", new byte[64]);
        EventLog source = new EventLog();
        source.addAll(Arrays.asList(valid, bad,
                signed(ev("v3", "g1", "bob", 1, 3, "three"), bob)));

        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        Map<String, byte[]> keys = new HashMap<>();
        keys.put("g1/alice", alice.edPub);
        keys.put("g1/bob", bob.edPub);
        AuthorKeyProvider provider = (groupId, authorId) ->
                keys.get(groupId + "/" + authorId);
        ReplicaSyncCoordinator coordinator = new ReplicaSyncCoordinator(dest, cursors,
                "source-v", new Ed25519EventValidator(provider));
        ServerHarness harness = ServerHarness.start(new EventLogReplicaStore(source),
                2000, 64);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                final ReplicaSyncClient live = client;
                expectThrows(EventValidationException.class,
                        () -> coordinator.pullFrom(live, "g1", 1, 5),
                        "invalid signature fails pull");
                equal(ids(eventsOf(dest, "g1")), "v1",
                        "invalid page not merged; earlier valid page kept");
                checkLong(dest.mergeCalls, 1, "invalid page merge not called");
                equal(cursors.get("source-v", "g1"), SyncCursor.fromEvent(valid),
                        "cursor remains at last valid event");
                checkLong(cursors.puts, 1, "invalid page cursor not persisted");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void crossGroupPageRejectedWithoutCursorMove() throws Exception {
        final Event cross = ev("cross-1", "g2", "zoe", 1, 1, "wrong-group");
        ReplicaEventStore maliciousSource = new ReplicaEventStore() {
            @Override
            public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
                return Arrays.asList(cross);
            }

            @Override
            public MergeResult merge(String sourceId, String groupId, List<Event> page,
                                     long now) {
                throw new UnsupportedOperationException("server store is read-only");
            }
        };
        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        ReplicaSyncCoordinator coordinator =
                new ReplicaSyncCoordinator(dest, cursors, "source-x");
        ServerHarness harness = ServerHarness.start(maliciousSource, 2000, 16);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                final ReplicaSyncClient live = client;
                SyncWireException error = expectThrows(SyncWireException.class,
                        () -> coordinator.pullFrom(live, "g1", 5, 2),
                        "server rejects cross-group page");
                checkLong(error.getStatus(), SyncWire.STATUS_INTERNAL_ERROR,
                        "cross-group page becomes INTERNAL_ERROR");
                check(eventsOf(dest, "g1").isEmpty(), "no cross-group event stored");
                check(eventsOf(dest, "g2").isEmpty(), "no other-group event stored");
                check(cursors.get("source-x", "g1") == null,
                        "no cursor persisted for rejected page");
                checkLong(cursors.puts, 0, "cursor puts zero after rejection");
                checkLong(dest.mergeCalls, 0, "dest merge not called");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void ed25519Validation() {
        Identity alice = Identity.generate();
        Event unsigned = ev("ed1", "g1", "alice", 1, 5, "hello");
        Event valid = signed(unsigned, alice);
        Map<String, byte[]> keys = new HashMap<>();
        keys.put("g1/alice", alice.edPub);
        AuthorKeyProvider provider = (groupId, authorId) ->
                keys.get(groupId + "/" + authorId);
        Ed25519EventValidator validator = new Ed25519EventValidator(provider);

        validator.validate("g1", valid);
        checks++;

        Event tampered = new Event(valid.id, valid.communityId, valid.groupId,
                valid.authorId, valid.authorSeq, valid.lamport, valid.timestamp,
                valid.type, bytes("evil"), valid.prevHash, valid.signature);
        expectThrows(EventValidationException.class,
                () -> validator.validate("g1", tampered),
                "tampered payload fails Ed25519");
        expectThrows(EventValidationException.class,
                () -> validator.validate("g1", unsigned),
                "missing signature fails Ed25519");
        Event shortSig = new Event(valid.id, valid.communityId, valid.groupId,
                valid.authorId, valid.authorSeq, valid.lamport, valid.timestamp,
                valid.type, valid.payload, valid.prevHash, new byte[63]);
        expectThrows(EventValidationException.class,
                () -> validator.validate("g1", shortSig),
                "non-64-byte signature fails");
        Event unknownAuthor = new Event("ed2", "community-1", "g1", "mallory",
                1, 6, 1700000000006L, Event.TYPE_MESSAGE, bytes("x"), "",
                valid.signature);
        expectThrows(EventValidationException.class,
                () -> validator.validate("g1", unknownAuthor),
                "unknown author key fails closed");
        expectThrows(EventValidationException.class,
                () -> validator.validate("g2", valid),
                "Ed25519 validator also rejects cross-group");
        expectThrows(IllegalArgumentException.class,
                () -> new Ed25519EventValidator(null), "null key provider");
    }

    static void constructorAndArgumentValidation() {
        MemoryCursorStore cursors = new MemoryCursorStore();
        CountingStore store = new CountingStore();
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncCoordinator(null, cursors, "s"),
                "null store");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncCoordinator(store, null, "s"),
                "null cursor store");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncCoordinator(store, cursors, " "),
                "blank sourceId");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncCoordinator(store, cursors, "s", null),
                "null validator");
        expectThrows(IllegalArgumentException.class,
                () -> cursors.put("s", "g1", SyncCursor.initial("g2"), 1L),
                "cursor store rejects group mismatch");
    }

    // ------------------------------------------------------------------ helpers

    static final class CountingStore implements ReplicaEventStore {
        final EventLog log = new EventLog();
        final EventLogReplicaStore delegate = new EventLogReplicaStore(log);
        int mergeCalls;

        @Override
        public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
            return delegate.eventsAfter(groupId, cursor, limit);
        }

        @Override
        public MergeResult merge(String sourceId, String groupId, List<Event> page,
                                 long now) {
            mergeCalls++;
            return delegate.merge(sourceId, groupId, page, now);
        }
    }

    static final class MemoryCursorStore implements SyncCursorStore {
        final Map<String, SyncCursor> data = new HashMap<>();
        final List<SyncCursor> history = new ArrayList<>();
        int gets;
        int puts;

        @Override
        public SyncCursor get(String sourceId, String groupId) {
            requireText(sourceId, "sourceId");
            requireText(groupId, "groupId");
            gets++;
            return data.get(key(sourceId, groupId));
        }

        @Override
        public void put(String sourceId, String groupId, SyncCursor cursor, long now) {
            requireText(sourceId, "sourceId");
            requireText(groupId, "groupId");
            if (cursor == null) throw new IllegalArgumentException("cursor");
            if (!groupId.equals(cursor.groupId)) {
                throw new IllegalArgumentException("cursor group mismatch");
            }
            puts++;
            history.add(cursor);
            data.put(key(sourceId, groupId), cursor);
        }

        void force(String sourceId, String groupId, SyncCursor cursor) {
            data.put(key(sourceId, groupId), cursor);
        }

        void clear() {
            data.clear();
        }

        private static String key(String sourceId, String groupId) {
            return sourceId + "\u0000" + groupId;
        }
    }

    static final class ServerHarness implements AutoCloseable {
        final ServerSocket listener;
        final ReplicaSyncServer server;
        final Thread thread;
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        private ServerHarness(ServerSocket listener, ReplicaSyncServer server) {
            this.listener = listener;
            this.server = server;
            this.thread = new Thread(() -> {
                try {
                    server.serveOne(listener);
                } catch (Throwable t) {
                    failure.set(t);
                }
            }, "sync-store-test-server");
            this.thread.setDaemon(true);
        }

        static ServerHarness start(ReplicaEventStore store, int soTimeoutMillis,
                                   int maxRequestsPerConnection) throws IOException {
            ServerSocket listener = new ServerSocket(0, 50,
                    InetAddress.getByName("127.0.0.1"));
            ReplicaSyncServer server = new ReplicaSyncServer(store, soTimeoutMillis,
                    maxRequestsPerConnection);
            ServerHarness harness = new ServerHarness(listener, server);
            harness.thread.start();
            return harness;
        }

        int port() {
            return listener.getLocalPort();
        }

        void awaitClean() throws InterruptedException {
            thread.join(5000);
            if (thread.isAlive()) {
                throw new AssertionError("server thread still alive");
            }
            Throwable t = failure.get();
            if (t != null) throw new AssertionError("server failed", t);
            checks++;
        }

        @Override
        public void close() {
            server.close();
            try {
                listener.close();
            } catch (IOException ignored) {
                // test cleanup
            }
            try {
                thread.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) thread.interrupt();
        }
    }

    static Event ev(String id, String group, String author, long seq, long lamport,
                    String payload) {
        return new Event(id, "community-1", group, author, seq, lamport,
                1700000000000L + lamport, Event.TYPE_MESSAGE, bytes(payload),
                "prev-" + id, new byte[0]);
    }

    static Event signed(Event event, Identity identity) {
        byte[] signature = Primitives.ed25519Sign(identity.edSeed,
                event.signingMaterial());
        return new Event(event.id, event.communityId, event.groupId, event.authorId,
                event.authorSeq, event.lamport, event.timestamp, event.type,
                event.payload, event.prevHash, signature);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }

    static List<Event> eventsOf(CountingStore store, String groupId) {
        return store.delegate.eventsAfter(groupId, SyncCursor.initial(groupId),
                SyncEvents.MAX_PAGE_SIZE);
    }

    static String ids(List<Event> events) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).id);
        }
        return sb.toString();
    }

    static String cursorIds(List<SyncCursor> cursors) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cursors.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(cursors.get(i).id);
        }
        return sb.toString();
    }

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

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    static <T extends Throwable> T expectThrows(Class<T> expected,
                                                ThrowingRunnable action,
                                                String label) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                checks++;
                return expected.cast(t);
            }
            throw new AssertionError("CHECK FAILED: " + label
                    + " wrong exception=" + t, t);
        }
        throw new AssertionError("CHECK FAILED: " + label + " did not throw");
    }

    /*
     * 编译/运行（Java 8 目标；纯 JVM 部分不依赖 Android）：
     *
     *   CP=sdk-dl/bcprov-jdk18on-1.78.1.jar
     *   rm -rf /tmp/burrow-syncstore-classes && mkdir -p /tmp/burrow-syncstore-classes
     *   javac --release 8 -encoding UTF-8 -cp "$CP" \
     *     -d /tmp/burrow-syncstore-classes \
     *     app/java/org/securechat/mobile/core/Event.java \
     *     app/java/org/securechat/mobile/core/EventOrdering.java \
     *     app/java/org/securechat/mobile/core/EventLog.java \
     *     app/java/org/securechat/mobile/core/sync/*.java \
     *     app/java/org/securechat/mobile/crypto/Primitives.java \
     *     app/java/org/securechat/mobile/crypto/Identity.java \
     *     app/java/org/securechat/mobile/core/syncnet/ReplicaEventStore.java \
     *     app/java/org/securechat/mobile/core/syncnet/EventLogReplicaStore.java \
     *     app/java/org/securechat/mobile/core/syncnet/ReplicaSyncClient.java \
     *     app/java/org/securechat/mobile/core/syncnet/ReplicaSyncServer.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncWire.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncWireException.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncCursorStore.java \
     *     app/java/org/securechat/mobile/core/syncnet/EventValidator.java \
     *     app/java/org/securechat/mobile/core/syncnet/EventValidationException.java \
     *     app/java/org/securechat/mobile/core/syncnet/StructuralEventValidator.java \
     *     app/java/org/securechat/mobile/core/syncnet/AuthorKeyProvider.java \
     *     app/java/org/securechat/mobile/core/syncnet/Ed25519EventValidator.java \
     *     app/java/org/securechat/mobile/core/syncnet/ReplicaSyncCoordinator.java \
     *     tests/SyncStoreTest.java
     *   java -cp "/tmp/burrow-syncstore-classes:$CP" SyncStoreTest
     *
     * Identity 依赖 org.json；若只编译本测试用到的构造/签名路径，需要把
     * sdk-dl/json-20240303.jar 也加入 CP（Identity.java 仍 import org.json）。
     */
}
