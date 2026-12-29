package org.securechat.mobile.core.syncnet;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.securechat.mobile.core.sync.SyncEvents;
import org.securechat.mobile.core.transport.Endpoint;
import org.securechat.mobile.core.transport.EndpointBook;
import org.securechat.mobile.core.transport.Transport;

/**
 * 可独立运行的副本拉取运行时：按端点优先级选传输、拨号、运行
 * {@link ReplicaSyncCoordinator}，失败时回退到下一个端点。
 *
 * <p><b>端点选择：</b>每次拉取开始时复制 peer 的端点，过滤 {@code now >= expiresAt}
 * 的过期端点，按 {@link EndpointBook#PREFERRED_FIRST} 排序（优先级高在前；
 * 同优先级有效期晚在前；再按 transportId/address/port 保证确定性），并按
 * {@code (transportId, address, port)} 去重，保留排序后的第一条。`expiresAt == 0`
 * 永不过期。全部被过滤时抛出带 {@code no usable endpoints} 消息的
 * {@link SyncTransportException}。</p>
 *
 * <p><b>传输与回退：</b>按 endpoint.transportId 在构造时注入的映射中查找
 * {@link Transport}。未知传输、{@code canDial() == false}、transportId 不一致、
 * 拨号异常/空 socket、连接后读写超时、EOF、协议错误都会被记录为一次失败尝试，
 * 然后继续下一个候选端点；所有候选都失败时抛出 {@link SyncTransportException}，
 * 其中按顺序包含每次尝试的阶段和原因。成功的页由
 * {@link ReplicaSyncCoordinator} 校验、合并并逐页持久化游标，本类不改变该语义；
 * 回退到下一个端点时，协调器从上次已提交的游标继续。参数错误、本地游标群归属
 * 错误（{@link IllegalArgumentException}）和验签/结构校验失败
 * （{@link EventValidationException}）不会触发回退，原样抛出。</p>
 *
 * <p><b>可选握手认证：</b>构造时传入非 null 的 {@link SyncGroupKeyProvider} 后，
 * 每次拨号得到 socket 并设置读超时后，先用 {@code peer.groupId} 向 provider 查
 * 32 字节群密钥，再在同一原始流上执行
 * {@link SyncAuthHandshake#authenticateClient(Socket, String, byte[], int)}，通过后
 * 才构造 {@link ReplicaSyncClient} 并运行现有 SyncWire/协调器流程。密钥缺失、
 * 错误密钥、对端拒绝、握手超时或格式错误会记录为 phase={@code auth} 的失败尝试
 * 并回退到下一个端点；所有端点失败仍抛 {@link SyncTransportException}。
 * 握手成功不会跳过现有的结构校验和 Ed25519 验签（validator 照常工作）。
 * 未配置 provider（含所有旧构造方式）时完全保持旧的未认证行为。</p>
 *
 * <p><b>资源：</b>每个尝试得到的 socket 都由本类拥有并在该次尝试结束（成功、
 * 失败或异常）时关闭；即使客户端构造或协调器抛异常也在 finally 中关闭。
 * 本类自身不创建线程、不监听端口。注入的 Transport 和它们的资源由调用方
 * 管理，本类不调用 {@link Transport#close()}。</p>
 *
 * <p><b>并发：</b>同一 {@code (sourceId, groupId)} 的拉取用固定 64 个分段锁之一
 * 串行化，避免同一来源游标被并发覆盖；不同来源/群可能共享分段而短暂串行。
 * 事件存储、游标存储和校验器仍应支持并发访问；不同来源/群的拉取可以并行。
 * {@link ReplicaSyncCoordinator} 本身每次拉取新建，不跨调用共享。</p>
 */
public final class TransportSyncRuntime {
    /** {@link #pullFromPeer(ReplicaSyncPeer)} 的默认每页条数。 */
    public static final int DEFAULT_PAGE_SIZE = 64;
    /** {@link #pullFromPeer(ReplicaSyncPeer)} 的默认最大页数。 */
    public static final int DEFAULT_MAX_PAGES = 8;

    private static final int LOCK_STRIPES = 64;

    private final ReplicaEventStore store;
    private final SyncCursorStore cursorStore;
    private final EventValidator validator;
    private final Map<String, Transport> transports;
    private final int connectTimeoutMillis;
    private final int readTimeoutMillis;
    private final int defaultPageSize;
    private final int defaultMaxPages;
    private final SyncGroupKeyProvider groupKeyProvider;
    private final Object[] pullLocks = new Object[LOCK_STRIPES];

