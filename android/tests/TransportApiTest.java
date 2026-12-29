package org.securechat.mobile.core.transport;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 纯 JVM 测试：不依赖 Android，验证传输抽象与内存端点目录。 */
public final class TransportApiTest {
    static int checks = 0;

    static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static void expectIllegalArgument(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            checks++;
            return;
        }
        throw new AssertionError("CHECK FAILED (expected IllegalArgumentException): " + label);
    }

    static Endpoint endpoint(String transportId, String address, int port,
                             int priority, long expiresAt) {
        return new Endpoint(transportId, address, port, priority, expiresAt);
    }

    static String locations(List<Endpoint> endpoints) {
        StringBuilder out = new StringBuilder();
        for (Endpoint endpoint : endpoints) {
            if (out.length() > 0) out.append(',');
            out.append(endpoint.transportId).append('|')
                    .append(endpoint.address).append('|')
                    .append(endpoint.port);
        }
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        endpointValidationAndExpiry();
        transportContract();
        priorityAndExpirySelection();
        dedupeAndRemoval();
        fallbackOrdering();
        threadSafety();
        System.out.println("TRANSPORT_API_TEST_OK checks=" + checks);
    }

    static void endpointValidationAndExpiry() {
        byte[] signature = {7, 8, 9};
        Endpoint endpoint = new Endpoint(" tor ", " abc.onion ", 0, 7, 0, signature);
        check(endpoint.transportId.equals("tor"), "transportId is trimmed");
        check(endpoint.address.equals("abc.onion"), "address is trimmed");
        check(endpoint.port == 0, "port 0 is allowed for portless transports");
        check(endpoint.priority == 7, "priority stored");
        check(endpoint.expiresAt == 0L, "expiry 0 stored as never");
        check(endpoint.hasSignature(), "signature present");

        signature[0] = 1;
        check(endpoint.signature()[0] == 7, "constructor copies signature");
        byte[] read = endpoint.signature();
        read[0] = 2;
        check(endpoint.signature()[0] == 7, "signature getter returns a copy");

        Endpoint noSignature = new Endpoint("i2p", "peer.i2p", 443, 1, 500L);
        check(!noSignature.hasSignature(), "missing signature allowed");
        check(noSignature.signature().length == 0, "missing signature reads as empty");
        new Endpoint("tor", "max-port.onion", 65535, 0, 0);

        check(!endpoint.isExpired(0L), "non-expiring endpoint valid at epoch");
        check(!endpoint.isExpired(Long.MAX_VALUE), "non-expiring endpoint valid at max time");
        check(!noSignature.isExpired(499L), "valid before expiry boundary");
        check(noSignature.isExpired(500L), "expired at exact boundary");
        check(noSignature.isExpired(501L), "expired after boundary");

        Endpoint sameAll = new Endpoint("tor", "abc.onion", 0, 7, 0, new byte[]{7, 8, 9});
        check(endpoint.equals(sameAll), "value equality includes signature content");
        check(endpoint.hashCode() == sameAll.hashCode(), "equal endpoints share hashCode");
        check(endpoint.sameLocation(new Endpoint("tor", "abc.onion", 0, 99, 1234L)),
                "sameLocation ignores priority and expiry");
        check(!endpoint.sameLocation(new Endpoint("tor", "abc.onion", 1, 7, 0)),
                "sameLocation includes port");

        expectIllegalArgument(() -> new Endpoint(null, "a", 1, 0, 0), "null transportId");
        expectIllegalArgument(() -> new Endpoint("  ", "a", 1, 0, 0), "blank transportId");
        expectIllegalArgument(() -> new Endpoint("tor", null, 1, 0, 0), "null address");
        expectIllegalArgument(() -> new Endpoint("tor", "  ", 1, 0, 0), "blank address");
        expectIllegalArgument(() -> new Endpoint("tor", "a", -1, 0, 0), "negative port");
        expectIllegalArgument(() -> new Endpoint("tor", "a", 65536, 0, 0), "port above 65535");
        expectIllegalArgument(() -> new Endpoint("tor", "a", 1, 0, -1L), "negative expiresAt");
    }

    static void transportContract() throws IOException {
        StubTransport transport = new StubTransport("tor", true, false);
        check(transport.transportId().equals("tor"), "transport exposes type id");
        check(transport.canDial(), "transport can dial");
        check(!transport.canListen(), "transport can report no listen support");

        Endpoint target = endpoint("tor", "target.onion", 9001, 10, 0L);
        Socket socket = transport.dial(target, 2500);
        check(socket != null, "dial returns a Socket");
        check(target.equals(transport.lastEndpoint), "dial receives endpoint");
        check(transport.lastTimeoutMs == 2500, "dial receives timeout");
        socket.close();
        transport.close();
        check(transport.closed, "close releases transport resources");

        StubTransport noDial = new StubTransport("i2p", false, false);
        boolean failed = false;
        try {
            noDial.dial(target, 1);
        } catch (IOException expected) {
            failed = true;
        }
        check(failed, "dial failure is reported as IOException");
    }

    static void priorityAndExpirySelection() {
        EndpointBook book = new EndpointBook();
        book.add("device-1", endpoint("tor", "low", 9001, 10, 0L));
        book.add("device-1", endpoint("tor", "late", 9003, 20, 9000L));
        book.add("device-1", endpoint("i2p", "soon", 0, 20, 8000L));
        book.add("device-1", endpoint("tor", "never-b", 9004, 20, 0L));
        book.add("device-1", endpoint("i2p", "aaa", 0, 20, 0L));
        book.add("device-1", endpoint("i2p", "high", 0, 30, 0L));
        book.add("device-2", endpoint("tor", "other-owner", 9001, 99, 0L));

        List<Endpoint> ordered = book.fallbackOrder("device-1", 100L);
        check(locations(ordered).equals(
                        "i2p|high|0,i2p|aaa|0,tor|never-b|9004,tor|late|9003,i2p|soon|0,tor|low|9001"),
                "priority, later expiry (0=never), then deterministic fields");
        check(book.select("device-1", 100L).equals(ordered.get(0)), "select returns preferred");
        check(book.select("device-2", 100L).address.equals("other-owner"),
                "owners are isolated");
        check(book.size("device-1") == 6 && book.size("device-2") == 1,
                "per-owner sizes");

        boolean unmodifiable = false;
        try {
            ordered.add(endpoint("tor", "mutation", 1, 0, 0L));
        } catch (UnsupportedOperationException expected) {
            unmodifiable = true;
        }
        check(unmodifiable, "fallback list is an unmodifiable snapshot");

        EndpointBook expiryBook = new EndpointBook();
        expiryBook.add("d", endpoint("tor", "expired", 1, 100, 500L));
        expiryBook.add("d", endpoint("tor", "boundary", 2, 90, 1000L));
        expiryBook.add("d", endpoint("tor", "active", 3, 10, 1001L));
        expiryBook.add("d", endpoint("tor", "forever", 4, 5, 0L));
        expiryBook.add("other", endpoint("tor", "other-expired", 5, 100, 100L));

        check(expiryBook.select("d", 1000L).address.equals("active"),
                "expired high-priority endpoints are skipped");
        check(locations(expiryBook.fallbackOrder("d", 1000L)).equals("tor|active|3,tor|forever|4"),
                "valid endpoints only in fallback order");
        check(expiryBook.size("d") == 4, "selection does not mutate the book");
        check(expiryBook.pruneExpired("d", 1000L) == 2,
                "prune removes expired and boundary endpoints");
        check(expiryBook.size("d") == 2, "active and forever remain");
        check(expiryBook.pruneExpired("d", 1001L) == 1,
                "prune honors expiry boundary for active endpoint");
        check(expiryBook.size("d") == 1
                        && expiryBook.select("d", Long.MAX_VALUE).address.equals("forever"),
                "non-expiring endpoint survives pruning");
        check(expiryBook.pruneExpired("missing", 1000L) == 0, "prune missing owner");

        EndpointBook multi = new EndpointBook();
        multi.add("a", endpoint("tor", "a-expired", 1, 0, 10L));
        multi.add("a", endpoint("tor", "a-valid", 2, 0, 0L));
        multi.add("b", endpoint("i2p", "b-expired", 0, 0, 20L));
        multi.add("b", endpoint("i2p", "b-valid", 0, 0, 30L));
        check(multi.pruneExpired(20L) == 2, "global prune crosses owners");
        check(multi.size() == 2 && multi.size("a") == 1 && multi.size("b") == 1,
                "global prune keeps unexpired endpoints");
        check(multi.select("missing", 20L) == null, "missing owner has no selection");
    }

    static void dedupeAndRemoval() {
        EndpointBook book = new EndpointBook();
        Endpoint first = new Endpoint("tor", "abc.onion", 9001, 10, 1000L, new byte[]{1});
        check(book.add("device", first), "first add reports new location");
        check(!book.add("device",
                        new Endpoint("tor", "abc.onion", 9001, 50, 0L, new byte[]{2})),
                "same location is deduplicated and refreshed");
        check(book.size("device") == 1, "duplicate does not increase size");
        Endpoint refreshed = book.select("device", 500L);
        check(refreshed.priority == 50 && refreshed.expiresAt == 0L
                        && refreshed.signature()[0] == 2,
                "latest metadata wins on duplicate add");
        check(book.contains("device", first),
                "contains matches by location, not metadata");

        book.add("device", endpoint("i2p", "abc.onion", 9001, 50, 0L));
        book.add("device", endpoint("tor", "abc.onion", 9002, 50, 0L));
        check(book.size("device") == 3, "transportId and port are part of location key");
        book.add("other-device", endpoint("tor", "abc.onion", 9001, 1, 0L));
        check(book.size("device") == 3 && book.size("other-device") == 1,
                "same location is separate per owner");

        check(book.remove("device", new Endpoint("tor", "abc.onion", 9001, 999, 123L)),
                "remove matches location despite changed metadata");
        check(!book.contains("device", first), "removed endpoint is gone");
        check(!book.remove("device", first), "removing twice returns false");
        check(book.remove("device", "i2p", "abc.onion", 9001),
                "remove by location fields");
        check(book.size("device") == 1, "only tor port 9002 remains");

        int added = book.addAll("device", Arrays.asList(
                endpoint("i2p", "x.i2p", 0, 5, 0L),
                endpoint("i2p", "x.i2p", 0, 6, 0L),
                endpoint("tor", "y.onion", 9100, 60, 0L)));
        check(added == 2, "addAll counts only new locations");
        check(book.size("device") == 3, "addAll refreshes duplicates in place");
        check(book.select("device", 1L).priority == 60, "addAll stores refreshed metadata");

        check(book.clear("device") == 3, "clear owner returns removed count");
        check(book.size("device") == 0, "owner cleared");
        check(book.size("other-device") == 1, "clear owner leaves others");
        check(book.clear() == 1, "clear all returns removed count");
        check(book.size() == 0, "book cleared");

        expectIllegalArgument(() -> book.add("  ", first), "blank owner");
        expectIllegalArgument(() -> book.select(null, 0L), "null owner");
        expectIllegalArgument(() -> book.fallbackForTransport("device", "  ", 0L),
                "blank transport filter");
        expectIllegalArgument(() -> book.add("device", null), "null endpoint");
    }

    static void fallbackOrdering() {
        EndpointBook book = new EndpointBook();
        Endpoint primary = endpoint("tor", "primary", 9001, 50, 0L);
        Endpoint backupI2p = endpoint("i2p", "backup3", 0, 40, 0L);
        Endpoint backup1 = endpoint("i2p", "backup1", 0, 30, 0L);
        Endpoint backup2 = endpoint("tor", "backup2", 9002, 20, 0L);
        Endpoint expiredHigh = endpoint("tor", "expired-high", 9003, 80, 10L);
        book.add("peer", primary);
        book.add("peer", backupI2p);
        book.add("peer", backup1);
        book.add("peer", backup2);
        book.add("peer", expiredHigh);

        check(book.select("peer", 100L).equals(primary), "preferred endpoint selected");
        check(locations(book.fallbackOrder("peer", primary, 100L))
                        .equals("i2p|backup3|0,i2p|backup1|0,tor|backup2|9002"),
                "fallback excludes failed and expired, keeps priority order");
        Endpoint stalePrimary = endpoint("tor", "primary", 9001, 1, 999L);
        check(locations(book.fallbackOrder("peer", stalePrimary, 100L))
                        .equals("i2p|backup3|0,i2p|backup1|0,tor|backup2|9002"),
                "failed endpoint excluded by location even with stale metadata");
        Endpoint notStored = endpoint("tor", "unknown", 1, 60, 0L);
        check(book.fallbackOrder("peer", notStored, 100L).size() == 4,
                "unknown failed endpoint leaves all valid candidates");

        check(locations(book.fallbackForTransport("peer", "tor", 100L))
                        .equals("tor|primary|9001,tor|backup2|9002"),
                "transport filter keeps only matching type");
        check(locations(book.fallbackForTransport("peer", "tor", primary, 100L))
                        .equals("tor|backup2|9002"),
                "transport filter combines with failed exclusion");
        check(book.selectForTransport("peer", "i2p", 100L).address.equals("backup3"),
                "select for transport skips higher-priority tor");
        check(book.fallbackForTransport("peer", "i2p", backupI2p, 100L)
                        .get(0).address.equals("backup1"),
                "transport fallback advances after failed i2p endpoint");
        check(book.fallbackForTransport("peer", "unknown", 100L).isEmpty(),
                "unknown transport has no endpoints");

        Endpoint next = book.fallbackOrder("peer", book.select("peer", 100L), 100L).get(0);
        check(next.equals(backupI2p), "first fallback after primary failure");
        Endpoint nextTor = book.fallbackForTransport("peer", "tor", primary, 100L).get(0);
        check(nextTor.equals(backup2), "first tor fallback when tor transport is used");

        EndpointBook single = new EndpointBook();
        single.add("solo", primary);
        check(single.fallbackOrder("solo", primary, 100L).isEmpty(),
                "no fallback when only endpoint failed");
    }

    static void threadSafety() throws Exception {
        final EndpointBook book = new EndpointBook();
        final int threads = 8;
        final int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int thread = t;
            futures.add(pool.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            book.add("shared", endpoint("tor", "peer-" + thread + "-" + i,
                                    9000, thread * 100 + i, 0L));
                            if ((i & 15) == 0) {
                                Endpoint selected = book.select("shared", 1L);
                                if (selected == null) {
                                    throw new AssertionError("concurrent select returned null");
                                }
                                if (book.fallbackOrder("shared", 1L).isEmpty()) {
                                    throw new AssertionError("concurrent fallback snapshot empty");
                                }
                            }
                        }
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    }
                }
            }));
        }
        start.countDown();
        for (Future<?> future : futures) future.get(10, TimeUnit.SECONDS);
        pool.shutdown();
        check(pool.awaitTermination(5, TimeUnit.SECONDS), "executor terminated");
        if (failure.get() != null) {
            throw new AssertionError("concurrent operation failed", failure.get());
        }
        check(book.size("shared") == threads * perThread,
                "all concurrent unique endpoints retained");
        Endpoint best = book.select("shared", 1L);
        check(best != null && best.priority == (threads - 1) * 100 + perThread - 1,
                "highest priority selected after concurrent adds");
    }

    /** 测试用传输，不建立任何真实网络连接。 */
    private static final class StubTransport implements Transport {
        private final String id;
        private final boolean dialable;
        private final boolean listenable;
        Endpoint lastEndpoint;
        int lastTimeoutMs = -1;
        boolean closed;

        StubTransport(String id, boolean dialable, boolean listenable) {
            this.id = id;
            this.dialable = dialable;
            this.listenable = listenable;
        }

        @Override
        public String transportId() {
            return id;
        }

        @Override
        public boolean canDial() {
            return dialable;
        }

        @Override
        public boolean canListen() {
            return listenable;
        }

        @Override
        public Socket dial(Endpoint endpoint, int timeoutMs) throws IOException {
            if (!dialable) throw new IOException("dial disabled");
            lastEndpoint = endpoint;
            lastTimeoutMs = timeoutMs;
            return new Socket();
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
