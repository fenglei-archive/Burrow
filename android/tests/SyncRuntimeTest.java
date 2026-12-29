import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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
import org.securechat.mobile.core.syncnet.ReplicaSyncCoordinator;
import org.securechat.mobile.core.syncnet.ReplicaSyncPeer;
import org.securechat.mobile.core.syncnet.StructuralEventValidator;
import org.securechat.mobile.core.syncnet.SyncCursorStore;
import org.securechat.mobile.core.syncnet.SyncListener;
import org.securechat.mobile.core.syncnet.SyncTransportException;
import org.securechat.mobile.core.syncnet.TransportSyncRuntime;
import org.securechat.mobile.core.transport.Endpoint;
import org.securechat.mobile.core.transport.Transport;
import org.securechat.mobile.crypto.Identity;
import org.securechat.mobile.crypto.Primitives;

/**
 * 纯 JVM 测试：TransportSyncRuntime + SyncListener + 本地 Socket 传输替身。
 *
 * <p>只绑定/连接 127.0.0.1，不使用外部网络，不依赖 Android 运行时。测试使用真实
 * ReplicaSyncServer 协议处理和 ReplicaSyncClient/ReplicaSyncCoordinator，覆盖分页、
 * 游标持久化、幂等重拉、端点优先级/过期/去重、失败回退、未知传输、超时/对端关闭
 * 的资源清理、监听器端口/线程生命周期、注入 Executor 的并发拉取，以及
 * Ed25519 验签失败页不回滚已提交游标也不合并失败页。</p>
 */
public final class SyncRuntimeTest {
    static final String LOOPBACK = "127.0.0.1";
    static final String LISTENER_THREAD_PREFIX = "replica-sync-listener-";

    static int checks = 0;

    public static void main(String[] args) throws Exception {
        listenerPullPaginationAndIdempotency();
        endpointPriorityExpiryAndFallback();
        unknownTransportAndAllEndpointsFail();
        timeoutAndConnectionCloseCleanup();
        listenerLifecyclePortReleaseAndThreads();
        concurrentPullsWithListenerExecutor();
        ed25519FailedPageDoesNotAdvance();
        multiGroupAndPeerCursors();
        constructorAndArgumentValidation();
        check(countThreads(LISTENER_THREAD_PREFIX) == 0,
                "no replica-sync-listener threads remain after tests");
        System.out.println("SYNC_RUNTIME_TEST_OK checks=" + checks);
    }

    // ------------------------------------------------------------------ tests