    /** 使用默认超时（10s）、默认页大小（64）和默认最大页数（8）。 */
    public TransportSyncRuntime(ReplicaEventStore store, SyncCursorStore cursorStore,
                                EventValidator validator,
                                Map<String, Transport> transports) {
        this(store, cursorStore, validator, transports,
                ReplicaSyncClient.DEFAULT_CONNECT_TIMEOUT_MILLIS,
                ReplicaSyncClient.DEFAULT_SO_TIMEOUT_MILLIS,
                DEFAULT_PAGE_SIZE, DEFAULT_MAX_PAGES);
    }

    /**
     * 使用默认超时（10s）、默认页大小（64）和默认最大页数（8），并按
     * {@code peer.groupId} 启用群密钥握手认证。
     */
    public TransportSyncRuntime(ReplicaEventStore store, SyncCursorStore cursorStore,
                                EventValidator validator,
                                Map<String, Transport> transports,
                                SyncGroupKeyProvider groupKeyProvider) {
        this(store, cursorStore, validator, transports,
                ReplicaSyncClient.DEFAULT_CONNECT_TIMEOUT_MILLIS,
                ReplicaSyncClient.DEFAULT_SO_TIMEOUT_MILLIS,
                DEFAULT_PAGE_SIZE, DEFAULT_MAX_PAGES, groupKeyProvider);
    }

    /**
     * 未认证模式（旧行为）：等价于传入 groupKeyProvider == null 的完整构造。
     *
     * @param connectTimeoutMillis 传给 {@link Transport#dial} 的连接超时，>= 1
     * @param readTimeoutMillis    建立连接后设置在 socket 上的 SO_TIMEOUT，>= 1
     * @param defaultPageSize      单页条数，1..{@link SyncEvents#MAX_PAGE_SIZE}
     * @param defaultMaxPages      单次拉取最大页数，1..{@link ReplicaSyncCoordinator#MAX_PAGES}
     */
    public TransportSyncRuntime(ReplicaEventStore store, SyncCursorStore cursorStore,
                                EventValidator validator,
                                Map<String, Transport> transports,
                                int connectTimeoutMillis, int readTimeoutMillis,
                                int defaultPageSize, int defaultMaxPages) {
        this(store, cursorStore, validator, transports, connectTimeoutMillis,
                readTimeoutMillis, defaultPageSize, defaultMaxPages, null);
    }

    /**
     * @param connectTimeoutMillis 传给 {@link Transport#dial} 的连接超时，>= 1
     * @param readTimeoutMillis    建立连接后设置在 socket 上的 SO_TIMEOUT，>= 1；
     *                             同时作为握手认证读取阶段的总期限
     * @param defaultPageSize      单页条数，1..{@link SyncEvents#MAX_PAGE_SIZE}
     * @param defaultMaxPages      单次拉取最大页数，1..{@link ReplicaSyncCoordinator#MAX_PAGES}
     * @param groupKeyProvider     可选的群密钥提供者；null 表示不认证（旧行为）
     */
    public TransportSyncRuntime(ReplicaEventStore store, SyncCursorStore cursorStore,
                                EventValidator validator,
                                Map<String, Transport> transports,
                                int connectTimeoutMillis, int readTimeoutMillis,
                                int defaultPageSize, int defaultMaxPages,
                                SyncGroupKeyProvider groupKeyProvider) {
        if (store == null) throw new IllegalArgumentException("store");
        if (cursorStore == null) throw new IllegalArgumentException("cursorStore");
        if (validator == null) throw new IllegalArgumentException("validator");
        if (transports == null) throw new IllegalArgumentException("transports");
        if (connectTimeoutMillis < 1) {
            throw new IllegalArgumentException("connectTimeoutMillis must be >= 1");
        }
        if (readTimeoutMillis < 1) {
            throw new IllegalArgumentException("readTimeoutMillis must be >= 1");
        }
        requirePageSize(defaultPageSize);
        requireMaxPages(defaultMaxPages);

        Map<String, Transport> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Transport> entry : transports.entrySet()) {
            if (entry.getKey() == null || entry.getKey().trim().isEmpty()) {
                throw new IllegalArgumentException("transportId is required");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException(
                        "transport is required for " + entry.getKey().trim());
            }
            String key = entry.getKey().trim();
            if (copy.put(key, entry.getValue()) != null) {
                throw new IllegalArgumentException(
                        "duplicate transportId after trimming: " + key);
            }
        }

