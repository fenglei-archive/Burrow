package org.securechat.mobile.core.syncnet;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.SyncCursor;

/**
 * 复制同步拉取客户端。一个实例串行复用一个 Socket 连接；发送一帧请求、读取
 * 一帧响应，支持 {@link #pullOnce} 和带游标的分页 {@link #pullPages}。
 *
 * <p><b>不验签、不合并：</b>协议编解码器只检查字段结构、长度上限、群归属、
 * 排序和 cursor 前进。客户端不会自动信任服务端事件的签名或 prevHash 链；
 * 调用方必须先用身份层验证签名/作者链，再把事件交给
 * {@link ReplicaEventStore#merge} 或自己的持久化合并逻辑。拉取返回的事件只是
 * 候选远端事件。</p>
 *
 * <p><b>资源与所有权：</b></p>
 * <ul>
 *   <li>用 host/port 构造时客户端拥有内部 Socket；{@link #close()} 或任何 I/O/
 *       EOF/超时/响应校验失败都会关闭该 Socket；</li>
 *   <li>用 {@link #ReplicaSyncClient(Socket)} 构造时 Socket 归调用方所有，
 *       {@link #close()} 只把客户端标记为不可用，调用方负责关闭 Socket；</li>
 *       {@link #ReplicaSyncClient(Socket, boolean)} 可显式指定所有权；</li>
 *   <li>任何导致连接不可信的失败都会把客户端标记为 closed，后续调用抛
 *       IOException；非 OK 的协议响应（BAD_REQUEST/LIMIT_EXCEEDED/INTERNAL_ERROR）
 *       不破坏帧边界，客户端保持可用，可直接用修正后的参数或较小 limit 重试；</li>
 *   <li>传入 Socket 时沿用其已有 SO_TIMEOUT；host/port 构造时显式设置连接和读取超时。</li>
 * </ul>
 *
 * <p>本类不是线程安全的；一个连接同一时刻只能有一个线程调用 pullOnce/pullPages。</p>
 */
public final class ReplicaSyncClient implements Closeable {
    public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = SyncWire.DEFAULT_TIMEOUT_MILLIS;
    public static final int DEFAULT_SO_TIMEOUT_MILLIS = SyncWire.DEFAULT_TIMEOUT_MILLIS;
    /** 单次 pullPages 的最大页数硬上限，避免调用方一次累积无界事件。 */
    public static final int MAX_PAGES_PER_PULL = SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION;

    private final Socket socket;
    private final boolean ownsSocket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private boolean closed;
    private IOException failure;

    /** 连接 127.0.0.1/指定 host 的 port，使用默认连接/读取超时，并拥有 Socket。 */
    public ReplicaSyncClient(String host, int port) throws IOException {
        this(host, port, DEFAULT_CONNECT_TIMEOUT_MILLIS, DEFAULT_SO_TIMEOUT_MILLIS);
    }

    /**
     * 新建并连接一个 Socket。连接成功后客户端拥有它，close()/失败时负责关闭。
     */
    public ReplicaSyncClient(String host, int port, int connectTimeoutMillis,
                             int soTimeoutMillis) throws IOException {
        this(openOwned(host, port, connectTimeoutMillis, soTimeoutMillis), true);
    }

    /**
     * 使用一个已连接的 Socket；Socket 归调用方所有，客户端 close() 不会关闭它。
     */
    public ReplicaSyncClient(Socket socket) throws IOException {
        this(socket, false);
    }

    /**
     * 使用一个已连接的 Socket，并显式指定客户端是否拥有它。ownsSocket=true 时
     * close() 和 I/O 失败会关闭 Socket；false 时由调用方负责关闭。
     */
    public ReplicaSyncClient(Socket socket, boolean ownsSocket) throws IOException {
        if (socket == null) throw new IllegalArgumentException("socket");
        if (socket.isClosed() || !socket.isConnected()) {
            throw new IllegalArgumentException("socket must be connected and open");
        }
        this.socket = socket;
        this.ownsSocket = ownsSocket;
        DataInputStream newIn = null;
        DataOutputStream newOut = null;
        try {
            newIn = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            newOut = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        } catch (IOException e) {
            if (ownsSocket) closeQuietly(socket);
            throw e;
        }
        this.in = newIn;
        this.out = newOut;
    }

