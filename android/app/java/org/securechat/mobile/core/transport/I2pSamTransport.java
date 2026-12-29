package org.securechat.mobile.core.transport;

import org.securechat.mobile.I2pSam;

import java.io.IOException;
import java.net.Socket;

/**
 * 通过注入的 {@link I2pSam} 建立出站 I2P STREAM 连接。
 *
 * <p>transportId 固定为 "i2p"，当前只支持出站拨号（canDial=true，canListen=false）。
 * {@link Endpoint#address} 会作为 I2P destination 传给
 * {@link I2pSam#connect(String, int)}；{@link Endpoint#port} 在 I2P 传输中没有含义，
 * 会被忽略（端点可填 0 或任意合法端口）。</p>
 *
 * <p>timeoutMs 会原样传给 I2pSam。I2pSam 内部的 SAM 读超时至少为 15 秒
 * （并使用 max(15000, timeoutMs)），所以短超时不会精确地在 timeoutMs 时中断；
 * 本类不额外创建线程，也不改变该行为。</p>
 *
 * <p>SAM 抛出的 IOException 原样传递，其他异常包装为 IOException（保留 cause）。
 * 注入的 I2pSam 生命周期由调用方管理，{@link #close()} 不会关闭它；close() 会阻止
 * 后续 dial，若与进行中的 dial 并发，则待 SAM 返回 Socket 后立即关闭该 Socket 并抛出
 * IOException。成功返回的 Socket 归调用方所有。</p>
 */
public final class I2pSamTransport implements Transport {
    public static final String TRANSPORT_ID = "i2p";

    /**
     * 最小 SAM 拨号接口；生产环境适配 {@link I2pSam}，同包测试可注入假实现。
     */
    interface SamDialer {
        Socket connect(String destination, int timeoutMs) throws Exception;
    }

    private final SamDialer dialer;
    private final Object stateLock = new Object();
    private boolean closed;

    /** 注入外部持有的 I2pSam 实例。 */
    public I2pSamTransport(final I2pSam sam) {
        this(dialerFor(sam));
    }

    I2pSamTransport(SamDialer dialer) {
        if (dialer == null) {
            throw new IllegalArgumentException("dialer is required");
        }
        this.dialer = dialer;
    }

    private static SamDialer dialerFor(final I2pSam sam) {
        if (sam == null) {
            throw new IllegalArgumentException("sam is required");
        }
        return new SamDialer() {
            @Override
            public Socket connect(String destination, int timeoutMs) throws Exception {
                return sam.connect(destination, timeoutMs);
            }
        };
    }

    @Override
    public String transportId() {
        return TRANSPORT_ID;
    }

    @Override
    public boolean canDial() {
        return true;
    }

    @Override
    public boolean canListen() {
        return false;
    }

    @Override
    public Socket dial(Endpoint endpoint, int timeoutMs) throws IOException {
        if (endpoint == null) {
            throw new IllegalArgumentException("endpoint is required");
        }
        if (!TRANSPORT_ID.equals(endpoint.transportId)) {
            throw new IllegalArgumentException(
                    "I2pSamTransport requires transportId 'i2p' but got '"
                            + endpoint.transportId + "'");
        }
        if (timeoutMs < 0) {
            throw new IllegalArgumentException("timeoutMs must be >= 0");
        }
        String destination = endpoint.address == null ? "" : endpoint.address.trim();
        if (destination.isEmpty()) {
            throw new IllegalArgumentException("endpoint address is required");
        }
        synchronized (stateLock) {
            if (closed) {
                throw new IOException("I2pSamTransport is closed");
            }
        }

        Socket socket;
        try {
            socket = dialer.connect(destination, timeoutMs);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("I2P SAM connect failed: " + describe(e), e);
        }
        if (socket == null) {
            throw new IOException("I2P SAM connect returned no socket");
        }
        synchronized (stateLock) {
            if (closed) {
                closeQuietly(socket);
                throw new IOException("I2pSamTransport is closed");
            }
        }
        return socket;
    }

    /**
     * 阻止后续拨号。不关闭构造时注入的 I2pSam（其生命周期归调用方所有）。
     * 可重复调用。
     */
    @Override
    public void close() {
        synchronized (stateLock) {
            closed = true;
        }
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return message;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 关闭路径不再覆盖原始异常
        }
    }
}