    static void listenerPullPaginationAndIdempotency() throws Exception {
        EventLog source = new EventLog();
        Event e1 = ev("e1", "g1", "alice", 1, 1, "one");
        Event e2 = ev("e2", "g1", "bob", 1, 2, "two");
        Event e3 = ev("e3", "g1", "carol", 1, 2, "three");
        Event e4 = ev("e4", "g1", "alice", 2, 3, "four");
        Event e5 = ev("e5", "g1", "bob", 2, 3, "five");
        Event other = ev("x1", "g2", "zoe", 1, 2, "other-group");
        source.addAll(Arrays.asList(e5, e3, other, e1, e4, e2));

        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        LocalSocketTransport transport = new LocalSocketTransport("local");
        Map<String, Transport> transports = new HashMap<>();
        transports.put("local", transport);
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                new StructuralEventValidator(), transports, 1000, 2000, 2, 8);
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null);
        int port = listener.start();
        ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-a", "g1",
                Collections.singletonList(endpoint("local", LOOPBACK, port, 10, 0L)));
        try {
            TransportSyncRuntime.PullOutcome first = runtime.pullFromPeer(peer, 2, 10);
            equal(first.endpoint.transportId, "local", "used local transport");
            checkLong(first.failedAttempts.size(), 0, "first pull no failed attempts");
            ReplicaSyncCoordinator.PullSummary summary = first.summary;
            equal(summary.sourceId, "peer-a", "summary sourceId");
            equal(summary.groupId, "g1", "summary groupId");
            checkLong(summary.pages, 4, "pages include final empty page");
            checkLong(summary.fetched, 5, "fetched events");
            checkLong(summary.added, 5, "added events");
            checkLong(summary.duplicate, 0, "no duplicates on first pull");
            equal(summary.cursor, SyncCursor.fromEvent(e5), "final cursor e5");
            check(summary.reachedEnd, "first pull reached end");
            equal(ids(eventsOf(dest, "g1")), "e1,e2,e3,e4,e5",
                    "destination has only g1 in order");
            check(eventsOf(dest, "g2").isEmpty(), "destination did not merge g2");
            equal(cursors.get("peer-a", "g1"), SyncCursor.fromEvent(e5),
                    "cursor persisted per source/group");
            checkLong(cursors.puts, 3, "cursor persisted once per advanced page");
            equal(cursorIds(cursors.history), "e2,e4,e5", "cursor progression");
            checkLong(dest.mergeCalls, 3, "merge called once per non-empty page");
            check(allSocketsClosed(transport), "first pull closed all sockets");

            TransportSyncRuntime.PullOutcome repeat = runtime.pullFromPeer(peer, 2, 10);
            checkLong(repeat.summary.pages, 1, "repeat pull one empty page");
            checkLong(repeat.summary.fetched, 0, "repeat fetched none");
            checkLong(repeat.summary.added, 0, "repeat added none");
            checkLong(repeat.summary.duplicate, 0, "repeat no duplicate merge");
            equal(repeat.summary.cursor, SyncCursor.fromEvent(e5),
                    "repeat cursor unchanged");
            check(repeat.summary.reachedEnd, "repeat reached end");
            checkLong(dest.mergeCalls, 3, "empty page did not trigger merge");
            checkLong(cursors.puts, 3, "empty page did not rewrite cursor");
            equal(ids(eventsOf(dest, "g1")), "e1,e2,e3,e4,e5",
                    "repeat pull kept single copy");
            check(allSocketsClosed(transport), "repeat pull closed all sockets");
        } finally {
            listener.close();
            transport.close();
        }
        check(!listener.isRunning(), "listener stopped after close");
    }

    static void endpointPriorityExpiryAndFallback() throws Exception {
        EventLog source = new EventLog();
        Event e1 = ev("p1", "g1", "alice", 1, 1, "priority");
        source.add(e1);

        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        LocalSocketTransport transport = new LocalSocketTransport("local");
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                "local", transport), 1000, 2000, 10, 8);
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null);
        int port = listener.start();
        Endpoint good = endpoint("local", LOOPBACK, port, 100, 0L);
        Endpoint duplicateLower = endpoint("local", LOOPBACK, port, 50, 0L);
        Endpoint failingHigh = endpoint("local", LOOPBACK, 1, 500, 0L);
        Endpoint expiredHighest = endpoint("local", LOOPBACK, 2, 2000,
                System.currentTimeMillis() - 1000L);
        transport.setFailEndpoint(failingHigh);
        ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-order", "g1",
                Arrays.asList(good, failingHigh, expiredHighest, duplicateLower));
        try {
            TransportSyncRuntime.PullOutcome outcome =
                    runtime.pullFromPeer(peer, 2, 5);
            equal(outcome.endpoint, good, "lower-priority live endpoint succeeded");
            checkLong(outcome.summary.added, 1, "fallback pull merged event");
            checkLong(outcome.failedAttempts.size(), 1, "one failed endpoint");
            equal(outcome.failedAttempts.get(0).endpoint, failingHigh,
                    "higher-priority endpoint tried first");
            equal(outcome.failedAttempts.get(0).phase, "dial", "failure phase dial");
            check(outcome.failedAttempts.get(0).transportFound,
                    "known transport reported for dial failure");
            List<Endpoint> dialed = transport.dialedSnapshot();
            checkLong(dialed.size(), 2, "only two unique live locations dialed");
            equal(dialed.get(0), failingHigh, "priority 500 dialed before priority 100");
            equal(dialed.get(1), good, "good endpoint dialed second");
            check(!dialed.contains(expiredHighest), "expired endpoint skipped");
            check(!dialed.contains(duplicateLower),
                    "duplicate lower-priority location skipped after dedupe");
            check(allSocketsClosed(transport), "fallback closed successful socket");
        } finally {
            listener.close();
            transport.close();
        }
    }

    static void unknownTransportAndAllEndpointsFail() throws Exception {
        EventLog source = new EventLog();
        source.add(ev("u1", "g1", "alice", 1, 1, "unknown"));
        LocalSocketTransport local = new LocalSocketTransport("local");
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null);
        int port = listener.start();
        Endpoint good = endpoint("local", LOOPBACK, port, 10, 0L);
        Endpoint missing = endpoint("missing", LOOPBACK, 1, 1000, 0L);
        try {
            // 未知传输作为高优先级端点失败后，回退到已知传输。
            CountingStore dest = new CountingStore();
            MemoryCursorStore cursors = new MemoryCursorStore();
            TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                    new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                    "local", local), 1000, 2000, 4, 8);
            ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-unknown", "g1",
                    Arrays.asList(good, missing));
            TransportSyncRuntime.PullOutcome outcome =
                    runtime.pullFromPeer(peer, 2, 4);
            equal(outcome.endpoint, good, "fallback after unknown transport");
            checkLong(outcome.failedAttempts.size(), 1, "one unknown transport attempt");
            SyncTransportException.Attempt attempt = outcome.failedAttempts.get(0);
            equal(attempt.endpoint, missing, "missing transport endpoint recorded");
            equal(attempt.phase, "transport", "unknown transport phase");
            check(!attempt.transportFound, "unknown transport not found");
            checkLong(outcome.summary.added, 1, "known transport merged event");

            // 所有端点失败：明确列出两次尝试且不写游标/事件。
            CountingStore failDest = new CountingStore();
            MemoryCursorStore failCursors = new MemoryCursorStore();
            Endpoint failLocal = endpoint("local", LOOPBACK, 1, 50, 0L);
            local.setFailEndpoint(failLocal);
            TransportSyncRuntime failRuntime = new TransportSyncRuntime(failDest, failCursors,
                    new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                    "local", local), 1000, 2000, 4, 8);
            ReplicaSyncPeer failingPeer = new ReplicaSyncPeer("peer-all-fail", "g1",
                    Arrays.asList(failLocal, missing));
            SyncTransportException error = expectThrows(SyncTransportException.class,
                    () -> failRuntime.pullFromPeer(failingPeer, 2, 4),
                    "all endpoints failing throws SyncTransportException");
            checkLong(error.getAttempts().size(), 2, "both endpoints attempted");
            equal(error.getAttempts().get(0).endpoint, missing,
                    "unknown high-priority endpoint first");
            equal(error.getAttempts().get(1).endpoint, failLocal,
                    "dial failure second");
            equal(error.getAttempts().get(1).phase, "dial", "dial failure phase");
            equal(error.getSourceId(), "peer-all-fail", "exception sourceId");
            equal(error.getGroupId(), "g1", "exception groupId");
            check(error.getMessage().contains("sync pull failed"),
                    "exception message explains pull failure");
            check(error.getMessage().contains("missing"),
                    "exception message names unknown transport endpoint");
            check(error.getCause() != null, "exception retains last cause");
            check(eventsOf(failDest, "g1").isEmpty(), "failed pull merged nothing");
            equal(failCursors.get("peer-all-fail", "g1"), null, "failed pull has no cursor");
            checkLong(failCursors.puts, 0, "failed pull wrote no cursor");
            checkLong(failDest.mergeCalls, 0, "failed pull never called merge");
            check(allSocketsClosed(local), "dial failure left no open socket");

            // 全部过期：不拨号，明确报告没有可用端点。
            Endpoint expired = endpoint("local", LOOPBACK, port, 100, 1L);
            ReplicaSyncPeer expiredPeer = new ReplicaSyncPeer("peer-expired", "g1",
                    Collections.singletonList(expired));
            int before = local.dialedSnapshot().size();
            SyncTransportException expiredError = expectThrows(SyncTransportException.class,
                    () -> failRuntime.pullFromPeer(expiredPeer, 2, 4),
                    "all expired throws SyncTransportException");
            checkLong(expiredError.getAttempts().size(), 0, "expired endpoints not attempted");
            check(expiredError.getMessage().contains("no usable endpoints"),
                    "expired-only message mentions no usable endpoints");
            checkLong(local.dialedSnapshot().size(), before,
                    "expired endpoint was never dialed");

            // canDial=false 的已知传输按端点失败处理。
            local.setFailEndpoint(null);
            LocalSocketTransport noDial = new LocalSocketTransport("nodial");
            noDial.setDialable(false);
            CountingStore noDialDest = new CountingStore();
            MemoryCursorStore noDialCursors = new MemoryCursorStore();
            TransportSyncRuntime noDialRuntime = new TransportSyncRuntime(noDialDest,
                    noDialCursors, new StructuralEventValidator(),
                    Collections.<String, Transport>singletonMap("nodial", noDial),
                    1000, 2000, 4, 8);
            ReplicaSyncPeer noDialPeer = new ReplicaSyncPeer("peer-nodial", "g1",
                    Collections.singletonList(endpoint("nodial", LOOPBACK, port, 10, 0L)));
            SyncTransportException noDialError = expectThrows(SyncTransportException.class,
                    () -> noDialRuntime.pullFromPeer(noDialPeer, 2, 4),
                    "non-dialable transport throws");
            checkLong(noDialError.getAttempts().size(), 1, "non-dialable one attempt");
            equal(noDialError.getAttempts().get(0).phase, "transport",
                    "non-dialable phase transport");
            check(noDialError.getAttempts().get(0).transportFound,
                    "non-dialable transport was found");
            check(noDialError.getMessage().contains("cannot dial"),
                    "non-dialable message");
            checkLong(noDial.dialedSnapshot().size(), 0,
                    "non-dialable transport never dialed");
            check(eventsOf(noDialDest, "g1").isEmpty(), "non-dialable merged nothing");
            noDial.close();
        } finally {
            local.close();
            listener.close();
        }
    }

    static void timeoutAndConnectionCloseCleanup() throws Exception {
        EventLog source = new EventLog();
        source.add(ev("t1", "g1", "alice", 1, 1, "timeout"));
        LocalSocketTransport transport = new LocalSocketTransport("local");
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null);
        int goodPort = listener.start();
        SilentServer silent = new SilentServer();
        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                "local", transport), 1000, 150, 4, 8);
        try {
            Endpoint silentEndpoint = endpoint("local", LOOPBACK, silent.port(), 1000, 0L);
            Endpoint goodEndpoint = endpoint("local", LOOPBACK, goodPort, 10, 0L);
            ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-timeout", "g1",
                    Arrays.asList(goodEndpoint, silentEndpoint));
            TransportSyncRuntime.PullOutcome outcome =
                    runtime.pullFromPeer(peer, 2, 4);
            equal(outcome.endpoint, goodEndpoint, "timed out endpoint falls back");
            checkLong(outcome.summary.added, 1, "fallback after timeout merged event");
            checkLong(outcome.failedAttempts.size(), 1, "one timeout attempt");
            SyncTransportException.Attempt timeout = outcome.failedAttempts.get(0);
            equal(timeout.endpoint, silentEndpoint, "timeout endpoint recorded");
            equal(timeout.phase, "pull", "timeout is a pull-phase failure");
            check(timeout.cause instanceof SocketTimeoutException,
                    "timeout cause is SocketTimeoutException");
            List<Socket> sockets = transport.socketSnapshot();
            checkLong(sockets.size(), 2, "both dialed sockets recorded");
            check(allSocketsClosed(transport), "runtime closed timed out and good sockets");
            Socket accepted = silent.awaitAccepted();
            awaitRemoteEof(accepted);
        } finally {
            silent.close();
            listener.close();
        }

        // 对端 accept 后立即关闭：拉取失败、socket 仍由 runtime 清理。
        ClosingServer closing = new ClosingServer();
        LocalSocketTransport closingTransport = new LocalSocketTransport("local");
        CountingStore closeDest = new CountingStore();
        MemoryCursorStore closeCursors = new MemoryCursorStore();
        TransportSyncRuntime closingRuntime = new TransportSyncRuntime(closeDest, closeCursors,
                new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                "local", closingTransport), 1000, 1000, 4, 8);
        Endpoint closingEndpoint = endpoint("local", LOOPBACK, closing.port(), 10, 0L);
        ReplicaSyncPeer closingPeer = new ReplicaSyncPeer("peer-closed", "g1",
                Collections.singletonList(closingEndpoint));
        try {
            SyncTransportException error = expectThrows(SyncTransportException.class,
                    () -> closingRuntime.pullFromPeer(closingPeer, 2, 4),
                    "immediately closed peer fails pull");
            checkLong(error.getAttempts().size(), 1, "closed peer one attempt");
            equal(error.getAttempts().get(0).phase, "pull", "closed peer phase pull");
            check(error.getAttempts().get(0).cause instanceof IOException,
                    "closed peer cause is IOException");
            check(allSocketsClosed(closingTransport),
                    "closed peer left no open client socket");
            check(eventsOf(closeDest, "g1").isEmpty(), "closed peer merged nothing");
            check(closeCursors.get("peer-closed", "g1") == null,
                    "closed peer wrote no cursor");
            closing.awaitHandled();
        } finally {
            closing.close();
            closingTransport.close();
        }
        checkLong(countThreads("sync-runtime-silent-"), 0, "silent server thread stopped");
        checkLong(countThreads("sync-runtime-closing-"), 0, "closing server thread stopped");
    }

    static void listenerLifecyclePortReleaseAndThreads() throws Exception {
        EventLogReplicaStore store = new EventLogReplicaStore(new EventLog());
        int port = freeLoopbackPort();
        SyncListener listener = new SyncListener(store, port, 2000, 16, null);
        String threadName = LISTENER_THREAD_PREFIX + port;
        try {
            checkLong(listener.start(), port, "configured port bound");
            check(listener.isRunning(), "listener running after start");
            checkLong(listener.port(), port, "port() reports bound port");
            checkLong(listener.start(), port, "repeat start returns same port");
            check(awaitThreadPresent(threadName, 1000), "accept thread started");
            checkLong(countThreads(LISTENER_THREAD_PREFIX), 1,
                    "repeat start did not create a second accept thread; live="
                            + threadNames(LISTENER_THREAD_PREFIX));

            listener.stop();
            check(!listener.isRunning(), "listener stopped");
            checkLong(listener.port(), -1, "port() is -1 after stop");
            check(awaitThreadGone(threadName, 2000), "accept thread exited after stop");
            assertPortReusable(port);
            assertConnectFails(port);

            checkLong(listener.start(), port, "restart binds same configured port");
            check(listener.isRunning(), "listener running after restart");
            check(awaitThreadPresent(threadName, 1000), "accept thread restarted");
            checkLong(countThreads(LISTENER_THREAD_PREFIX), 1,
                    "restart has exactly one accept thread");

            // 一个不发请求的阻塞连接也必须被 close() 迅速关闭并释放线程/端口。
            Socket probe = new Socket();
            try {
                probe.connect(new InetSocketAddress(InetAddress.getByName(LOOPBACK), port), 1000);
                Thread.sleep(100L);
                long start = System.nanoTime();
                listener.close();
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                check(elapsedMillis < 3000L, "close returned promptly with idle client");
                check(!listener.isRunning(), "listener stopped after close");
                check(awaitThreadGone(threadName, 2000),
                        "accept thread exited after close with idle client");
                probe.setSoTimeout(1000);
                expectPeerClosed(probe);
            } finally {
                closeQuietly(probe);
            }
            assertPortReusable(port);
            expectThrows(IllegalStateException.class, () -> listener.start(),
                    "start after close is rejected");
            listener.close();
            listener.stop();
            checkLong(countThreads(LISTENER_THREAD_PREFIX), 0,
                    "no listener threads remain after lifecycle test");
        } finally {
            listener.close();
            closeQuietly(listener);
        }
    }

    static void concurrentPullsWithListenerExecutor() throws Exception {
        EventLog source = new EventLog();
        List<Event> events = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            events.add(ev("c" + i, "g1", i % 2 == 0 ? "alice" : "bob",
                    (i + 1) / 2, i, "event-" + i));
        }
        source.addAll(events);

        ThreadFactory factory = new ThreadFactory() {
            private int next;

            @Override
            public synchronized Thread newThread(Runnable r) {
                Thread t = new Thread(r, "sync-runtime-pool-" + (next++));
                t.setDaemon(true);
                return t;
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2, factory);
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, pool);
        int port = listener.start();
        LocalSocketTransport transport = new LocalSocketTransport("local");
        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                "local", transport), 1000, 2000, 2, 10);
        ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-concurrent", "g1",
                Collections.singletonList(endpoint("local", LOOPBACK, port, 10, 0L)));
        try {
            final CountDownLatch ready = new CountDownLatch(2);
            final CountDownLatch go = new CountDownLatch(1);
            final List<AtomicReference<TransportSyncRuntime.PullOutcome>> outcomes =
                    new ArrayList<>();
            final ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
            Thread[] workers = new Thread[2];
            for (int i = 0; i < 2; i++) {
                final int index = i;
                outcomes.add(new AtomicReference<TransportSyncRuntime.PullOutcome>());
                workers[i] = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        ready.countDown();
                        try {
                            go.await();
                            outcomes.get(index).set(runtime.pullFromPeer(peer, 2, 10));
                        } catch (Throwable t) {
                            errors.add(t);
                        }
                    }
                }, "sync-runtime-pull-" + i);
                workers[i].setDaemon(true);
                workers[i].start();
            }
            check(ready.await(3, TimeUnit.SECONDS), "both pull threads ready");
            go.countDown();
            for (Thread worker : workers) worker.join(5000L);
            for (Thread worker : workers) check(!worker.isAlive(), "pull thread finished");
            check(errors.isEmpty(), "concurrent pulls produced no errors: " + errors);

            long fetched = 0;
            long added = 0;
            long duplicate = 0;
            long pages = 0;
            for (AtomicReference<TransportSyncRuntime.PullOutcome> ref : outcomes) {
                TransportSyncRuntime.PullOutcome outcome = ref.get();
                check(outcome != null, "concurrent pull outcome present");
                fetched += outcome.summary.fetched;
                added += outcome.summary.added;
                duplicate += outcome.summary.duplicate;
                pages += outcome.summary.pages;
            }
            checkLong(fetched, 8, "concurrent pulls fetched each event once");
            checkLong(added, 8, "concurrent pulls added each event once");
            checkLong(duplicate, 0, "no duplicate merges under same-peer serialization");
            checkLong(pages, 6, "first pull 5 pages plus second pull 1 empty page");
            equal(ids(eventsOf(dest, "g1")), "c1,c2,c3,c4,c5,c6,c7,c8",
                    "all events present exactly once");
            equal(cursors.get("peer-concurrent", "g1"),
                    SyncCursor.fromEvent(events.get(events.size() - 1)),
                    "final cursor after serialized pulls");
            checkLong(cursors.puts, 4, "four successful pages wrote cursor");
            check(allSocketsClosed(transport), "concurrent pulls closed all sockets");

            listener.close();
            check(!pool.isShutdown(), "listener did not shut down injected executor");
            pool.shutdown();
            check(pool.awaitTermination(3, TimeUnit.SECONDS),
                    "injected executor terminates after caller shutdown");
            check(awaitThreadGone(LISTENER_THREAD_PREFIX + port, 2000),
                    "executor listener accept thread exited");
            assertPortReusable(port);
        } finally {
            listener.close();
            pool.shutdownNow();
            transport.close();
        }
    }

    static void ed25519FailedPageDoesNotAdvance() throws Exception {
        Identity alice = Identity.generate();
        Identity bob = Identity.generate();
        Event valid1 = signed(ev("v1", "g1", "alice", 1, 1, "one"), alice);
        Event bad = new Event("v2", "community-1", "g1", "alice", 2, 2,
                1700000000002L, Event.TYPE_MESSAGE, bytes("tampered"), "prev-v2",
                new byte[64]);
        Event valid3 = signed(ev("v3", "g1", "bob", 1, 3, "three"), bob);
        EventLog source = new EventLog();
        source.addAll(Arrays.asList(valid1, bad, valid3));

        Map<String, byte[]> keys = new HashMap<>();
        keys.put("g1/alice", alice.edPub);
        keys.put("g1/bob", bob.edPub);
        AuthorKeyProvider provider = (groupId, authorId) -> keys.get(groupId + "/" + authorId);
        EventValidator validator = new Ed25519EventValidator(provider);

        LocalSocketTransport transport = new LocalSocketTransport("local");
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null);
        int port = listener.start();
        Endpoint endpoint = endpoint("local", LOOPBACK, port, 10, 0L);
        try {
            // 第一页有效并提交；第二页签名非法：不合并、不推进游标。
            CountingStore destA = new CountingStore();
            MemoryCursorStore cursorsA = new MemoryCursorStore();
            TransportSyncRuntime runtimeA = new TransportSyncRuntime(destA, cursorsA,
                    validator, Collections.<String, Transport>singletonMap(
                    "local", transport), 1000, 2000, 1, 5);
            ReplicaSyncPeer peerA = new ReplicaSyncPeer("peer-ed-a", "g1",
                    Collections.singletonList(endpoint));
            TransportSyncRuntime.PullOutcome first = runtimeA.pullFromPeer(peerA, 1, 1);
            checkLong(first.summary.added, 1, "valid first page merged");
            equal(ids(eventsOf(destA, "g1")), "v1", "only first valid event present");
            equal(cursorsA.get("peer-ed-a", "g1"), SyncCursor.fromEvent(valid1),
                    "cursor at first valid event");
            checkLong(cursorsA.puts, 1, "first page persisted cursor once");
            checkLong(destA.mergeCalls, 1, "first page merged once");
            expectThrows(EventValidationException.class,
                    () -> runtimeA.pullFromPeer(peerA, 1, 1),
                    "invalid signature page throws without fallback");
            equal(ids(eventsOf(destA, "g1")), "v1",
                    "invalid page was not merged; earlier page kept");
            equal(cursorsA.get("peer-ed-a", "g1"), SyncCursor.fromEvent(valid1),
                    "invalid page did not advance cursor");
            checkLong(cursorsA.puts, 1, "invalid page did not write cursor");
            checkLong(destA.mergeCalls, 1, "invalid page did not call merge");
            check(allSocketsClosed(transport), "Ed25519 failure closed socket");

            // 同一页混有有效和非法事件：整页校验失败，首次拉取什么都不写。
            CountingStore destB = new CountingStore();
            MemoryCursorStore cursorsB = new MemoryCursorStore();
            TransportSyncRuntime runtimeB = new TransportSyncRuntime(destB, cursorsB,
                    validator, Collections.<String, Transport>singletonMap(
                    "local", transport), 1000, 2000, 2, 1);
            ReplicaSyncPeer peerB = new ReplicaSyncPeer("peer-ed-b", "g1",
                    Collections.singletonList(endpoint));
            expectThrows(EventValidationException.class,
                    () -> runtimeB.pullFromPeer(peerB, 2, 1),
                    "mixed page with invalid signature fails whole page");
            check(eventsOf(destB, "g1").isEmpty(),
                    "mixed invalid page merged nothing");
            equal(cursorsB.get("peer-ed-b", "g1"), null,
                    "mixed invalid page wrote no cursor");
            checkLong(cursorsB.puts, 0, "mixed invalid page cursor puts zero");
            checkLong(destB.mergeCalls, 0, "mixed invalid page merge call zero");
            check(allSocketsClosed(transport), "mixed-page failure closed socket");
        } finally {
            listener.close();
            transport.close();
        }
    }

    static void multiGroupAndPeerCursors() throws Exception {
        EventLog source = new EventLog();
        Event a1 = ev("a1", "g1", "alice", 1, 1, "a1");
        Event a2 = ev("a2", "g1", "alice", 2, 2, "a2");
        Event b1 = ev("b1", "g2", "bob", 1, 1, "b1");
        Event b2 = ev("b2", "g2", "bob", 2, 2, "b2");
        source.addAll(Arrays.asList(a2, b2, a1, b1));

        LocalSocketTransport transport = new LocalSocketTransport("local");
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null);
        int port = listener.start();
        Endpoint endpoint = endpoint("local", LOOPBACK, port, 10, 0L);
        CountingStore dest = new CountingStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                new StructuralEventValidator(), Collections.<String, Transport>singletonMap(
                "local", transport), 1000, 2000, 1, 10);
        ReplicaSyncPeer peerG1 = new ReplicaSyncPeer("peer-one", "g1",
                Collections.singletonList(endpoint));
        ReplicaSyncPeer peerG2 = new ReplicaSyncPeer("peer-two", "g2",
                Collections.singletonList(endpoint));
        try {
            TransportSyncRuntime.PullOutcome out1 = runtime.pullFromPeer(peerG1, 1, 10);
            TransportSyncRuntime.PullOutcome out2 = runtime.pullFromPeer(peerG2, 1, 10);
            checkLong(out1.summary.added, 2, "g1 added two events");
            checkLong(out2.summary.added, 2, "g2 added two events");
            equal(ids(eventsOf(dest, "g1")), "a1,a2", "g1 events merged");
            equal(ids(eventsOf(dest, "g2")), "b1,b2", "g2 events merged");
            equal(cursors.get("peer-one", "g1"), SyncCursor.fromEvent(a2),
                    "peer-one g1 cursor");
            equal(cursors.get("peer-two", "g2"), SyncCursor.fromEvent(b2),
                    "peer-two g2 cursor");
            check(cursors.get("peer-one", "g2") == null
                            && cursors.get("peer-two", "g1") == null,
                    "cursors are isolated by source and group");
            checkLong(cursors.puts, 4, "two pages per group persisted");
            checkLong(dest.mergeCalls, 4, "merge per non-empty page across groups");

            runtime.pullFromPeer(peerG1, 1, 10);
            runtime.pullFromPeer(peerG2, 1, 10);
            checkLong(cursors.puts, 4, "repeat multi-group pulls did not rewrite cursors");
            equal(ids(eventsOf(dest, "g1")), "a1,a2", "g1 idempotent");
            equal(ids(eventsOf(dest, "g2")), "b1,b2", "g2 idempotent");
            check(allSocketsClosed(transport), "multi-group pulls closed sockets");
        } finally {
            listener.close();
            transport.close();
        }
    }

    static void constructorAndArgumentValidation() {
        EventLogReplicaStore store = new EventLogReplicaStore(new EventLog());
        MemoryCursorStore cursors = new MemoryCursorStore();
        EventValidator validator = new StructuralEventValidator();
        Endpoint endpoint = endpoint("local", LOOPBACK, 1, 10, 0L);

        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncPeer(null, "g1", Collections.singletonList(endpoint)),
                "peer null sourceId");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncPeer("s", " ", Collections.singletonList(endpoint)),
                "peer blank groupId");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncPeer("s", "g1", null),
                "peer null endpoints");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncPeer("s", "g1", Collections.<Endpoint>emptyList()),
                "peer empty endpoints");
        expectThrows(IllegalArgumentException.class,
                () -> new ReplicaSyncPeer("s", "g1", Arrays.asList(endpoint, null)),
                "peer null endpoint entry");
        ReplicaSyncPeer peer = new ReplicaSyncPeer("s", "g1",
                Collections.singletonList(endpoint));
        try {
            peer.endpoints.add(endpoint);
            throw new AssertionError("peer endpoints list must be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            checks++;
        }

        Map<String, Transport> transportMap =
                Collections.<String, Transport>singletonMap("local", new LocalSocketTransport("local"));
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(null, cursors, validator, transportMap),
                "runtime null store");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, null, validator, transportMap),
                "runtime null cursor store");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, null, transportMap),
                "runtime null validator");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, null),
                "runtime null transports");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, transportMap,
                        0, 2000, 2, 2),
                "runtime connect timeout zero");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, transportMap,
                        1000, 0, 2, 2),
                "runtime read timeout zero");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, transportMap,
                        1000, 2000, 0, 2),
                "runtime pageSize zero");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, transportMap,
                        1000, 2000, SyncEvents.MAX_PAGE_SIZE + 1, 2),
                "runtime pageSize above max");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, transportMap,
                        1000, 2000, 2, 0),
                "runtime maxPages zero");
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, transportMap,
                        1000, 2000, 2, ReplicaSyncCoordinator.MAX_PAGES + 1),
                "runtime maxPages above max");
        Map<String, Transport> nullValue = new HashMap<>();
        nullValue.put("local", null);
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, nullValue),
                "runtime null transport value");
        Map<String, Transport> duplicateKeys = new HashMap<>();
        duplicateKeys.put("local", new LocalSocketTransport("local"));
        duplicateKeys.put(" local ", new LocalSocketTransport("local"));
        expectThrows(IllegalArgumentException.class,
                () -> new TransportSyncRuntime(store, cursors, validator, duplicateKeys),
                "runtime duplicate trimmed transportId");

        LocalSocketTransport transport = new LocalSocketTransport("local");
        TransportSyncRuntime runtime = new TransportSyncRuntime(store, cursors, validator,
                Collections.<String, Transport>singletonMap("local", transport),
                1000, 2000, 2, 2);
        expectThrows(IllegalArgumentException.class,
                () -> runtime.pullFromPeer(null, 2, 2),
                "pull null peer");
        expectThrows(IllegalArgumentException.class,
                () -> runtime.pullFromPeer(peer, 0, 2),
                "pull pageSize zero");
        expectThrows(IllegalArgumentException.class,
                () -> runtime.pullFromPeer(peer, SyncEvents.MAX_PAGE_SIZE + 1, 2),
                "pull pageSize above max");
        expectThrows(IllegalArgumentException.class,
                () -> runtime.pullFromPeer(peer, 2, 0),
                "pull maxPages zero");
        expectThrows(IllegalArgumentException.class,
                () -> runtime.pullFromPeer(peer, 2, ReplicaSyncCoordinator.MAX_PAGES + 1),
                "pull maxPages above max");
        checkLong(transport.dialedSnapshot().size(), 0,
                "local argument failures did not dial");
        transport.close();

        expectThrows(IllegalArgumentException.class,
                () -> new SyncListener(null),
                "listener null store");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncListener(store, -1),
                "listener negative port");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncListener(store, 65536),
                "listener port above max");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncListener(store, 0, 0, 16, null),
                "listener zero soTimeout");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncListener(store, 0, 2000, 0, null),
                "listener zero max requests");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncListener(store, 0, 2000,
                        org.securechat.mobile.core.syncnet.SyncWire
                                .MAX_REQUESTS_PER_CONNECTION + 1, null),
                "listener max requests above cap");
    }

    // ------------------------------------------------------------------ helpers

    static final class LocalSocketTransport implements Transport {
        private final String transportId;
        private volatile boolean dialable = true;
        private volatile Endpoint failEndpoint;
        private final List<Endpoint> dialed =
                Collections.synchronizedList(new ArrayList<Endpoint>());
        private final List<Socket> sockets =
                Collections.synchronizedList(new ArrayList<Socket>());
        private volatile boolean closed;

        LocalSocketTransport(String transportId) {
            this.transportId = transportId;
        }

        void setDialable(boolean dialable) {
            this.dialable = dialable;
        }

        void setFailEndpoint(Endpoint failEndpoint) {
            this.failEndpoint = failEndpoint;
        }

        List<Endpoint> dialedSnapshot() {
            synchronized (dialed) {
                return new ArrayList<>(dialed);
            }
        }

        List<Socket> socketSnapshot() {
            synchronized (sockets) {
                return new ArrayList<>(sockets);
            }
        }

        @Override
        public String transportId() {
            return transportId;
        }

        @Override
        public boolean canDial() {
            return dialable;
        }

        @Override
        public boolean canListen() {
            return false;
        }

        @Override
        public Socket dial(Endpoint endpoint, int timeoutMs) throws IOException {
            if (closed) throw new IOException("transport is closed");
            if (endpoint == null) throw new IllegalArgumentException("endpoint");
            if (!transportId.equals(endpoint.transportId)) {
                throw new IllegalArgumentException("transportId mismatch");
            }
            if (timeoutMs < 0) throw new IllegalArgumentException("timeoutMs must be >= 0");
            if (!dialable) throw new IOException("dial disabled");
            dialed.add(endpoint);
            Endpoint fail = failEndpoint;
            if (fail != null && fail.equals(endpoint)) {
                throw new IOException("injected dial failure for " + endpoint.port);
            }
            if (!LOOPBACK.equals(endpoint.address)) {
                throw new IOException("test transport only dials 127.0.0.1");
            }
            if (endpoint.port < 1 || endpoint.port > 65535) {
                throw new IOException("endpoint port must be 1..65535 for local test transport");
            }
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(endpoint.address, endpoint.port), timeoutMs);
                sockets.add(socket);
                return socket;
            } catch (IOException e) {
                closeQuietly(socket);
                throw e;
            } catch (RuntimeException e) {
                closeQuietly(socket);
                throw e;
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static final class CountingStore implements ReplicaEventStore {
        final EventLog log = new EventLog();
        final EventLogReplicaStore delegate = new EventLogReplicaStore(log);
        int mergeCalls;

        @Override
        public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
            return delegate.eventsAfter(groupId, cursor, limit);
        }

        @Override
        public synchronized MergeResult merge(String sourceId, String groupId,
                                              List<Event> page, long now) {
            mergeCalls++;
            return delegate.merge(sourceId, groupId, page, now);
        }
    }

    static final class MemoryCursorStore implements SyncCursorStore {
        final Map<String, SyncCursor> data = new HashMap<>();
        final List<SyncCursor> history = new ArrayList<>();
        int puts;

        @Override
        public synchronized SyncCursor get(String sourceId, String groupId) {
            requireText(sourceId, "sourceId");
            requireText(groupId, "groupId");
            return data.get(key(sourceId, groupId));
        }

        @Override
        public synchronized void put(String sourceId, String groupId, SyncCursor cursor,
                                     long now) {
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

        private static String key(String sourceId, String groupId) {
            return sourceId + '\u0000' + groupId;
        }
    }

    static final class SilentServer implements Closeable {
        final ServerSocket listener;
        final CountDownLatch acceptedLatch = new CountDownLatch(1);
        final AtomicReference<Socket> accepted = new AtomicReference<>();
        final Thread thread;

        SilentServer() throws IOException {
            listener = new ServerSocket(0, 50, InetAddress.getByName(LOOPBACK));
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Socket socket = listener.accept();
                        accepted.set(socket);
                        acceptedLatch.countDown();
                    } catch (IOException e) {
                        acceptedLatch.countDown();
                    }
                }
            }, "sync-runtime-silent-" + listener.getLocalPort());
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return listener.getLocalPort();
        }

        Socket awaitAccepted() throws InterruptedException {
            if (!acceptedLatch.await(3, TimeUnit.SECONDS)) {
                throw new AssertionError("silent server did not accept connection");
            }
            Socket socket = accepted.get();
            if (socket == null) throw new AssertionError("silent server accept failed");
            return socket;
        }

        @Override
        public void close() {
            Socket socket = accepted.get();
            if (socket != null) closeQuietly(socket);
            closeQuietly(listener);
            joinQuietly(thread, 1500L);
        }
    }

    static final class ClosingServer implements Closeable {
        final ServerSocket listener;
        final CountDownLatch handled = new CountDownLatch(1);
        final Thread thread;

        ClosingServer() throws IOException {
            listener = new ServerSocket(0, 50, InetAddress.getByName(LOOPBACK));
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Socket socket = listener.accept();
                        closeQuietly(socket);
                    } catch (IOException ignored) {
                        // test cleanup
                    } finally {
                        handled.countDown();
                    }
                }
            }, "sync-runtime-closing-" + listener.getLocalPort());
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return listener.getLocalPort();
        }

        void awaitHandled() throws InterruptedException {
            if (!handled.await(3, TimeUnit.SECONDS)) {
                throw new AssertionError("closing server did not handle connection");
            }
        }

        @Override
        public void close() {
            closeQuietly(listener);
            joinQuietly(thread, 1500L);
        }
    }

    static Endpoint endpoint(String transportId, String address, int port, int priority,
                             long expiresAt) {
        return new Endpoint(transportId, address, port, priority, expiresAt);
    }

    static Event ev(String id, String group, String author, long seq, long lamport,
                    String payload) {
        return new Event(id, "community-1", group, author, seq, lamport,
                1700000000000L + lamport, Event.TYPE_MESSAGE, bytes(payload),
                "prev-" + id, new byte[0]);
    }

    static Event signed(Event event, Identity identity) {
        byte[] signature = Primitives.ed25519Sign(identity.edSeed, event.signingMaterial());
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

    static boolean allSocketsClosed(LocalSocketTransport transport) {
        for (Socket socket : transport.socketSnapshot()) {
            if (!socket.isClosed()) return false;
        }
        return true;
    }

    static void awaitRemoteEof(Socket accepted) throws Exception {
        accepted.setSoTimeout(2000);
        InputStream in = accepted.getInputStream();
        byte[] buffer = new byte[512];
        while (in.read(buffer) >= 0) {
            // 消耗客户端可能已发送的请求字节，等待 FIN 到来。
        }
        checks++;
    }

    static void expectPeerClosed(Socket socket) throws Exception {
        try {
            int value = socket.getInputStream().read();
            check(value == -1, "idle client observed EOF after listener close");
        } catch (SocketException expectedReset) {
            checks++;
        } catch (SocketTimeoutException e) {
            throw new AssertionError(
                    "listener close did not close idle client socket", e);
        }
    }

    static int freeLoopbackPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 50,
                InetAddress.getByName(LOOPBACK))) {
            return probe.getLocalPort();
        }
    }

    static void assertPortReusable(int port) throws IOException {
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress(InetAddress.getByName(LOOPBACK), port));
            checkLong(probe.getLocalPort(), port, "released port can be rebound");
        }
    }

    static void assertConnectFails(int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getByName(LOOPBACK), port), 300);
            throw new AssertionError("closed listener port still accepts connections: " + port);
        } catch (IOException expected) {
            checks++;
        } finally {
            closeQuietly(socket);
        }
    }

    static int countThreads(String namePrefix) {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(namePrefix)) count++;
        }
        return count;
    }

    static List<String> threadNames(String namePrefix) {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(namePrefix)) {
                names.add(thread.getName());
            }
        }
        Collections.sort(names);
        return names;
    }

    static boolean awaitThreadPresent(String name, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.isAlive() && thread.getName().equals(name)) return true;
            }
            Thread.sleep(10L);
        }
        return false;
    }

    static boolean awaitThreadGone(String name, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            boolean alive = false;
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.isAlive() && thread.getName().equals(name)) {
                    alive = true;
                    break;
                }
            }
            if (!alive) return true;
            Thread.sleep(10L);
        }
        return false;
    }

    static void joinQuietly(Thread thread, long timeoutMillis) {
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // test cleanup
        }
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
     * 编译/运行（Java 8 目标，仅纯 JVM core/sync/syncnet/transport + 本测试）：
     *
     *   CP=sdk-dl/bcprov-jdk18on-1.78.1.jar:sdk-dl/json-20240303.jar
     *   rm -rf /tmp/burrow-sync-runtime-classes && mkdir -p /tmp/burrow-sync-runtime-classes
     *   javac --release 8 -encoding UTF-8 -cp "$CP" \
     *     -d /tmp/burrow-sync-runtime-classes \
     *     app/java/org/securechat/mobile/core/Event.java \
     *     app/java/org/securechat/mobile/core/EventOrdering.java \
     *     app/java/org/securechat/mobile/core/EventLog.java \
     *     app/java/org/securechat/mobile/core/sync/*.java \
     *     app/java/org/securechat/mobile/crypto/Primitives.java \
     *     app/java/org/securechat/mobile/crypto/Identity.java \
     *     app/java/org/securechat/mobile/crypto/ProtocolException.java \
     *     app/java/org/securechat/mobile/core/transport/Endpoint.java \
     *     app/java/org/securechat/mobile/core/transport/EndpointBook.java \
     *     app/java/org/securechat/mobile/core/transport/Transport.java \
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
     *     app/java/org/securechat/mobile/core/syncnet/ReplicaSyncPeer.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncTransportException.java \
     *     app/java/org/securechat/mobile/core/syncnet/TransportSyncRuntime.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncListener.java \
     *     tests/SyncRuntimeTest.java
     *   java -cp "/tmp/burrow-sync-runtime-classes:$CP" SyncRuntimeTest
     */
}