    /**
     * 发送一个拉取请求并读取一个响应。成功时返回本页事件和推进后的游标
     * （用 SyncCursor.advance，空页时游标不变）；服务端返回非 OK 状态时抛
     * {@link SyncWireException}（status 为服务端状态，连接仍可继续使用）；
     * I/O、EOF、超时、格式错误或分页校验失败时关闭/标记客户端并抛出异常。
     */
    public PullResult pullOnce(String groupId, SyncCursor cursor, int limit) throws IOException {
        ensureOpen();
        SyncWire.Request request = new SyncWire.Request(groupId, cursor, limit);
        SyncWire.Response response;
        try {
            SyncWire.writeRequest(out, request);
            response = SyncWire.readResponse(in);
        } catch (IOException e) {
            fail(e);
            throw e;
        }

        if (response.status != SyncWire.STATUS_OK) {
            // 错误响应已完整读入且帧边界完好，不关闭连接，便于调用方修正参数重试。
            throw new SyncWireException(response.status, response.error);
        }

        try {
            SyncWire.validatePage(groupId, cursor, limit, response.events);
            SyncCursor next = SyncCursor.advance(cursor, response.events);
            return new PullResult(groupId, response.events, next, 1,
                    response.events.isEmpty());
        } catch (SyncWireException e) {
            fail(e);
            throw e;
        } catch (RuntimeException e) {
            fail(e);
            throw e;
        }
    }

    /**
     * 从 cursor 开始循环调用 pullOnce，直到收到空页或已取满 maxPages 页。
     * 每次只能用上一页推进后的 cursor 请求下一页；返回所有页合并后的事件和
     * 最新 cursor。maxPages 取 1..{@link #MAX_PAGES_PER_PULL}。
     *
     * <p>若中途异常，已取到的页不会返回给调用方；需要逐页持久化/续传的调用方
     * 应直接循环调用 pullOnce 并自行保存每页 cursor。</p>
     */
    public PullResult pullPages(String groupId, SyncCursor cursor, int limit, int maxPages)
            throws IOException {
        if (maxPages < 1 || maxPages > MAX_PAGES_PER_PULL) {
            throw new IllegalArgumentException("maxPages must be 1.." + MAX_PAGES_PER_PULL);
        }
        ensureOpen();
        // 本地参数在发起任何网络 I/O 前校验（与 pullOnce 相同的规则）。
        new SyncWire.Request(groupId, cursor, limit);
        SyncCursor current = cursor;
        List<Event> all = new ArrayList<>();
        int pages = 0;
        boolean emptyPageReached = false;
        while (pages < maxPages) {
            PullResult page = pullOnce(groupId, current, limit);
            pages++;
            all.addAll(page.events);
            current = page.cursor;
            if (page.events.isEmpty()) {
                emptyPageReached = true;
                break;
            }
        }
        return new PullResult(groupId, all, current, pages, emptyPageReached);
    }

    /**
     * 关闭客户端。仅当 ownsSocket=true（host/port 构造或显式指定）时关闭底层
     * Socket；外部 Socket 由调用方关闭。幂等。
     */
    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        if (ownsSocket) socket.close();
    }

    /** 一次 pullOnce 或 pullPages 的结果：事件、推进后的 cursor、页数和是否遇到空页。 */
    public static final class PullResult {
        public final String groupId;
        public final List<Event> events;
        public final SyncCursor cursor;
        public final int pages;
        public final boolean emptyPageReached;

        private PullResult(String groupId, List<Event> events, SyncCursor cursor,
                           int pages, boolean emptyPageReached) {
            this.groupId = groupId;
            this.events = Collections.unmodifiableList(new ArrayList<>(events));
            this.cursor = cursor;
            this.pages = pages;
            this.emptyPageReached = emptyPageReached;
        }
    }

    private static Socket openOwned(String host, int port, int connectTimeoutMillis,
                                    int soTimeoutMillis) throws IOException {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("host");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port");
        }
        if (connectTimeoutMillis < 1) {
            throw new IllegalArgumentException("connectTimeoutMillis must be >= 1");
        }
        if (soTimeoutMillis < 1) {
            throw new IllegalArgumentException("soTimeoutMillis must be >= 1");
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMillis);
            socket.setSoTimeout(soTimeoutMillis);
            return socket;
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            if (failure != null) {
                throw new IOException("client is closed after an earlier I/O failure", failure);
            }
            throw new IOException("client is closed");
        }
    }

    private void fail(Throwable cause) {
        if (closed) return;
        closed = true;
        failure = cause instanceof IOException
                ? (IOException) cause
                : new IOException(cause);
        if (ownsSocket) closeQuietly(socket);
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
