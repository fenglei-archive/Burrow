package org.securechat.mobile.core.transport;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 通过本地 Tor SOCKS5 代理建立出站连接。
 *
 * <p>transportId 固定为 "tor"，只支持出站拨号（canDial=true，canListen=false）。
 * 默认代理地址为 127.0.0.1:9050，可配置；认证方式支持无认证和 RFC 1929
 * 用户名/密码认证，用户名与密码必须同时提供。目标地址始终以 SOCKS5
 * DOMAINNAME 形式发送（.onion、普通域名和 IP 字面量都走代理端解析）。</p>
 *
 * <p>{@link #dial(Endpoint, int)} 的 timeoutMs 覆盖代理 TCP 连接与整个 SOCKS5
 * 握手（0 表示不额外限制）；握手完成后 Socket 的 SO_TIMEOUT 会恢复为 0，
 * 之后的读写超时由调用方管理。任何失败路径都会关闭本次拨号创建的 Socket。</p>
 *
 * <p>{@link #close()} 会阻止后续拨号，并关闭仍在握手中的 Socket；
 * 已经成功返回给调用方的 Socket 由调用方负责关闭。</p>
 */
public final class TorSocksTransport implements Transport {
    public static final String TRANSPORT_ID = "tor";
    public static final String DEFAULT_SOCKS_HOST = "127.0.0.1";
    public static final int DEFAULT_SOCKS_PORT = 9050;

    private static final int SOCKS_VERSION = 0x05;
    private static final int METHOD_NO_AUTH = 0x00;
    private static final int METHOD_USER_PASSWORD = 0x02;
    private static final int METHOD_NOT_ACCEPTABLE = 0xFF;
    private static final int COMMAND_CONNECT = 0x01;
    private static final int ADDRESS_DOMAIN = 0x03;
    private static final int AUTH_VERSION = 0x01;

    private final String socksHost;
    private final int socksPort;
    /** null 表示不使用用户名/密码认证；否则长度为 1..255。 */
    private final byte[] username;
    private final byte[] password;
    private final Object stateLock = new Object();
    private final Set<Socket> pending = new HashSet<>();
    private boolean closed;

    /** 使用默认本地 Tor SOCKS5 代理 127.0.0.1:9050，无认证。 */
    public TorSocksTransport() {
        this(DEFAULT_SOCKS_HOST, DEFAULT_SOCKS_PORT, null, null);
    }

    /** 指定 SOCKS5 代理地址，无认证。 */
    public TorSocksTransport(String socksHost, int socksPort) {
        this(socksHost, socksPort, null, null);
    }

    /**
     * 指定 SOCKS5 代理地址与可选用户名/密码。
     *
     * <p>用户名和密码都为 null 或空字符串时表示无认证；否则两者都必须非空，
     * 且按 UTF-8 编码后的长度必须在 1..255 字节之间。密码不做 trim。</p>
     */
    public TorSocksTransport(String socksHost, int socksPort,
                             String username, String password) {
        this.socksHost = requireHost(socksHost);
        this.socksPort = requirePort(socksPort);
        boolean noUser = username == null || username.isEmpty();
        boolean noPass = password == null || password.isEmpty();
        if (noUser != noPass) {
            throw new IllegalArgumentException(
                    "SOCKS5 username and password must be provided together");
        }
        if (noUser) {
            this.username = null;
            this.password = null;
        } else {
            this.username = requireCredential(username, "username");
            this.password = requireCredential(password, "password");
        }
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
                    "TorSocksTransport requires transportId 'tor' but got '"
                            + endpoint.transportId + "'");
        }
        if (timeoutMs < 0) {
            throw new IllegalArgumentException("timeoutMs must be >= 0");
        }
        String targetHost = endpoint.address == null ? "" : endpoint.address.trim();
        if (targetHost.isEmpty()) {
            throw new IllegalArgumentException("endpoint address is required");
        }
        int targetPort = endpoint.port;
        if (targetPort < 1 || targetPort > 65535) {
            throw new IllegalArgumentException(
                    "endpoint port must be 1..65535 for tor transport");
        }
        byte[] hostBytes = targetHost.getBytes(StandardCharsets.UTF_8);
        if (hostBytes.length > 255) {
            throw new IllegalArgumentException(
                    "endpoint address exceeds the SOCKS5 255-byte domain limit");
        }

        long deadlineNanos = timeoutMs == 0L
                ? 0L
                : System.nanoTime() + timeoutMs * 1_000_000L;
        Socket socket;
        synchronized (stateLock) {
            if (closed) {
                throw new IOException("TorSocksTransport is closed");
            }
            socket = new Socket();
            pending.add(socket);
        }
        boolean success = false;
        try {
            InetSocketAddress proxy = new InetSocketAddress(socksHost, socksPort);
            socket.connect(proxy, connectTimeoutMillis(deadlineNanos));
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            negotiateAuthentication(socket, in, out, deadlineNanos);
            sendConnectRequest(out, hostBytes, targetPort);
            readConnectReply(socket, in, deadlineNanos);
            socket.setSoTimeout(0);
            synchronized (stateLock) {
                if (closed || socket.isClosed()) {
                    throw new IOException("TorSocksTransport is closed");
                }
                pending.remove(socket);
            }
            success = true;
            return socket;
        } finally {
            if (!success) {
                synchronized (stateLock) {
                    pending.remove(socket);
                }
                closeQuietly(socket);
            }
        }
    }

    /**
     * 停止接受新的拨号，并关闭仍在 TCP 连接/SOCKS5 握手中的 Socket。
     * 已返回的 Socket 属于调用方，不受影响。可重复调用。
     */
    @Override
    public void close() {
        List<Socket> toClose;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            closed = true;
            if (pending.isEmpty()) {
                return;
            }
            toClose = new ArrayList<>(pending);
            pending.clear();
        }
        for (Socket socket : toClose) {
            closeQuietly(socket);
        }
    }

    private void negotiateAuthentication(Socket socket, InputStream in, OutputStream out,
                                         long deadlineNanos) throws IOException {
        int offered = username == null ? METHOD_NO_AUTH : METHOD_USER_PASSWORD;
        out.write(new byte[]{
                (byte) SOCKS_VERSION, 0x01, (byte) offered
        });
        out.flush();

        byte[] greeting = readFully(socket, in, 2, deadlineNanos, "greeting");
        if ((greeting[0] & 0xFF) != SOCKS_VERSION) {
            throw new IOException("SOCKS5 greeting failed: unexpected version "
                    + (greeting[0] & 0xFF));
        }
        int selected = greeting[1] & 0xFF;
        if (selected == METHOD_NOT_ACCEPTABLE) {
            throw new IOException(
                    "SOCKS5 proxy rejected all offered authentication methods");
        }
        if (selected != offered) {
            throw new IOException(
                    "SOCKS5 proxy selected unoffered authentication method " + selected);
        }
        if (selected == METHOD_USER_PASSWORD) {
            ByteArrayOutputStream auth = new ByteArrayOutputStream(
                    3 + username.length + password.length);
            auth.write(AUTH_VERSION);
            auth.write(username.length);
            auth.write(username, 0, username.length);
            auth.write(password.length);
            auth.write(password, 0, password.length);
            out.write(auth.toByteArray());
            out.flush();

            byte[] reply = readFully(socket, in, 2, deadlineNanos,
                    "username/password authentication");
            if ((reply[0] & 0xFF) != AUTH_VERSION) {
                throw new IOException(
                        "SOCKS5 username/password authentication failed: unexpected version "
                                + (reply[0] & 0xFF));
            }
            int status = reply[1] & 0xFF;
            if (status != 0x00) {
                throw new IOException(
                        "SOCKS5 username/password authentication failed: status " + status);
            }
        }
    }

    private static void sendConnectRequest(OutputStream out, byte[] hostBytes, int port)
            throws IOException {
        byte[] request = new byte[7 + hostBytes.length];
        request[0] = (byte) SOCKS_VERSION;
        request[1] = (byte) COMMAND_CONNECT;
        request[2] = 0x00;
        request[3] = (byte) ADDRESS_DOMAIN;
        request[4] = (byte) hostBytes.length;
        System.arraycopy(hostBytes, 0, request, 5, hostBytes.length);
        request[5 + hostBytes.length] = (byte) ((port >>> 8) & 0xFF);
        request[6 + hostBytes.length] = (byte) (port & 0xFF);
        out.write(request);
        out.flush();
    }

    private static void readConnectReply(Socket socket, InputStream in, long deadlineNanos)
            throws IOException {
        byte[] head = readFully(socket, in, 4, deadlineNanos, "CONNECT reply");
        if ((head[0] & 0xFF) != SOCKS_VERSION) {
            throw new IOException("SOCKS5 CONNECT failed: unexpected reply version "
                    + (head[0] & 0xFF));
        }
        int reply = head[1] & 0xFF;
        if (reply != 0x00) {
            throw new IOException("SOCKS5 CONNECT failed: "
                    + replyDescription(reply) + " (code " + reply + ")");
        }
        int addressType = head[3] & 0xFF;
        int trailing;
        if (addressType == 0x01) {
            trailing = 4 + 2;
        } else if (addressType == ADDRESS_DOMAIN) {
            byte[] length = readFully(socket, in, 1, deadlineNanos,
                    "CONNECT reply address length");
            trailing = (length[0] & 0xFF) + 2;
        } else if (addressType == 0x04) {
            trailing = 16 + 2;
        } else {
            throw new IOException(
                    "SOCKS5 CONNECT failed: unsupported address type " + addressType);
        }
        readFully(socket, in, trailing, deadlineNanos, "CONNECT reply address");
    }

    private static byte[] readFully(Socket socket, InputStream in, int length,
                                    long deadlineNanos, String step) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            if (deadlineNanos != 0L) {
                socket.setSoTimeout(remainingMillis(deadlineNanos, step));
            }
            int read = in.read(data, offset, length - offset);
            if (read < 0) {
                throw new EOFException(
                        "SOCKS5 proxy closed connection while reading " + step);
            }
            offset += read;
        }
        return data;
    }

    private static int connectTimeoutMillis(long deadlineNanos) throws SocketTimeoutException {
        if (deadlineNanos == 0L) {
            return 0;
        }
        return remainingMillis(deadlineNanos, "SOCKS5 proxy connect");
    }

    private static int remainingMillis(long deadlineNanos, String step)
            throws SocketTimeoutException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new SocketTimeoutException(
                    "SOCKS5 handshake timed out during " + step);
        }
        long millis = (remainingNanos + 999_999L) / 1_000_000L;
        return millis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) millis;
    }

    private static String replyDescription(int code) {
        switch (code) {
            case 0x01:
                return "general SOCKS server failure";
            case 0x02:
                return "connection not allowed by ruleset";
            case 0x03:
                return "network unreachable";
            case 0x04:
                return "host unreachable";
            case 0x05:
                return "connection refused";
            case 0x06:
                return "TTL expired";
            case 0x07:
                return "command not supported";
            case 0x08:
                return "address type not supported";
            default:
                return "unknown error";
        }
    }

    private static String requireHost(String host) {
        if (host == null) {
            throw new IllegalArgumentException("socksHost is required");
        }
        String normalized = host.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("socksHost is required");
        }
        return normalized;
    }

    private static int requirePort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("socksPort must be 1..65535");
        }
        return port;
    }

    private static byte[] requireCredential(String value, String name) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > 255) {
            throw new IllegalArgumentException(
                    name + " must be 1..255 UTF-8 bytes for SOCKS5 authentication");
        }
        return bytes;
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // 关闭路径不再覆盖原始连接异常
        }
    }
}
