package org.securechat.mobile.core.syncnet;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * 复制同步拉取协议服务端。只读 store，不修改事件库，也不执行 merge/验签。
 *
 * <p>支持四种使用方式：</p>
 * <ul>
 *   <li>new ReplicaSyncServer(store) + {@link #serveConnection(Socket)}：处理一个已建立的连接；</li>
 *   <li>new ReplicaSyncServer(store) + {@link #serveOne(ServerSocket)}：accept 一个连接并处理；</li>
 *   <li>new ReplicaSyncServer(store) + {@link #serveForever(ServerSocket)}：持续 accept（顺序处理）；</li>
 *   <li>构造时传入 Socket 或 ServerSocket，再调用无参 {@link #serve()} / {@link #serveOne()}。</li>
 * </ul>
 *
 * <p>每个连接最多读取 maxRequestsPerConnection 个请求，超出的下一个请求会收到
 * LIMIT_EXCEEDED 错误响应后连接关闭；每个请求最多一帧响应，因此单连接总帧数
 * 有界（最多 2 * (maxRequestsPerConnection + 1) 个帧）。每次 store 访问都受
 * maxEventsPerPage 约束；请求 limit 超过它或协议硬上限时明确返回错误，不截断。</p>
 *
 * <p>资源约定：{@link #serveConnection(Socket)} 总是关闭传入的 peer（正常 EOF、
 * 超时、协议错误、写失败都会在 finally 关闭）；{@link #serveOne(ServerSocket)}/
 * {@link #serveForever(ServerSocket)} 只关闭 accept 出来的连接，不关闭调用方传入
 * 的 listener；但正在执行 {@link #serveForever(ServerSocket)} 的 listener 会在
 * {@link #close()} 时一并关闭以解除 accept 阻塞。构造时绑定的 ServerSocket/Socket
 * 以及所有活动连接由 close() 关闭。客户端断开或帧间 EOF 视为正常结束；超时、
 * 写失败、不可恢复帧错误会由 serveConnection 抛 IOException，serveForever 仅对
 * 单个连接的 IOException 记录后继续 accept，不会在同一个坏连接上循环。</p>
 *
 * <p>请求处理规则：store 正常返回就回 OK；store 抛运行时异常、返回 null、跨群/
 * 乱序/超过 limit 的事件页时回 INTERNAL_ERROR；可恢复的请求解码错误回
 * BAD_REQUEST/LIMIT_EXCEEDED，连接继续可用。响应编码超过单帧上限时回
 * LIMIT_EXCEEDED，不发送半帧、不截断事件。</p>
 */
public final class ReplicaSyncServer implements Closeable {
    private static final int MAX_ERROR_CHARS = 512;

    private final ReplicaEventStore store;
    private final int soTimeoutMillis;
    private final int maxRequestsPerConnection;
    private final int maxEventsPerPage;
    private volatile boolean closed;
    private final Set<Socket> activeSockets =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());

    private ServerSocket boundServerSocket;
    private Socket boundSocket;
    private volatile ServerSocket servingListener;

    public ReplicaSyncServer(ReplicaEventStore store) {
        this(store, SyncWire.DEFAULT_TIMEOUT_MILLIS,
                SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION, SyncEvents.MAX_PAGE_SIZE);
    }

    public ReplicaSyncServer(ReplicaEventStore store, int soTimeoutMillis,
                             int maxRequestsPerConnection) {
        this(store, soTimeoutMillis, maxRequestsPerConnection, SyncEvents.MAX_PAGE_SIZE);
    }

    public ReplicaSyncServer(ReplicaEventStore store, int soTimeoutMillis,
                             int maxRequestsPerConnection, int maxEventsPerPage) {
        if (store == null) throw new IllegalArgumentException("store");
        if (soTimeoutMillis < 1) {
            throw new IllegalArgumentException("soTimeoutMillis must be >= 1");
        }
        if (maxRequestsPerConnection < 1
                || maxRequestsPerConnection > SyncWire.MAX_REQUESTS_PER_CONNECTION) {
            throw new IllegalArgumentException("maxRequestsPerConnection must be 1.."
                    + SyncWire.MAX_REQUESTS_PER_CONNECTION);
        }
        if (maxEventsPerPage < 1 || maxEventsPerPage > SyncEvents.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("maxEventsPerPage must be 1.."
                    + SyncEvents.MAX_PAGE_SIZE);
        }
        this.store = store;
        this.soTimeoutMillis = soTimeoutMillis;
        this.maxRequestsPerConnection = maxRequestsPerConnection;
        this.maxEventsPerPage = maxEventsPerPage;
    }

    /** 绑定一个已连接的 Socket，之后调用无参 serve()/serveOne() 处理它。 */
    public ReplicaSyncServer(Socket socket, ReplicaEventStore store) {
        this(socket, store, SyncWire.DEFAULT_TIMEOUT_MILLIS,
                SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION);
    }

    public ReplicaSyncServer(Socket socket, ReplicaEventStore store, int soTimeoutMillis,
                             int maxRequestsPerConnection) {
        this(store, soTimeoutMillis, maxRequestsPerConnection, SyncEvents.MAX_PAGE_SIZE);
        if (socket == null) throw new IllegalArgumentException("socket");
        this.boundSocket = socket;
    }

    /** 绑定一个 ServerSocket，之后调用无参 serve()/serveOne() 处理连接。 */
    public ReplicaSyncServer(ServerSocket serverSocket, ReplicaEventStore store) {
        this(serverSocket, store, SyncWire.DEFAULT_TIMEOUT_MILLIS,
                SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION);
    }

    public ReplicaSyncServer(ServerSocket serverSocket, ReplicaEventStore store,
                             int soTimeoutMillis, int maxRequestsPerConnection) {
        this(store, soTimeoutMillis, maxRequestsPerConnection, SyncEvents.MAX_PAGE_SIZE);
        if (serverSocket == null) throw new IllegalArgumentException("serverSocket");
        this.boundServerSocket = serverSocket;
    }

    /**
     * 无参入口：构造时绑定了 Socket 就处理该 Socket 一次；绑定了 ServerSocket
     * 就持续 accept 直到 listener 关闭或本对象 close()。
     */
    public void serve() throws IOException {
        if (boundSocket != null) {
            serveConnection(boundSocket);
            return;
        }
        if (boundServerSocket != null) {
            serveForever(boundServerSocket);
            return;
        }
        throw new IllegalStateException("no Socket or ServerSocket bound to this server");
    }

    /**
     * 无参单连接入口：绑定了 Socket 就处理它一次；绑定了 ServerSocket 就 accept
     * 一个连接并处理，然后返回。传入的 listener 不会被关闭。
     */
    public void serveOne() throws IOException {
        if (boundSocket != null) {
            serveConnection(boundSocket);
            return;
        }
        if (boundServerSocket != null) {
            serveOne(boundServerSocket);
            return;
        }
        throw new IllegalStateException("no Socket or ServerSocket bound to this server");
    }

    /** accept 并处理一个连接；只关闭 accept 出来的 Socket，不关闭 listener。 */
    public void serveOne(ServerSocket listener) throws IOException {
        if (listener == null) throw new IllegalArgumentException("listener");
        ensureOpen();
        Socket peer = listener.accept();
        serveConnection(peer);
    }

    /**
     * 顺序 accept 并处理连接，直到 listener 关闭或本对象 close()。单个连接上的
     * IOException（超时、重置、坏帧）只会结束该连接，不影响后续 accept。
     */
    public void serveForever(ServerSocket listener) throws IOException {
        if (listener == null) throw new IllegalArgumentException("listener");
        ensureOpen();
        servingListener = listener;
        try {
            while (!isClosed()) {
                Socket peer;
                try {
                    peer = listener.accept();
                } catch (IOException e) {
                    if (isClosed() || listener.isClosed()) return;
                    throw e;
                }
                try {
                    serveConnection(peer);
                } catch (IOException e) {
                    if (isClosed()) return;
                    // 连接级错误已在 serveConnection 的 finally 中关闭 peer；
                    // 继续等待下一个连接，绝不在同一个坏连接上重试或死循环。
                }
            }
        } finally {
            if (servingListener == listener) servingListener = null;
        }
    }

    /**
     * 在给定连接上按顺序处理请求帧，直到：客户端干净 EOF、超时/IO 错误、超限、
     * 不可恢复帧错误、本对象 close()。无论哪种退出路径都关闭 peer。客户端正常
     * 关闭返回；超时、不可恢复帧错误、写失败等以 IOException 抛给调用方。
     */
    public void serveConnection(Socket peer) throws IOException {
        if (peer == null) throw new IllegalArgumentException("peer");
        if (isClosed()) {
            closeQuietly(peer);
            throw new IOException("server is closed");
        }
        activeSockets.add(peer);
        try {
            peer.setSoTimeout(soTimeoutMillis);
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(peer.getInputStream()));
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(peer.getOutputStream()));
            int requests = 0;
            while (!isClosed()) {
                SyncWire.Request request;
                try {
                    request = SyncWire.readRequest(in);
                } catch (EOFException cleanEnd) {
                    return;
                } catch (SyncWireException e) {
                    if (!e.isRecoverable()) {
                        // 版本/魔数/长度已不可信，无法安全定位下一帧，直接关闭连接。
                        throw e;
                    }
                    requests++;
                    if (requests > maxRequestsPerConnection) {
                        writeError(out, SyncWire.STATUS_LIMIT_EXCEEDED,
                                "max requests per connection reached: "
                                        + maxRequestsPerConnection);
                        return;
                    }
                    // 帧已完整读入，可以回复错误并继续处理同一连接上的下一条请求。
                    writeError(out, e.getStatus(), e.getMessage());
                    continue;
                }

                requests++;
                if (requests > maxRequestsPerConnection) {
                    writeError(out, SyncWire.STATUS_LIMIT_EXCEEDED,
                            "max requests per connection reached: "
                                    + maxRequestsPerConnection);
                    return;
                }
                if (request.limit > maxEventsPerPage) {
                    writeError(out, SyncWire.STATUS_LIMIT_EXCEEDED,
                            "limit " + request.limit
                                    + " exceeds server max events per page "
                                    + maxEventsPerPage);
                    continue;
                }

                SyncWire.Response response;
                try {
                    List<Event> page = store.eventsAfter(
                            request.groupId, request.cursor, request.limit);
                    SyncWire.validatePage(
                            request.groupId, request.cursor, request.limit, page);
                    response = SyncWire.Response.ok(page);
                } catch (SyncWireException e) {
                    response = SyncWire.Response.error(SyncWire.STATUS_INTERNAL_ERROR,
                            sanitizeErrorMessage("store returned an invalid page: "
                                    + e.getMessage()));
                } catch (RuntimeException e) {
                    response = SyncWire.Response.error(SyncWire.STATUS_INTERNAL_ERROR,
                            safeErrorMessage(e));
                }

                try {
                    SyncWire.writeResponse(out, response);
                } catch (SyncWireException e) {
                    // 响应体在写出任何字节前编码；这里处理字段/单帧超限，改为明确错误帧。
                    int status = e.getStatus() == SyncWire.STATUS_LIMIT_EXCEEDED
                            ? SyncWire.STATUS_LIMIT_EXCEEDED
                            : SyncWire.STATUS_INTERNAL_ERROR;
                    writeError(out, status, safeErrorMessage(e));
                }
            }
        } finally {
            activeSockets.remove(peer);
            closeQuietly(peer);
        }
    }

    /**
     * 关闭构造时绑定的 ServerSocket/Socket、正在 serveForever 的 listener 和
     * 所有活动连接。幂等。通过 serveOne(ServerSocket) 传入的 listener 仍由调用方
     * 负责关闭。
     */
    @Override
    public void close() {
        closed = true;
        if (boundServerSocket != null) closeQuietly(boundServerSocket);
        ServerSocket activeListener = servingListener;
        if (activeListener != null) closeQuietly(activeListener);
        if (boundSocket != null) closeQuietly(boundSocket);
        for (Socket peer : new ArrayList<>(activeSockets)) {
            closeQuietly(peer);
        }
    }

    public boolean isClosed() {
        return closed;
    }

    private void ensureOpen() throws IOException {
        if (closed) throw new IOException("server is closed");
    }

    private static void writeError(DataOutputStream out, int status, String message)
            throws IOException {
        int wireStatus;
        if (status == SyncWire.STATUS_BAD_REQUEST
                || status == SyncWire.STATUS_LIMIT_EXCEEDED
                || status == SyncWire.STATUS_INTERNAL_ERROR) {
            wireStatus = status;
        } else {
            wireStatus = SyncWire.STATUS_BAD_REQUEST;
        }
        SyncWire.writeResponse(out, SyncWire.Response.error(
                wireStatus, sanitizeErrorMessage(message)));
    }

    private static String safeErrorMessage(Throwable error) {
        String name = error.getClass().getSimpleName();
        if (name.isEmpty()) name = error.getClass().getName();
        String message = error.getMessage();
        String text = message == null || message.isEmpty()
                ? name
                : name + ": " + message;
        return sanitizeErrorMessage(text);
    }

    /** 错误文本不参与协议校验，但同样保证是合法 UTF-8 且长度有界。 */
    private static String sanitizeErrorMessage(String text) {
        if (text == null) text = "";
        StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_ERROR_CHARS));
        for (int i = 0; i < text.length() && out.length() < MAX_ERROR_CHARS; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    if (out.length() + 2 > MAX_ERROR_CHARS) break;
                    out.append(c).append(text.charAt(i + 1));
                    i++;
                } else {
                    out.append('?');
                }
            } else if (Character.isLowSurrogate(c)) {
                out.append('?');
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 关闭阶段的异常不覆盖原始处理结果。
        }
    }
}
