package org.securechat.mobile.core.syncnet;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 只绑定回环地址的复制同步监听器：接受 TCP 连接并把每个连接交给
 * {@link ReplicaSyncServer#serveConnection(Socket)}。
 *
 * <p><b>绑定：</b>始终绑定 {@code 127.0.0.1}（IPv4 回环），端口由
 * {@link #start()} 返回：构造时端口传 0 表示每次启动由系统分配随机端口，
 * 传 1..65535 表示尝试绑定该本地端口。不会监听通配地址或公网地址。需要把
 * 服务暴露到 Tor/I2P 等网络时，由相应传输的监听适配层转发到本地端口。</p>
 *
 * <p><b>可选握手认证：</b>构造时传入非 null 的 {@link SyncGroupKeyProvider}
 * （或通过 {@link #setGroupKeyProvider} 配置）后，每个 accept 出来的连接
 * 先在同一 Socket 上执行 {@link SyncAuthHandshake#authenticateServer}，通过后
 * 才交给 {@link ReplicaSyncServer#serveConnection(Socket)}；握手失败、超时或
 * 未知群会关闭该连接并继续 accept，不影响监听器和其他连接。未配置 provider
 * 时保持旧的未认证同步行为。握手使用原始流、不预读，之后的 SyncWire 缓冲流
 * 仍从同一 Socket 继续读取。</p>
 *
 * <p><b>线程与执行器：</b>每次 {@link #start()} 创建且只创建一个守护 accept
 * 线程（名称 {@code replica-sync-listener-PORT}）。未注入 Executor 时，连接在
 * accept 线程内顺序处理；注入 Executor 时，每个 accept 出来的 socket 作为任务
 * 提交，监听器不拥有、不关闭调用方的 Executor。监听器只拥有自己的 accept 线程、
 * ServerSocket、ReplicaSyncServer 和 accept 出来的 socket。</p>
 *
 * <p><b>生命周期：</b>{@link #start()} 可重复调用并返回当前端口；{@link #stop()}
 * 停止 accept、关闭监听端口、ReplicaSyncServer 和所有已接受的连接（包括仍在
 * 调用方 Executor 队列中的 socket），并等待 accept 线程退出，之后可以再次
 * start()。{@link #close()} 先禁止再次 start() 再执行 stop()，幂等且终止化。
 * stop/close 由多个线程并发调用不会重复释放或阻塞在同一个线程上。</p>
 *
 * <p>accept 使用 {@value #ACCEPT_POLL_TIMEOUT_MILLIS}ms 有界轮询，因此即使平台
 * 上跨线程 close ServerSocket 不唤醒阻塞的 accept，stop() 也会在轮询超时后
 * 看到运行状态并退出。stop() 对 accept 线程的 join 有界（约 6 秒）；正常路径
 * 在关闭 listener/server/连接后很快返回。若调用方注入的 store 实现自身无限阻塞，
 * 该守护线程只能等阻塞结束后退出。</p>
 *
 * <p>注入 Executor 时，stop() 会关闭该执行器中属于本监听器的任务 socket，
 * 使 serveConnection 很快退出；已提交但尚未开始的任务在开始时会看到 server
 * 已关闭并立即关闭 socket。监听器不等待、不关闭调用方的 Executor。</p>
 */
public final class SyncListener implements Closeable {
    /** 监听器唯一允许绑定的地址。 */
    public static final String LOOPBACK_ADDRESS = "127.0.0.1";
    /** ServerSocket accept 队列长度。 */
    public static final int DEFAULT_BACKLOG = 50;
    /**
     * accept 轮询超时。部分 JDK/内核组合上从其他线程 close ServerSocket 不会唤醒
     * 正在阻塞的 accept，因此 accept 使用有界等待并定期检查运行状态，保证 stop()
     * 不依赖平台 close 唤醒语义。
     */
    public static final int ACCEPT_POLL_TIMEOUT_MILLIS = 200;

    private static final long STOP_JOIN_TIMEOUT_MILLIS = 5000L;

    private final Object lifecycleLock = new Object();
    private final ReplicaEventStore store;
    private final int configuredPort;
    private final int soTimeoutMillis;
    private final int maxRequestsPerConnection;
    private final Executor connectionExecutor;

    private volatile SyncGroupKeyProvider groupKeyProvider;
    private volatile Run activeRun;
    private boolean closed;
    private volatile Throwable lastFailure;

    /** 默认在 {@code 127.0.0.1:0}（随机端口）启动，10s 读超时，256 次请求/连接。 */
    public SyncListener(ReplicaEventStore store) {
        this(store, 0, SyncWire.DEFAULT_TIMEOUT_MILLIS,
                SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION, null);
    }

    /** 在 {@code 127.0.0.1:port} 启动（port=0 为随机端口），其余使用默认值。 */
    public SyncListener(ReplicaEventStore store, int port) {
        this(store, port, SyncWire.DEFAULT_TIMEOUT_MILLIS,
                SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION, null);
    }

    /**
     * 使用默认超时（10s）、默认每连接请求数（256），在
     * {@code 127.0.0.1:port} 启动，并启用群密钥握手认证。
     */
    public SyncListener(ReplicaEventStore store, int port,
                        SyncGroupKeyProvider groupKeyProvider) {
        this(store, port, SyncWire.DEFAULT_TIMEOUT_MILLIS,
                SyncWire.DEFAULT_MAX_REQUESTS_PER_CONNECTION, null, groupKeyProvider);
    }

    /**
     * @param port                    0..65535；0 表示系统分配随机端口
     * @param soTimeoutMillis         每个连接上 serveConnection 的读超时，>= 1；
     *                                也用作握手认证阶段每连接的总读期限
     * @param maxRequestsPerConnection 单连接最多请求帧，1..{@link SyncWire#MAX_REQUESTS_PER_CONNECTION}
     * @param connectionExecutor      可注入的连接执行器；null 表示在 accept 线程内顺序处理
     */
    public SyncListener(ReplicaEventStore store, int port, int soTimeoutMillis,
                        int maxRequestsPerConnection, Executor connectionExecutor) {
        this(store, port, soTimeoutMillis, maxRequestsPerConnection, connectionExecutor, null);
    }

    /**
     * @param port                    0..65535；0 表示系统分配随机端口
     * @param soTimeoutMillis         每个连接上 serveConnection 的读超时，>= 1；
     *                                也用作握手认证阶段每连接的总读期限
     * @param maxRequestsPerConnection 单连接最多请求帧，1..{@link SyncWire#MAX_REQUESTS_PER_CONNECTION}
     * @param connectionExecutor      可注入的连接执行器；null 表示在 accept 线程内顺序处理
     * @param groupKeyProvider        可选的群密钥提供者；null 表示不认证（旧行为）
     */
    public SyncListener(ReplicaEventStore store, int port, int soTimeoutMillis,
                        int maxRequestsPerConnection, Executor connectionExecutor,
                        SyncGroupKeyProvider groupKeyProvider) {
        if (store == null) throw new IllegalArgumentException("store");
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be 0..65535");
        }
        if (soTimeoutMillis < 1) {
            throw new IllegalArgumentException("soTimeoutMillis must be >= 1");
        }
        if (maxRequestsPerConnection < 1
                || maxRequestsPerConnection > SyncWire.MAX_REQUESTS_PER_CONNECTION) {
            throw new IllegalArgumentException("maxRequestsPerConnection must be 1.."
                    + SyncWire.MAX_REQUESTS_PER_CONNECTION);
        }
        this.store = store;
        this.configuredPort = port;
        this.soTimeoutMillis = soTimeoutMillis;
        this.maxRequestsPerConnection = maxRequestsPerConnection;
        this.connectionExecutor = connectionExecutor;
        this.groupKeyProvider = groupKeyProvider;
    }

    /**
     * 配置或取消（传 null）握手认证所需的群密钥提供者。只影响之后 accept 的
     * 新连接；已经完成握手或正在处理的连接不受影响。可在 start() 之前或之后调用。
     */
    public void setGroupKeyProvider(SyncGroupKeyProvider groupKeyProvider) {
        this.groupKeyProvider = groupKeyProvider;
    }

    /** 当前群密钥提供者；未启用认证时返回 null。 */
    public SyncGroupKeyProvider getGroupKeyProvider() {
        return groupKeyProvider;
    }

    /**
     * 绑定回环地址并启动 accept 线程。已运行时直接返回当前绑定端口。
     *
     * @return 实际绑定的本地端口
     * @throws IllegalStateException close() 之后调用
     * @throws IOException           绑定或启动失败（失败时不会留下打开的 socket/线程）
     */
    public int start() throws IOException {
        synchronized (lifecycleLock) {
            if (closed) throw new IllegalStateException("listener is closed");
            Run current = activeRun;
            if (current != null) return current.port;
            lastFailure = null;

            ServerSocket listener = new ServerSocket();
            ReplicaSyncServer server = null;
            try {
                listener.setReuseAddress(true);
                listener.setSoTimeout(ACCEPT_POLL_TIMEOUT_MILLIS);
                listener.bind(new InetSocketAddress(
                        InetAddress.getByName(LOOPBACK_ADDRESS), configuredPort),
                        DEFAULT_BACKLOG);
                int port = listener.getLocalPort();
                server = new ReplicaSyncServer(store, soTimeoutMillis,
                        maxRequestsPerConnection);
                final Run run = new Run(listener, server, port);
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop(run);
                    }
                }, "replica-sync-listener-" + port);
                thread.setDaemon(true);
                run.thread = thread;
                thread.start();
                activeRun = run;
                return port;
            } catch (IOException e) {
                closeStartup(listener, server);
                throw e;
            } catch (RuntimeException e) {
                closeStartup(listener, server);
                throw e;
            } catch (Error e) {
                closeStartup(listener, server);
                throw e;
            }
        }
    }

    /**
     * 停止监听并释放端口、连接和 accept 线程；可再次 start()。重复调用无效果。
     * 若从 accept 线程自身调用，不会 join 自己。
     */
    public void stop() {
        Run previous;
        Thread thread;
        synchronized (lifecycleLock) {
            previous = activeRun;
            if (previous == null) return;
            activeRun = null;
            shutdownRun(previous);
            thread = previous.thread;
        }
        joinAcceptThread(thread);
    }

    /** 禁止再次启动并停止监听；幂等。 */
    @Override
    public void close() {
        synchronized (lifecycleLock) {
            closed = true;
        }
        stop();
    }

    /** 当前绑定的回环端口；未运行时返回 -1。 */
    public int port() {
        Run current = activeRun;
        return current == null ? -1 : current.port;
    }

    public boolean isRunning() {
        Run current = activeRun;
        return current != null && current.running;
    }

    /**
     * 最近一次 accept 循环或 Executor 提交的失败；正常 stop 不清除，start 时重置。
     * 连接级读写错误由 ReplicaSyncServer 处理，不记录在这里。
     */
    public Throwable getLastFailure() {
        return lastFailure;
    }

    private void acceptLoop(Run run) {
        try {
            while (run.running) {
                Socket peer;
                try {
                    peer = run.listener.accept();
                } catch (SocketTimeoutException e) {
                    // accept 轮询超时：只是给 stop() 一个检查 running 的机会。
                    continue;
                } catch (IOException e) {
                    if (run.running) lastFailure = e;
                    return;
                }
                if (!run.running) {
                    closeQuietly(peer);
                    return;
                }
                run.acceptedSockets.add(peer);
                Runnable handler = new Runnable() {
                    @Override
                    public void run() {
                        handleConnection(run, peer);
                    }
                };
                if (connectionExecutor == null) {
                    handler.run();
                } else {
                    try {
                        connectionExecutor.execute(handler);
                    } catch (RuntimeException e) {
                        run.acceptedSockets.remove(peer);
                        closeQuietly(peer);
                        lastFailure = e;
                    }
                }
            }
        } finally {
            shutdownRun(run);
            synchronized (lifecycleLock) {
                if (activeRun == run) activeRun = null;
            }
        }
    }

    private void handleConnection(Run run, Socket peer) {
        try {
            if (!run.running) return;
            SyncGroupKeyProvider provider = groupKeyProvider;
            if (provider != null) {
                try {
                    SyncAuthHandshake.authenticateServer(peer, provider, soTimeoutMillis);
                } catch (IOException e) {
                    // 未认证/超时/格式错误/未知群：握手已关闭 peer，继续 accept 其他连接。
                    return;
                } catch (RuntimeException e) {
                    closeQuietly(peer);
                    return;
                }
            }
            run.server.serveConnection(peer);
        } catch (IOException ignored) {
            // 客户端 EOF、超时、协议错误或监听器关闭：连接已在 serveConnection
            // 的 finally 中关闭，这里不重试。
        } finally {
            run.acceptedSockets.remove(peer);
            closeQuietly(peer);
        }
    }

    private void shutdownRun(Run run) {
        run.running = false;
        closeQuietly(run.listener);
        run.server.close();
        for (Socket peer : new ArrayList<>(run.acceptedSockets)) {
            run.acceptedSockets.remove(peer);
            closeQuietly(peer);
        }
    }

    private void joinAcceptThread(Thread thread) {
        if (thread == null || thread == Thread.currentThread()) return;
        boolean interrupted = false;
        try {
            thread.join(STOP_JOIN_TIMEOUT_MILLIS);
            if (thread.isAlive()) {
                thread.interrupt();
                thread.join(1000L);
            }
        } catch (InterruptedException e) {
            interrupted = true;
            thread.interrupt();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void closeStartup(ServerSocket listener, ReplicaSyncServer server) {
        if (server != null) server.close();
        closeQuietly(listener);
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 关闭阶段的异常不覆盖启动/停止结果。
        }
    }

    private static final class Run {
        final ServerSocket listener;
        final ReplicaSyncServer server;
        final int port;
        final Set<Socket> acceptedSockets =
                Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
        volatile boolean running = true;
        volatile Thread thread;

        Run(ServerSocket listener, ReplicaSyncServer server, int port) {
            this.listener = listener;
            this.server = server;
            this.port = port;
        }
    }
}