        this.store = store;
        this.cursorStore = cursorStore;
        this.validator = validator;
        this.transports = Collections.unmodifiableMap(copy);
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.readTimeoutMillis = readTimeoutMillis;
        this.defaultPageSize = defaultPageSize;
        this.defaultMaxPages = defaultMaxPages;
        this.groupKeyProvider = groupKeyProvider;
        for (int i = 0; i < pullLocks.length; i++) {
            pullLocks[i] = new Object();
        }
    }

    /** 使用构造时的默认 pageSize / maxPages 拉取。 */
    public PullOutcome pullFromPeer(ReplicaSyncPeer peer) throws IOException {
        return pullFromPeer(peer, defaultPageSize, defaultMaxPages);
    }

    /**
     * 从 peer 的候选端点依次尝试拉取，直到某个端点成功完成本次协调器调用。
     *
     * <p>每个端点使用独立的 socket 和 {@link ReplicaSyncClient}；成功时返回实际
     * 使用的端点、协调器汇总和此前失败尝试。若某端点拉取了部分页后失败，这些
     * 成功页及游标已由协调器提交，回退后的端点从该游标继续。</p>
     *
     * @throws IllegalArgumentException 本地参数非法、存储游标属于其他群
     * @throws EventValidationException 页内事件未通过 validator（不回退）
     * @throws SyncTransportException   所有候选端点均失败
     */
    public PullOutcome pullFromPeer(ReplicaSyncPeer peer, int pageSize, int maxPages)
            throws IOException {
        if (peer == null) throw new IllegalArgumentException("peer");
        requirePageSize(pageSize);
        requireMaxPages(maxPages);

        List<Endpoint> candidates =
                candidateEndpoints(peer.endpoints, System.currentTimeMillis());
        synchronized (lockFor(peer.sourceId, peer.groupId)) {
            List<SyncTransportException.Attempt> attempts = new ArrayList<>();
            Throwable lastCause = null;

            for (Endpoint endpoint : candidates) {
                Transport transport = transports.get(endpoint.transportId);
                if (transport == null) {
                    IOException error = new IOException(
                            "no Transport configured for transportId '"
                                    + endpoint.transportId + "'");
                    attempts.add(new SyncTransportException.Attempt(endpoint, "transport",
                            false, error.getMessage(), error));
                    lastCause = error;
                    continue;
                }

                boolean canDial;
                try {
                    canDial = transport.canDial();
                } catch (RuntimeException e) {
                    attempts.add(new SyncTransportException.Attempt(endpoint, "transport",
                            true, describe(e), e));
                    lastCause = e;
                    continue;
                }
                if (!canDial) {
                    IOException error = new IOException(
                            "transport '" + endpoint.transportId + "' cannot dial");
                    attempts.add(new SyncTransportException.Attempt(endpoint, "transport",
                            true, error.getMessage(), error));
                    lastCause = error;
                    continue;
                }

                String actualTransportId;
                try {
                    actualTransportId = transport.transportId();
                } catch (RuntimeException e) {
                    attempts.add(new SyncTransportException.Attempt(endpoint, "transport",
                            true, describe(e), e));
                    lastCause = e;
                    continue;
                }
                if (!endpoint.transportId.equals(actualTransportId)) {
                    IOException error = new IOException(
                            "transportId mismatch: endpoint requires '"
                                    + endpoint.transportId + "' but configured Transport reports '"
                                    + actualTransportId + "'");
                    attempts.add(new SyncTransportException.Attempt(endpoint, "transport",
                            true, error.getMessage(), error));
                    lastCause = error;
                    continue;
                }

                Socket socket = null;
                ReplicaSyncClient client = null;
                try {
                    try {
                        socket = transport.dial(endpoint, connectTimeoutMillis);
                        if (socket == null) {
                            throw new IOException("transport returned null socket");
                        }
                        if (socket.isClosed() || !socket.isConnected()) {
                            throw new IOException(
                                    "transport returned a closed or unconnected socket");
                        }
                        socket.setSoTimeout(readTimeoutMillis);
                    } catch (IOException e) {
                        attempts.add(new SyncTransportException.Attempt(endpoint, "dial",
                                true, describe(e), e));
                        lastCause = e;
                        continue;
                    } catch (RuntimeException e) {
                        attempts.add(new SyncTransportException.Attempt(endpoint, "dial",
                                true, describe(e), e));
                        lastCause = e;
                        continue;
                    }

                    if (groupKeyProvider != null) {
                        try {
                            byte[] groupKey = groupKeyProvider.getGroupKey(peer.groupId);
                            if (groupKey == null
                                    || groupKey.length != SyncAuthHandshake.GROUP_KEY_BYTES) {
                                throw new SyncAuthException(
                                        "missing or invalid group key for requested group");
                            }
                            SyncAuthHandshake.authenticateClient(
                                    socket, peer.groupId, groupKey, readTimeoutMillis);
                        } catch (IOException e) {
                            attempts.add(new SyncTransportException.Attempt(endpoint, "auth",
                                    true, describe(e), e));
                            lastCause = e;
                            continue;
                        } catch (RuntimeException e) {
                            attempts.add(new SyncTransportException.Attempt(endpoint, "auth",
                                    true, describe(e), e));
                            lastCause = e;
                            continue;
                        }
                    }

                    try {
                        // socket 由本类在 finally 中关闭；客户端不拥有它。
                        // 握手成功时 socket 仍打开，SyncWire 从握手后的流位置继续。
                        client = new ReplicaSyncClient(socket, false);
                    } catch (IOException e) {
                        attempts.add(new SyncTransportException.Attempt(endpoint, "dial",
                                true, describe(e), e));
                        lastCause = e;
                        continue;
                    } catch (RuntimeException e) {
                        attempts.add(new SyncTransportException.Attempt(endpoint, "dial",
                                true, describe(e), e));
                        lastCause = e;
                        continue;
                    }

                    ReplicaSyncCoordinator.PullSummary summary;
                    try {
                        ReplicaSyncCoordinator coordinator = new ReplicaSyncCoordinator(
                                store, cursorStore, peer.sourceId, validator);
                        summary = coordinator.pullFrom(client, peer.groupId, pageSize, maxPages);
                    } catch (EventValidationException e) {
                        throw e;
                    } catch (IllegalArgumentException e) {
                        throw e;
                    } catch (IOException e) {
                        attempts.add(new SyncTransportException.Attempt(endpoint, "pull",
                                true, describe(e), e));
                        lastCause = e;
                        continue;
                    } catch (IllegalStateException e) {
                        attempts.add(new SyncTransportException.Attempt(endpoint, "pull",
                                true, describe(e), e));
                        lastCause = e;
                        continue;
                    }

                    return new PullOutcome(endpoint, summary, attempts);
                } finally {
                    closeQuietly(client);
                    closeQuietly(socket);
                }
            }

            throw new SyncTransportException(peer.sourceId, peer.groupId, attempts, lastCause);
        }
    }

    private static List<Endpoint> candidateEndpoints(List<Endpoint> endpoints, long now) {
        List<Endpoint> ordered = new ArrayList<>(endpoints.size());
        for (Endpoint endpoint : endpoints) {
            if (!endpoint.isExpired(now)) ordered.add(endpoint);
        }
        Collections.sort(ordered, EndpointBook.PREFERRED_FIRST);

        List<Endpoint> unique = new ArrayList<>(ordered.size());
        Set<String> locations = new HashSet<>();
        for (Endpoint endpoint : ordered) {
            String key = endpoint.transportId + '\u0000' + endpoint.address
                    + '\u0000' + endpoint.port;
            if (locations.add(key)) unique.add(endpoint);
        }
        return unique;
    }

    private Object lockFor(String sourceId, String groupId) {
        int hash = (sourceId + '\u0000' + groupId).hashCode();
        hash ^= (hash >>> 16);
        return pullLocks[hash & (pullLocks.length - 1)];
    }

    private static void requirePageSize(int pageSize) {
        if (pageSize < 1 || pageSize > SyncEvents.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("pageSize must be 1.."
                    + SyncEvents.MAX_PAGE_SIZE);
        }
    }

    private static void requireMaxPages(int maxPages) {
        if (maxPages < 1 || maxPages > ReplicaSyncCoordinator.MAX_PAGES) {
            throw new IllegalArgumentException("maxPages must be 1.."
                    + ReplicaSyncCoordinator.MAX_PAGES);
        }
    }

    private static String describe(Throwable error) {
        String name = error.getClass().getSimpleName();
        if (name.isEmpty()) name = error.getClass().getName();
        String message = error.getMessage();
        return message == null || message.isEmpty() ? name : name + ": " + message;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 关闭失败不覆盖原始拉取结果；socket 的关闭仍会继续执行。
        }
    }

    /** 一次成功拉取：实际端点、协调器汇总、以及此前失败的其他端点尝试。 */
    public static final class PullOutcome {
        public final Endpoint endpoint;
        public final ReplicaSyncCoordinator.PullSummary summary;
        public final List<SyncTransportException.Attempt> failedAttempts;

        private PullOutcome(Endpoint endpoint, ReplicaSyncCoordinator.PullSummary summary,
                            List<SyncTransportException.Attempt> failedAttempts) {
            this.endpoint = endpoint;
            this.summary = summary;
            this.failedAttempts = Collections.unmodifiableList(
                    new ArrayList<>(failedAttempts));
        }
    }
}
