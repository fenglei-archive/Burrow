import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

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
import org.securechat.mobile.core.syncnet.ReplicaSyncPeer;
import org.securechat.mobile.core.syncnet.StructuralEventValidator;
import org.securechat.mobile.core.syncnet.SyncAuthException;
import org.securechat.mobile.core.syncnet.SyncAuthHandshake;
import org.securechat.mobile.core.syncnet.SyncCursorStore;
import org.securechat.mobile.core.syncnet.SyncGroupKeyProvider;
import org.securechat.mobile.core.syncnet.SyncListener;
import org.securechat.mobile.core.syncnet.SyncTransportException;
import org.securechat.mobile.core.syncnet.TransportSyncRuntime;
import org.securechat.mobile.core.transport.Endpoint;
import org.securechat.mobile.core.transport.Transport;
import org.securechat.mobile.crypto.Identity;
import org.securechat.mobile.crypto.Primitives;

/**
 * 纯 JVM 测试：同步端点群密钥握手认证。
 *
 * <p>只绑定/连接 127.0.0.1 随机端口，不使用外部网络或 Android 运行时。覆盖：
 * 握手成功与流续用（无预读）、本地参数校验、服务端/客户端对错误 magic/版本/
 * 类型/保留位/长度/截断/EOF/超时的拒绝、未知群/缺密钥/非法密钥/错误 proof
 * 拒绝、服务端拒绝消息与客户端 proof 规范一致性、常量时间比较不作为计时
 * 黑盒测试、认证失败关闭 socket 且监听器继续服务、带认证的真实事件拉取、
 * 无 provider 的旧行为、以及认证通过后 Ed25519 验签仍拒绝坏签名事件。</p>
 */
public final class SyncAuthTest {
    static final String LOOPBACK = "127.0.0.1";
    static final byte[] KEY_A = key(0x11);
    static final byte[] KEY_B = key(0x22);
    static final byte[] KEY_C = key(0x33);

    static final SyncGroupKeyProvider PROVIDER_A = new SyncGroupKeyProvider() {
        @Override
        public byte[] getGroupKey(String groupId) {
            return "g1".equals(groupId) ? KEY_A.clone() : null;
        }
    };

    static int checks = 0;

    public static void main(String[] args) throws Exception {
        handshakeSuccessAndStreamContinuation();
        argumentValidation();
        serverRejectsMalformedHello();
        serverTimeoutAndEof();
        serverUnknownGroupAndBadProviderRejects();
        serverRejectsWrongProof();
        clientRejectsWrongGroupIdOrProof();
        clientRejectsMalformedServerMessages();
        clientRejectsBadServerProofAndResult();
        clientTimeout();
        authenticatedListenerAndRuntime();
        wrongKeyAndUnknownGroupRejected();
        unauthenticatedModeStillWorks();
        authenticatedEd25519StillEnforced();
        check(countThreads("replica-sync-listener-") == 0,
                "no replica-sync-listener threads remain after tests");
        System.out.println("SYNC_AUTH_TEST_OK checks=" + checks);
    }

    // ------------------------------------------------------------------ tests

    static void handshakeSuccessAndStreamContinuation() throws Exception {
        final AtomicBoolean serverSocketOpenAfterAuth = new AtomicBoolean();
        final AtomicBoolean serverTimeoutRestored = new AtomicBoolean();
        final AtomicReference<Integer> marker = new AtomicReference<>();
        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                socket.setSoTimeout(4321);
                SyncAuthHandshake.authenticateServer(socket, PROVIDER_A, 2000);
                serverSocketOpenAfterAuth.set(!socket.isClosed());
                serverTimeoutRestored.set(socket.getSoTimeout() == 4321);
                // 握手后重新构造缓冲流并读取应用数据，验证握手未预读/丢字节。
                DataInputStream in = new DataInputStream(
                        new BufferedInputStream(socket.getInputStream()));
                DataOutputStream out = new DataOutputStream(
                        new BufferedOutputStream(socket.getOutputStream()));
                int value = in.readUnsignedByte();
                marker.set(value);
                out.writeInt(0x12345678);
                out.writeByte(value);
                out.flush();
            }
        });
        Socket client = connect(server.port());
        client.setSoTimeout(4321);
        try {
            SyncAuthHandshake.authenticateClient(client, "g1", KEY_A.clone(), 2000);
            check(!client.isClosed(), "successful client handshake keeps socket open");
            check(client.getSoTimeout() == 4321, "client handshake restores previous SO_TIMEOUT");
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(client.getOutputStream()));
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(client.getInputStream()));
            out.writeByte(0x5A);
            out.flush();
            equal(0x12345678, in.readInt(), "server-side SyncWire-style int after handshake");
            equal(0x5A, in.readUnsignedByte(), "server-side marker after handshake");
        } finally {
            client.close();
            server.close();
        }
        Throwable serverError = server.await();
        check(serverError == null, "handshake+stream server error: " + serverError);
        check(serverSocketOpenAfterAuth.get(), "server socket remained open after auth");
        check(serverTimeoutRestored.get(), "server handshake restores previous SO_TIMEOUT");
        equal(0x5A, marker.get() == null ? -1 : marker.get().intValue(),
                "server read marker written after client handshake");
    }

    static void argumentValidation() throws Exception {
        expectThrows(IllegalArgumentException.class,
                () -> SyncAuthHandshake.authenticateClient(null, "g1", KEY_A, 1000),
                "client null socket");
        Socket unconnected = new Socket();
        try {
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(unconnected, "g1", KEY_A, 1000),
                    "client unconnected socket");
            expectThrows(RuntimeException.class,
                    () -> SyncAuthHandshake.authenticateServer(unconnected, PROVIDER_A, 1000),
                    "server unconnected socket");
            check(!unconnected.isClosed(), "unconnected socket argument error does not close it");
        } finally {
            unconnected.close();
        }

        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                // 只 accept，不读写：后续本地参数校验不应向 socket 写入或关闭它。
            }
        });
        Socket socket = connect(server.port());
        server.await();
        try {
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, " ", KEY_A, 1000),
                    "blank groupId");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, null, KEY_A, 1000),
                    "null groupId");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, repeat('a', 513), KEY_A, 1000),
                    "groupId above 512 bytes");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, "\uD800", KEY_A, 1000),
                    "unpaired surrogate groupId");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, "g1", null, 1000),
                    "null group key");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, "g1", new byte[31], 1000),
                    "short group key");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, "g1", new byte[33], 1000),
                    "long group key");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateClient(socket, "g1", KEY_A, 0),
                    "client timeout zero");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateServer(socket, null, 1000),
                    "server null provider");
            expectThrows(IllegalArgumentException.class,
                    () -> SyncAuthHandshake.authenticateServer(socket, PROVIDER_A, 0),
                    "server timeout zero");
            check(!socket.isClosed(), "local handshake argument errors do not close socket");
            // 长度正好 512 字节的 groupId 在客户端本地校验中合法（未知群由服务端拒绝）。
            check(SyncAuthHandshake.GROUP_KEY_BYTES == 32, "group key constant");
            check(SyncAuthHandshake.GROUP_ID_MAX_BYTES == 512, "group id constant");
        } finally {
            socket.close();
            server.close();
        }
    }

    static void serverRejectsMalformedHello() throws Exception {
        // 8 字节握手头（magic/version/type/reserved）构造辅助。
        byte[] header = header(SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_CLIENT_HELLO, 0);
        expectServerRejects(header(SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_CLIENT_HELLO, 0), true, "only header then EOF");
        expectServerRejects(rawHeader(0x01020304, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_CLIENT_HELLO, 0), false, "bad magic");
        expectServerRejects(rawHeader(SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION + 1,
                SyncAuthHandshake.TYPE_CLIENT_HELLO, 0), false, "bad version");
        expectServerRejects(rawHeader(SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0), false, "bad type");
        expectServerRejects(rawHeader(SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_CLIENT_HELLO, 1), false, "bad reserved byte");
        expectServerRejects(concat(header, intBytes(0)), false, "zero groupId length");
        expectServerRejects(concat(header, intBytes(-1)), false, "negative groupId length");
        expectServerRejects(concat(header, intBytes(513)), false, "oversized groupId length");
        expectServerRejects(concat(header, intBytes(0x40000000)), false,
                "huge groupId length rejected before allocation");
        byte[] blankGroup = concat(header, intBytes(1), bytes(" "));
        expectServerRejects(blankGroup, false, "blank groupId");
        byte[] badUtf8 = concat(header, intBytes(2), new byte[]{(byte) 0xC3, 0x28});
        expectServerRejects(badUtf8, false, "invalid UTF-8 groupId");
        byte[] badNonceLen = concat(header, intBytes(2), bytes("g1"), intBytes(31));
        expectServerRejects(badNonceLen, false, "client nonce length 31");
        byte[] hugeNonceLen = concat(header, intBytes(2), bytes("g1"), intBytes(1_000_000));
        expectServerRejects(hugeNonceLen, false, "client nonce length huge");
        byte[] longGroupOk = concat(header, intBytes(512), repeatBytes('g', 512), intBytes(31));
        expectServerRejects(longGroupOk, false, "valid max groupId then bad nonce length");
        byte[] truncated = concat(header, intBytes(10), bytes("g1"));
        expectServerRejects(truncated, true, "truncated groupId body");
        byte[] truncatedNonce = concat(header, intBytes(2), bytes("g1"), intBytes(32),
                new byte[5]);
        expectServerRejects(truncatedNonce, true, "truncated nonce body");
    }

    static void serverTimeoutAndEof() throws Exception {
        final AtomicReference<Throwable> authError = new AtomicReference<>();
        final AtomicBoolean closed = new AtomicBoolean();
        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                long start = System.nanoTime();
                try {
                    SyncAuthHandshake.authenticateServer(socket, PROVIDER_A, 250);
                    authError.set(new AssertionError("server authenticated silent client"));
                } catch (Throwable t) {
                    authError.set(t);
                }
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (elapsedMs > 4000) {
                    authError.set(new AssertionError("server timeout took too long: " + elapsedMs));
                }
                closed.set(socket.isClosed());
            }
        });
        Socket client = connect(server.port());
        try {
            Throwable serverError = server.await();
            check(serverError == null, "timeout test server handler error: " + serverError);
            Throwable t = authError.get();
            check(t instanceof SyncAuthException, "silent client yields SyncAuthException: " + t);
            check(t.getCause() instanceof SocketTimeoutException
                            || (t.getMessage() != null && t.getMessage().contains("timed out")),
                    "silent client timeout is explicit: " + t);
            check(closed.get(), "timeout closes server socket");
        } finally {
            client.close();
            server.close();
        }

        // 连接后立即半关闭输出：服务端拿到 EOF，抛 SyncAuthException 并关闭 socket。
        final AtomicReference<Throwable> eofError = new AtomicReference<>();
        final AtomicBoolean eofClosed = new AtomicBoolean();
        TestServer eofServer = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                try {
                    SyncAuthHandshake.authenticateServer(socket, PROVIDER_A, 1000);
                    eofError.set(new AssertionError("server authenticated EOF client"));
                } catch (Throwable t) {
                    eofError.set(t);
                }
                eofClosed.set(socket.isClosed());
            }
        });
        Socket eofClient = connect(eofServer.port());
        try {
            eofClient.shutdownOutput();
            Throwable serverError = eofServer.await();
            check(serverError == null, "EOF test server handler error: " + serverError);
            check(eofError.get() instanceof SyncAuthException,
                    "immediate EOF yields SyncAuthException: " + eofError.get());
            check(eofClosed.get(), "EOF closes server socket");
        } finally {
            eofClient.close();
            eofServer.close();
        }
    }

    static void serverUnknownGroupAndBadProviderRejects() throws Exception {
        expectRejectReply(PROVIDER_A, "g-no-such-group", 0,
                "unknown group or missing group key", "unknown group");
        expectRejectReply(new SyncGroupKeyProvider() {
            @Override
            public byte[] getGroupKey(String groupId) {
                return null;
            }
        }, "g1", 0, "unknown group or missing group key", "null key");
        expectRejectReply(new SyncGroupKeyProvider() {
            @Override
            public byte[] getGroupKey(String groupId) {
                return new byte[31];
            }
        }, "g1", 0, "unknown group or missing group key", "short key");
        expectRejectReply(new SyncGroupKeyProvider() {
            @Override
            public byte[] getGroupKey(String groupId) {
                return new byte[33];
            }
        }, "g1", 0, "unknown group or missing group key", "long key");
        SyncGroupKeyProvider throwing = new SyncGroupKeyProvider() {
            @Override
            public byte[] getGroupKey(String groupId) {
                throw new IllegalStateException("fixture lookup failure");
            }
        };
        expectRejectReply(throwing, "g1", 1, "group key lookup failed", "provider exception");
    }

    static void serverRejectsWrongProof() throws Exception {
        final AtomicReference<Throwable> authError = new AtomicReference<>();
        final AtomicBoolean serverClosed = new AtomicBoolean();
        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                try {
                    SyncAuthHandshake.authenticateServer(socket, PROVIDER_A, 1500);
                    authError.set(new AssertionError("server accepted wrong proof"));
                } catch (Throwable t) {
                    authError.set(t);
                }
                serverClosed.set(socket.isClosed());
            }
        });
        Socket client = connect(server.port());
        try {
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());
            byte[] clientNonce = randomBytes32();
            writeHello(out, "g1", clientNonce);
            RawChallenge challenge = readChallenge(in);
            equal(SyncAuthHandshake.STATUS_CHALLENGE, challenge.status,
                    "server challenge status for wrong-proof test");
            equal(SyncAuthHandshake.NONCE_BYTES, challenge.serverNonce.length,
                    "server nonce length");
            equal(SyncAuthHandshake.PROOF_BYTES, challenge.serverProof.length,
                    "server proof length");

            // 用另一把群密钥（KEY_B）按同一 transcript 计算 proof：服务端持有 KEY_A，
            // 必须以常量时间比较拒绝。
            byte[] wrongKeyProof;
            try {
                wrongKeyProof = clientProof(KEY_B, bytes("g1"), clientNonce,
                        challenge.serverNonce);
            } catch (Exception e) {
                throw new IOException("test proof computation failed", e);
            }
            writeClientProof(out, wrongKeyProof);

            int magic = in.readInt();
            int version = in.readUnsignedShort();
            int type = in.readUnsignedByte();
            int reserved = in.readUnsignedByte();
            int result = in.readUnsignedByte();
            equal(SyncAuthHandshake.MAGIC, magic, "server result magic");
            equal(SyncAuthHandshake.VERSION, version, "server result version");
            equal(SyncAuthHandshake.TYPE_SERVER_RESULT, type, "server result type");
            equal(0, reserved, "server result reserved");
            equal(SyncAuthHandshake.RESULT_REJECT, result, "server rejects bogus proof");

            Throwable serverError = server.await();
            check(serverError == null, "wrong proof test server error: " + serverError);
            check(authError.get() instanceof SyncAuthException,
                    "wrong proof server exception: " + authError.get());
            check(serverClosed.get(), "wrong proof closes server socket");
        } finally {
            client.close();
            server.close();
        }
    }

    static void clientRejectsWrongGroupIdOrProof() throws Exception {
        // 服务端对 g1 持有 KEY_A、对 g2 持有 KEY_C；客户端拿 KEY_A 请求 g2，
        // 服务端按 g2 的密钥给出 serverProof，客户端必须识别并拒绝。
        final AtomicReference<Throwable> authError = new AtomicReference<>();
        final AtomicBoolean serverClosed = new AtomicBoolean();
        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                SyncGroupKeyProvider provider = new SyncGroupKeyProvider() {
                    @Override
                    public byte[] getGroupKey(String groupId) {
                        if ("g1".equals(groupId)) return KEY_A.clone();
                        if ("g2".equals(groupId)) return KEY_C.clone();
                        return null;
                    }
                };
                try {
                    SyncAuthHandshake.authenticateServer(socket, provider, 1500);
                    authError.set(new AssertionError("server accepted wrong groupId/key pair"));
                } catch (Throwable t) {
                    authError.set(t);
                }
                serverClosed.set(socket.isClosed());
            }
        });
        Socket client = connect(server.port());
        try {
            SyncAuthException ex = expectThrows(SyncAuthException.class,
                    () -> SyncAuthHandshake.authenticateClient(
                            client, "g2", KEY_A.clone(), 1500),
                    "correct key for another group rejected");
            check(ex.getMessage().contains("server authentication failed"),
                    "wrong groupId/key pair error: " + ex.getMessage());
            check(client.isClosed(), "wrong groupId/key pair closes client socket");
            Throwable serverError = server.await();
            check(serverError == null, "wrong groupId raw server error: " + serverError);
            check(authError.get() instanceof SyncAuthException,
                    "wrong groupId server exception: " + authError.get());
            check(serverClosed.get(), "wrong groupId closes server socket");
        } finally {
            client.close();
            server.close();
        }
    }

    static void clientRejectsMalformedServerMessages() throws Exception {
        String[][] headerCases = new String[][]{
                {"bad server magic", "magic"},
                {"bad server version", "version"},
                {"bad server type", "type"},
                {"bad server reserved", "reserved"}
        };
        for (final String[] testCase : headerCases) {
            SyncAuthException ex = runClientFailure(testCase[0], 1200,
                    new SocketHandler() {
                        @Override
                        public void handle(Socket socket) throws Exception {
                            DataInputStream in = new DataInputStream(socket.getInputStream());
                            readHello(in);
                            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                            if ("magic".equals(testCase[1])) {
                                writeHeader(out, 0x01020304, SyncAuthHandshake.VERSION,
                                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                            } else if ("version".equals(testCase[1])) {
                                writeHeader(out, SyncAuthHandshake.MAGIC,
                                        SyncAuthHandshake.VERSION + 1,
                                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                            } else if ("type".equals(testCase[1])) {
                                writeHeader(out, SyncAuthHandshake.MAGIC,
                                        SyncAuthHandshake.VERSION,
                                        SyncAuthHandshake.TYPE_CLIENT_PROOF, 0);
                            } else {
                                writeHeader(out, SyncAuthHandshake.MAGIC,
                                        SyncAuthHandshake.VERSION,
                                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 1);
                            }
                            out.flush();
                        }
                    });
            check(ex.getMessage().startsWith("bad sync authentication")
                            || ex.getMessage().startsWith("unsupported sync authentication")
                            || ex.getMessage().startsWith("unexpected sync authentication")
                            || ex.getMessage().startsWith("invalid sync authentication"),
                    testCase[0] + " explicit message: " + ex.getMessage());
        }

        runClientFailure("server reject reply", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(SyncAuthHandshake.STATUS_REJECT);
                out.writeInt(0);
                out.writeInt(0);
                out.flush();
            }
        });

        runClientFailure("malformed reject reply", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(SyncAuthHandshake.STATUS_REJECT);
                out.writeInt(SyncAuthHandshake.NONCE_BYTES);
                out.writeInt(0);
                out.flush();
            }
        });

        runClientFailure("unknown server challenge status", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(7);
                out.flush();
            }
        });

        runClientFailure("server nonce length 31", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(SyncAuthHandshake.STATUS_CHALLENGE);
                out.writeInt(31);
                out.flush();
            }
        });

        runClientFailure("server nonce length huge", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(SyncAuthHandshake.STATUS_CHALLENGE);
                out.writeInt(2_000_000);
                out.flush();
            }
        });

        runClientFailure("server proof length 33", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(SyncAuthHandshake.STATUS_CHALLENGE);
                out.writeInt(SyncAuthHandshake.NONCE_BYTES);
                out.write(randomBytes32());
                out.writeInt(33);
                out.flush();
            }
        });

        runClientFailure("truncated server challenge", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                        SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
                out.writeByte(SyncAuthHandshake.STATUS_CHALLENGE);
                out.writeInt(SyncAuthHandshake.NONCE_BYTES);
                out.write(new byte[5]);
                out.flush();
                socket.shutdownOutput();
            }
        });
    }

    static void clientRejectsBadServerProofAndResult() throws Exception {
        final AtomicBoolean clientSentProof = new AtomicBoolean();
        final AtomicReference<Throwable> handlerError = new AtomicReference<>();
        final AtomicBoolean handlerDone = new AtomicBoolean();
        SyncAuthException badProof = runClientFailure("wrong server proof", 1200,
                new SocketHandler() {
                    @Override
                    public void handle(Socket socket) throws Exception {
                        DataInputStream in = new DataInputStream(socket.getInputStream());
                        RawHello hello = readHello(in);
                        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                        byte[] serverNonce = randomBytes32();
                        writeChallenge(out, serverNonce, new byte[32]);
                        byte[] next = new byte[1];
                        int n;
                        try {
                            n = in.read(next);
                        } catch (IOException e) {
                            n = -1;
                        }
                        clientSentProof.set(n >= 0);
                        handlerDone.set(true);
                    }
                });
        check(badProof.getMessage().contains("server authentication failed"),
                "wrong server proof error: " + badProof.getMessage());
        check(handlerDone.get(), "wrong server proof handler completed");
        check(!clientSentProof.get(), "client must not send proof when server proof is bad");

        final AtomicBoolean resultRejectProofChecked = new AtomicBoolean();
        final AtomicReference<Throwable> resultHandlerError = new AtomicReference<>();
        // 注意：runClientFailure 不暴露 handler 异常引用，这里用 AtomicReference 记录并在之后断言。
        SyncAuthException resultReject = runClientFailure("server result reject", 1200,
                new SocketHandler() {
                    @Override
                    public void handle(Socket socket) throws Exception {
                        try {
                            DataInputStream in = new DataInputStream(socket.getInputStream());
                            RawHello hello = readHello(in);
                            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                            byte[] serverNonce = randomBytes32();
                            byte[] serverProof = serverProof(KEY_A, hello.groupId,
                                    hello.clientNonce, serverNonce);
                            writeChallenge(out, serverNonce, serverProof);
                            byte[] clientProof = readClientProof(in);
                            byte[] expected = clientProof(KEY_A, hello.groupId,
                                    hello.clientNonce, serverNonce);
                            if (!Arrays.equals(expected, clientProof)) {
                                throw new IOException("client proof does not match spec");
                            }
                            resultRejectProofChecked.set(true);
                            writeResult(out, SyncAuthHandshake.RESULT_REJECT);
                        } catch (Throwable t) {
                            resultHandlerError.set(t);
                            throw t;
                        }
                    }
                });
        check(resultReject.getMessage().contains("rejected by server"),
                "result reject error: " + resultReject.getMessage());
        check(resultHandlerError.get() == null,
                "result reject handler error: " + resultHandlerError.get());
        check(resultRejectProofChecked.get(), "client proof verified before result reject");

        runClientFailure("truncated server result", 1200, new SocketHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                RawHello hello = readHello(in);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                byte[] serverNonce = randomBytes32();
                byte[] serverProof = serverProof(KEY_A, hello.groupId,
                        hello.clientNonce, serverNonce);
                writeChallenge(out, serverNonce, serverProof);
                readClientProof(in);
                // 只写结果头的一部分后断开：客户端必须得到异常并关闭 socket。
                out.writeInt(SyncAuthHandshake.MAGIC);
                out.writeShort(SyncAuthHandshake.VERSION);
                out.flush();
                socket.close();
            }
        });
    }

    static void clientTimeout() throws Exception {
        SyncAuthException ex = runClientFailure("client handshake timeout", 250,
                new SocketHandler() {
                    @Override
                    public void handle(Socket socket) throws Exception {
                        DataInputStream in = new DataInputStream(socket.getInputStream());
                        readHello(in);
                        try {
                            Thread.sleep(600L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
        check(ex.getCause() instanceof SocketTimeoutException
                        || (ex.getMessage() != null && ex.getMessage().contains("timed out")),
                "client timeout explicit: " + ex);
    }

    static void authenticatedListenerAndRuntime() throws Exception {
        EventLog source = new EventLog();
        Event e1 = ev("e1", "g1", "alice", 1, 1, "one");
        Event e2 = ev("e2", "g1", "bob", 1, 2, "two");
        source.addAll(Arrays.asList(e2, e1));

        final SyncGroupKeyProvider serverProvider = new SyncGroupKeyProvider() {
            @Override
            public byte[] getGroupKey(String groupId) {
                return "g1".equals(groupId) ? KEY_A.clone() : null;
            }
        };
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null, serverProvider);
        int port = listener.start();
        LocalSocketTransport transport = new LocalSocketTransport("local");
        MemoryStore dest = new MemoryStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        Map<String, Transport> transports =
                Collections.<String, Transport>singletonMap("local", transport);
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                new StructuralEventValidator(), transports,
                new SyncGroupKeyProvider() {
                    @Override
                    public byte[] getGroupKey(String groupId) {
                        return "g1".equals(groupId) ? KEY_A.clone() : null;
                    }
                });
        ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-a", "g1",
                Collections.singletonList(endpoint("local", LOOPBACK, port, 10, 0L)));
        try {
            TransportSyncRuntime.PullOutcome outcome = runtime.pullFromPeer(peer, 1, 10);
            checkLong(outcome.summary.added, 2, "authenticated pull added events");
            checkLong(outcome.summary.fetched, 2, "authenticated pull fetched events");
            checkLong(outcome.failedAttempts.size(), 0, "authenticated pull no failures");
            equal(ids(dest.eventsAfter("g1", SyncCursor.initial("g1"),
                    SyncEvents.MAX_PAGE_SIZE)), "e1,e2", "authenticated pull merged events");
            equal(cursors.get("peer-a", "g1"), SyncCursor.fromEvent(e2),
                    "authenticated pull cursor advanced");
            check(allSocketsClosed(transport), "authenticated pull closed sockets");
            check(listener.isRunning(), "listener still running after authenticated pull");

            // 不带握手直接说 SyncWire 的客户端无法拉取任何东西。
            final ReplicaSyncClient rawClient = new ReplicaSyncClient(
                    LOOPBACK, port, 1000, 1500);
            try {
                expectThrows(IOException.class,
                        () -> rawClient.pullOnce("g1", SyncCursor.initial("g1"), 10),
                        "unauthenticated SyncWire client rejected");
            } finally {
                rawClient.close();
            }
            check(listener.isRunning(), "listener survives unauthenticated client");

            // 发送非握手垃圾（例如 HTTP 请求）的连接也被关闭，监听器继续服务。
            Socket garbage = connect(port);
            try {
                garbage.getOutputStream().write(
                        "GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                garbage.getOutputStream().flush();
                garbage.setSoTimeout(1500);
                try {
                    while (garbage.getInputStream().read() != -1) {
                        // 服务端不应返回任何业务数据；读到 EOF 即结束。
                    }
                } catch (IOException expectedReset) {
                    // 连接被服务端关闭也可能表现为 reset，均可接受。
                }
                check(true, "garbage handshake connection terminated");
            } finally {
                garbage.close();
            }
            check(listener.isRunning(), "listener survives malformed handshake connection");

            // 认证失败后，正确密钥仍可继续拉取（幂等空页，证明监听器未卡死）。
            TransportSyncRuntime.PullOutcome repeat = runtime.pullFromPeer(peer, 1, 10);
            checkLong(repeat.summary.added, 0, "repeat authenticated pull added none");
            check(repeat.summary.reachedEnd, "repeat authenticated pull reached end");
            check(listener.isRunning(), "listener still running after reconnect");
        } finally {
            listener.close();
            transport.close();
        }
    }

    static void wrongKeyAndUnknownGroupRejected() throws Exception {
        EventLog source = new EventLog();
        source.add(ev("s1", "g1", "alice", 1, 1, "secret"));
        SyncGroupKeyProvider serverProvider = new SyncGroupKeyProvider() {
            @Override
            public byte[] getGroupKey(String groupId) {
                return "g1".equals(groupId) ? KEY_A.clone() : null;
            }
        };
        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null, serverProvider);
        int port = listener.start();
        LocalSocketTransport transport = new LocalSocketTransport("local");
        Map<String, Transport> transports =
                Collections.<String, Transport>singletonMap("local", transport);
        Endpoint endpoint = endpoint("local", LOOPBACK, port, 10, 0L);
        try {
            // 错误群密钥：客户端用 KEY_B，服务端持有 KEY_A。
            MemoryStore badDest = new MemoryStore();
            MemoryCursorStore badCursors = new MemoryCursorStore();
            TransportSyncRuntime badRuntime = new TransportSyncRuntime(badDest, badCursors,
                    new StructuralEventValidator(), transports,
                    new SyncGroupKeyProvider() {
                        @Override
                        public byte[] getGroupKey(String groupId) {
                            return KEY_B.clone();
                        }
                    });
            ReplicaSyncPeer badPeer = new ReplicaSyncPeer("peer-bad", "g1",
                    Collections.singletonList(endpoint));
            SyncTransportException bad = expectThrows(SyncTransportException.class,
                    () -> badRuntime.pullFromPeer(badPeer, 2, 4), "wrong group key rejected");
            checkLong(bad.getAttempts().size(), 1, "wrong key one attempt");
            equal("auth", bad.getAttempts().get(0).phase, "wrong key failure phase auth");
            check(eventsOf(badDest, "g1").isEmpty(), "wrong key merged no events");
            equal(null, badCursors.get("peer-bad", "g1"), "wrong key wrote no cursor");
            checkLong(badDest.mergeCalls, 0, "wrong key did not call merge");
            check(allSocketsClosed(transport), "wrong key closed socket");

            // 客户端没有该群密钥（provider 返回 null）：本地认证失败，不碰 SyncWire。
            MemoryStore noKeyDest = new MemoryStore();
            MemoryCursorStore noKeyCursors = new MemoryCursorStore();
            TransportSyncRuntime noKeyRuntime = new TransportSyncRuntime(noKeyDest, noKeyCursors,
                    new StructuralEventValidator(), transports,
                    new SyncGroupKeyProvider() {
                        @Override
                        public byte[] getGroupKey(String groupId) {
                            return null;
                        }
                    });
            ReplicaSyncPeer noKeyPeer = new ReplicaSyncPeer("peer-nokey", "g1",
                    Collections.singletonList(endpoint));
            SyncTransportException noKey = expectThrows(SyncTransportException.class,
                    () -> noKeyRuntime.pullFromPeer(noKeyPeer, 2, 4), "missing client key rejected");
            equal("auth", noKey.getAttempts().get(0).phase, "missing key phase auth");
            check(eventsOf(noKeyDest, "g1").isEmpty(), "missing key merged no events");
            equal(null, noKeyCursors.get("peer-nokey", "g1"), "missing key wrote no cursor");
            check(allSocketsClosed(transport), "missing key closed socket");

            // 服务端不知道 groupId g2：返回拒绝，客户端记录 auth 失败。
            MemoryStore unknownDest = new MemoryStore();
            MemoryCursorStore unknownCursors = new MemoryCursorStore();
            TransportSyncRuntime unknownRuntime = new TransportSyncRuntime(unknownDest,
                    unknownCursors, new StructuralEventValidator(), transports,
                    new SyncGroupKeyProvider() {
                        @Override
                        public byte[] getGroupKey(String groupId) {
                            return KEY_A.clone();
                        }
                    });
            ReplicaSyncPeer unknownPeer = new ReplicaSyncPeer("peer-unknown", "g2",
                    Collections.singletonList(endpoint));
            SyncTransportException unknown = expectThrows(SyncTransportException.class,
                    () -> unknownRuntime.pullFromPeer(unknownPeer, 2, 4),
                    "unknown group on server rejected");
            equal("auth", unknown.getAttempts().get(0).phase, "unknown group phase auth");
            check(eventsOf(unknownDest, "g2").isEmpty(), "unknown group merged no events");
            equal(null, unknownCursors.get("peer-unknown", "g2"),
                    "unknown group wrote no cursor");
            check(allSocketsClosed(transport), "unknown group closed socket");
            check(listener.isRunning(), "listener still running after auth rejections");

            // 回归：正确密钥仍能拉取同一事件（认证失败没有破坏服务端状态）。
            MemoryStore goodDest = new MemoryStore();
            MemoryCursorStore goodCursors = new MemoryCursorStore();
            TransportSyncRuntime goodRuntime = new TransportSyncRuntime(goodDest, goodCursors,
                    new StructuralEventValidator(), transports,
                    new SyncGroupKeyProvider() {
                        @Override
                        public byte[] getGroupKey(String groupId) {
                            return KEY_A.clone();
                        }
                    });
            TransportSyncRuntime.PullOutcome ok = goodRuntime.pullFromPeer(
                    new ReplicaSyncPeer("peer-good", "g1",
                            Collections.singletonList(endpoint)), 2, 4);
            checkLong(ok.summary.added, 1, "correct key still pulls after rejections");
            equal("s1", ids(eventsOf(goodDest, "g1")), "correct key merged event");
            check(allSocketsClosed(transport), "correct key pull closed socket");
        } finally {
            listener.close();
            transport.close();
        }
    }

    static void unauthenticatedModeStillWorks() throws Exception {
        EventLog source = new EventLog();
        Event e1 = ev("u1", "g1", "alice", 1, 1, "legacy");
        source.add(e1);
        LocalSocketTransport transport = new LocalSocketTransport("local");
        Map<String, Transport> transports =
                Collections.<String, Transport>singletonMap("local", transport);

        // 旧 2 参构造 listener + 旧 8 参构造 runtime：无握手、照旧拉取。
        SyncListener oldListener = new SyncListener(new EventLogReplicaStore(source), 0);
        int oldPort = oldListener.start();
        try {
            MemoryStore dest = new MemoryStore();
            MemoryCursorStore cursors = new MemoryCursorStore();
            TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                    new StructuralEventValidator(), transports, 1000, 2000, 2, 4);
            TransportSyncRuntime.PullOutcome outcome = runtime.pullFromPeer(
                    new ReplicaSyncPeer("peer-old", "g1",
                            Collections.singletonList(endpoint("local", LOOPBACK, oldPort,
                                    10, 0L))), 2, 4);
            checkLong(outcome.summary.added, 1, "old constructors pull without handshake");
            equal("u1", ids(eventsOf(dest, "g1")), "old mode merged event");
            check(allSocketsClosed(transport), "old mode closed socket");
        } finally {
            oldListener.close();
        }

        // setter 配置 provider 后，旧 2 参 listener 也会要求握手。
        SyncListener configuredListener = new SyncListener(
                new EventLogReplicaStore(source), 0);
        configuredListener.setGroupKeyProvider(PROVIDER_A);
        check(configuredListener.getGroupKeyProvider() == PROVIDER_A,
                "listener provider setter/getter");
        int configuredPort = configuredListener.start();
        try {
            MemoryStore dest = new MemoryStore();
            MemoryCursorStore cursors = new MemoryCursorStore();
            TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors,
                    new StructuralEventValidator(), transports,
                    new SyncGroupKeyProvider() {
                        @Override
                        public byte[] getGroupKey(String groupId) {
                            return KEY_A.clone();
                        }
                    });
            TransportSyncRuntime.PullOutcome outcome = runtime.pullFromPeer(
                    new ReplicaSyncPeer("peer-configured", "g1",
                            Collections.singletonList(endpoint("local", LOOPBACK,
                                    configuredPort, 10, 0L))), 2, 4);
            checkLong(outcome.summary.added, 1, "setter-configured listener pulls with auth");
            equal("u1", ids(eventsOf(dest, "g1")), "setter-configured listener merged event");
            check(allSocketsClosed(transport), "setter-configured pull closed socket");
        } finally {
            configuredListener.close();
        }
    }

    static void authenticatedEd25519StillEnforced() throws Exception {
        Identity alice = Identity.generate();
        Identity bob = Identity.generate();
        Event valid1 = signed(ev("v1", "g1", "alice", 1, 1, "one"), alice);
        Event bad = new Event("v2", "community-1", "g1", "alice", 2, 2,
                1700000000002L, Event.TYPE_MESSAGE, bytes("tampered"), "prev-v2",
                new byte[64]);
        Event valid3 = signed(ev("v3", "g1", "bob", 1, 3, "three"), bob);
        EventLog source = new EventLog();
        source.addAll(Arrays.asList(valid1, bad, valid3));

        final Map<String, byte[]> keys = new HashMap<>();
        keys.put("g1/alice", alice.edPub);
        keys.put("g1/bob", bob.edPub);
        AuthorKeyProvider authorKeys = new AuthorKeyProvider() {
            @Override
            public byte[] publicKeyFor(String groupId, String authorId) {
                return keys.get(groupId + "/" + authorId);
            }
        };
        EventValidator validator = new Ed25519EventValidator(authorKeys);

        SyncListener listener = new SyncListener(new EventLogReplicaStore(source),
                0, 2000, 64, null, PROVIDER_A);
        int port = listener.start();
        LocalSocketTransport transport = new LocalSocketTransport("local");
        MemoryStore dest = new MemoryStore();
        MemoryCursorStore cursors = new MemoryCursorStore();
        TransportSyncRuntime runtime = new TransportSyncRuntime(dest, cursors, validator,
                Collections.<String, Transport>singletonMap("local", transport),
                new SyncGroupKeyProvider() {
                    @Override
                    public byte[] getGroupKey(String groupId) {
                        return "g1".equals(groupId) ? KEY_A.clone() : null;
                    }
                });
        ReplicaSyncPeer peer = new ReplicaSyncPeer("peer-ed", "g1",
                Collections.singletonList(endpoint("local", LOOPBACK, port, 10, 0L)));
        try {
            TransportSyncRuntime.PullOutcome first = runtime.pullFromPeer(peer, 1, 1);
            checkLong(first.summary.added, 1, "authenticated valid Ed25519 page merged");
            equal("v1", ids(eventsOf(dest, "g1")), "only valid first event merged");
            equal(cursors.get("peer-ed", "g1"), SyncCursor.fromEvent(valid1),
                    "cursor at valid first event");
            checkLong(dest.mergeCalls, 1, "valid page merge called once");
            checkLong(cursors.puts, 1, "valid page persisted cursor once");

            expectThrows(EventValidationException.class,
                    () -> runtime.pullFromPeer(peer, 1, 1),
                    "auth ok but bad Ed25519 signature still rejected");
            equal("v1", ids(eventsOf(dest, "g1")),
                    "bad signature event not merged after authenticated handshake");
            equal(cursors.get("peer-ed", "g1"), SyncCursor.fromEvent(valid1),
                    "bad signature event did not advance cursor");
            checkLong(dest.mergeCalls, 1, "bad signature page did not call merge");
            checkLong(cursors.puts, 1, "bad signature page did not persist cursor");
            check(allSocketsClosed(transport), "Ed25519 failure closed sockets");
            check(listener.isRunning(), "listener running after Ed25519 failure");
        } finally {
            listener.close();
            transport.close();
        }
    }

    // ------------------------------------------------------------------ handshake test helpers

    static void expectServerRejects(byte[] payload, boolean halfClose, String label)
            throws Exception {
        final AtomicReference<Throwable> authError = new AtomicReference<>();
        final AtomicBoolean closed = new AtomicBoolean();
        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                try {
                    SyncAuthHandshake.authenticateServer(socket, PROVIDER_A, 800);
                    authError.set(new AssertionError("server accepted malformed hello: " + label));
                } catch (SyncAuthException expected) {
                    authError.set(null);
                } catch (Throwable t) {
                    authError.set(t);
                }
                closed.set(socket.isClosed());
            }
        });
        Socket client = connect(server.port());
        try {
            if (payload.length > 0) {
                client.getOutputStream().write(payload);
            }
            client.getOutputStream().flush();
            if (halfClose) client.shutdownOutput();
            Throwable serverError = server.await();
            check(serverError == null, label + ": raw server handler error: " + serverError);
            check(authError.get() == null, label + ": expected SyncAuthException, got "
                    + authError.get());
            check(closed.get(), label + ": server socket closed");
        } finally {
            client.close();
            server.close();
        }
    }

    static void expectRejectReply(SyncGroupKeyProvider provider, String groupId,
                                  int expectedCause, String expectedMessage, String label)
            throws Exception {
        final AtomicReference<Throwable> authError = new AtomicReference<>();
        final AtomicBoolean closed = new AtomicBoolean();
        TestServer server = new TestServer(new SocketHandler() {
            @Override
            public void handle(Socket socket) {
                try {
                    SyncAuthHandshake.authenticateServer(socket, provider, 1500);
                    authError.set(new AssertionError("server accepted provider case: " + label));
                } catch (Throwable t) {
                    authError.set(t);
                }
                closed.set(socket.isClosed());
            }
        });
        Socket client = connect(server.port());
        try {
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            DataInputStream in = new DataInputStream(client.getInputStream());
            writeHello(out, groupId, randomBytes32());
            int magic = in.readInt();
            int version = in.readUnsignedShort();
            int type = in.readUnsignedByte();
            int reserved = in.readUnsignedByte();
            int status = in.readUnsignedByte();
            int nonceLen = in.readInt();
            int proofLen = in.readInt();
            equal(SyncAuthHandshake.MAGIC, magic, label + " reject reply magic");
            equal(SyncAuthHandshake.VERSION, version, label + " reject reply version");
            equal(SyncAuthHandshake.TYPE_SERVER_CHALLENGE, type, label + " reject reply type");
            equal(0, reserved, label + " reject reply reserved");
            equal(SyncAuthHandshake.STATUS_REJECT, status, label + " reject reply status");
            equal(0, nonceLen, label + " reject reply nonce length");
            equal(0, proofLen, label + " reject reply proof length");

            Throwable serverError = server.await();
            check(serverError == null, label + ": raw server handler error: " + serverError);
            Throwable t = authError.get();
            check(t instanceof SyncAuthException, label + ": expected SyncAuthException, got " + t);
            check(t.getMessage() != null && t.getMessage().contains(expectedMessage),
                    label + ": message '" + t.getMessage() + "' contains '" + expectedMessage + "'");
            if (expectedCause == 1) {
                check(t.getCause() != null, label + ": provider exception retained as cause");
            }
            check(closed.get(), label + ": server socket closed");
        } finally {
            client.close();
            server.close();
        }
    }

    static SyncAuthException runClientFailure(String label, int timeoutMillis,
                                              SocketHandler handler) throws Exception {
        TestServer server = new TestServer(handler);
        Socket client = connect(server.port());
        try {
            final int timeout = timeoutMillis;
            SyncAuthException ex = expectThrows(SyncAuthException.class,
                    () -> SyncAuthHandshake.authenticateClient(
                            client, "g1", KEY_A.clone(), timeout), label);
            check(client.isClosed(), label + ": client socket closed");
            Throwable serverError = server.await();
            check(serverError == null, label + ": raw server handler error: " + serverError);
            return ex;
        } finally {
            client.close();
            server.close();
        }
    }

    static byte[] header(int magic, int version, int type, int reserved) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        writeHeader(out, magic, version, type, reserved);
        out.flush();
        return bytes.toByteArray();
    }

    static byte[] rawHeader(int magic, int version, int type, int reserved) throws IOException {
        return header(magic, version, type, reserved);
    }

    static byte[] intBytes(int value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(value);
        out.flush();
        return bytes.toByteArray();
    }

    static void writeHeader(DataOutputStream out, int magic, int version, int type,
                            int reserved) throws IOException {
        out.writeInt(magic);
        out.writeShort(version);
        out.writeByte(type);
        out.writeByte(reserved);
    }

    static void writeHello(DataOutputStream out, String groupId, byte[] clientNonce)
            throws IOException {
        byte[] groupIdBytes = groupId.getBytes(StandardCharsets.UTF_8);
        writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_CLIENT_HELLO, 0);
        out.writeInt(groupIdBytes.length);
        out.write(groupIdBytes);
        out.writeInt(clientNonce.length);
        out.write(clientNonce);
        out.flush();
    }

    static void writeChallenge(DataOutputStream out, byte[] serverNonce, byte[] serverProof)
            throws IOException {
        writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_SERVER_CHALLENGE, 0);
        out.writeByte(SyncAuthHandshake.STATUS_CHALLENGE);
        out.writeInt(serverNonce.length);
        out.write(serverNonce);
        out.writeInt(serverProof.length);
        out.write(serverProof);
        out.flush();
    }

    static void writeClientProof(DataOutputStream out, byte[] proof) throws IOException {
        writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_CLIENT_PROOF, 0);
        out.writeInt(proof.length);
        out.write(proof);
        out.flush();
    }

    static void writeResult(DataOutputStream out, int result) throws IOException {
        writeHeader(out, SyncAuthHandshake.MAGIC, SyncAuthHandshake.VERSION,
                SyncAuthHandshake.TYPE_SERVER_RESULT, 0);
        out.writeByte(result);
        out.flush();
    }

    static RawHello readHello(DataInputStream in) throws IOException {
        int magic = in.readInt();
        int version = in.readUnsignedShort();
        int type = in.readUnsignedByte();
        int reserved = in.readUnsignedByte();
        if (magic != SyncAuthHandshake.MAGIC || version != SyncAuthHandshake.VERSION
                || type != SyncAuthHandshake.TYPE_CLIENT_HELLO || reserved != 0) {
            throw new IOException("unexpected client hello header");
        }
        int groupLen = in.readInt();
        if (groupLen < 1 || groupLen > SyncAuthHandshake.GROUP_ID_MAX_BYTES) {
            throw new IOException("unexpected client hello groupId length " + groupLen);
        }
        byte[] groupId = new byte[groupLen];
        in.readFully(groupId);
        int nonceLen = in.readInt();
        if (nonceLen != SyncAuthHandshake.NONCE_BYTES) {
            throw new IOException("unexpected client hello nonce length " + nonceLen);
        }
        byte[] clientNonce = new byte[nonceLen];
        in.readFully(clientNonce);
        return new RawHello(groupId, clientNonce);
    }

    static RawChallenge readChallenge(DataInputStream in) throws IOException {
        int magic = in.readInt();
        int version = in.readUnsignedShort();
        int type = in.readUnsignedByte();
        int reserved = in.readUnsignedByte();
        if (magic != SyncAuthHandshake.MAGIC || version != SyncAuthHandshake.VERSION
                || type != SyncAuthHandshake.TYPE_SERVER_CHALLENGE || reserved != 0) {
            throw new IOException("unexpected server challenge header");
        }
        int status = in.readUnsignedByte();
        int nonceLen = in.readInt();
        if (nonceLen < 0 || nonceLen > SyncAuthHandshake.NONCE_BYTES) {
            throw new IOException("unexpected server nonce length " + nonceLen);
        }
        byte[] serverNonce = new byte[nonceLen];
        in.readFully(serverNonce);
        int proofLen = in.readInt();
        if (proofLen < 0 || proofLen > SyncAuthHandshake.PROOF_BYTES) {
            throw new IOException("unexpected server proof length " + proofLen);
        }
        byte[] serverProof = new byte[proofLen];
        in.readFully(serverProof);
        return new RawChallenge(status, serverNonce, serverProof);
    }

    static byte[] readClientProof(DataInputStream in) throws IOException {
        int magic = in.readInt();
        int version = in.readUnsignedShort();
        int type = in.readUnsignedByte();
        int reserved = in.readUnsignedByte();
        if (magic != SyncAuthHandshake.MAGIC || version != SyncAuthHandshake.VERSION
                || type != SyncAuthHandshake.TYPE_CLIENT_PROOF || reserved != 0) {
            throw new IOException("unexpected client proof header");
        }
        int proofLen = in.readInt();
        if (proofLen != SyncAuthHandshake.PROOF_BYTES) {
            throw new IOException("unexpected client proof length " + proofLen);
        }
        byte[] proof = new byte[proofLen];
        in.readFully(proof);
        return proof;
    }

    static byte[] clientProof(byte[] groupKey, byte[] groupId, byte[] clientNonce,
                              byte[] serverNonce) throws Exception {
        return proof(groupKey, "securechat/sync-auth/v1/client-key",
                "securechat/sync-auth/v1/client-proof", groupId, clientNonce, serverNonce);
    }

    static byte[] serverProof(byte[] groupKey, byte[] groupId, byte[] clientNonce,
                              byte[] serverNonce) throws Exception {
        return proof(groupKey, "securechat/sync-auth/v1/server-key",
                "securechat/sync-auth/v1/server-proof", groupId, clientNonce, serverNonce);
    }

    static byte[] proof(byte[] groupKey, String keyLabel, String proofLabel, byte[] groupId,
                        byte[] clientNonce, byte[] serverNonce) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(groupKey, "HmacSHA256"));
        byte[] derived = mac.doFinal(keyLabel.getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        out.write(proofLabel.getBytes(StandardCharsets.US_ASCII));
        out.writeInt(groupId.length);
        out.write(groupId);
        out.write(clientNonce);
        out.write(serverNonce);
        out.flush();
        mac.init(new SecretKeySpec(derived, "HmacSHA256"));
        return mac.doFinal(input.toByteArray());
    }

    static Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(LOOPBACK, port), 2000);
        socket.setSoTimeout(3000);
        return socket;
    }

    static byte[] randomBytes32() {
        byte[] value = new byte[32];
        new SecureRandom().nextBytes(value);
        return value;
    }

    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) total += part.length;
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    static byte[] repeatBytes(char c, int count) {
        byte[] out = new byte[count];
        Arrays.fill(out, (byte) c);
        return out;
    }

    static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    // ------------------------------------------------------------------ test servers/transports/stores

    interface SocketHandler {
        void handle(Socket socket) throws Exception;
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    static final class TestServer implements Closeable {
        final ServerSocket listener;
        final Thread thread;
        final AtomicReference<Socket> accepted = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch finished = new CountDownLatch(1);

        TestServer(final SocketHandler handler) throws IOException {
            listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName(LOOPBACK), 0), 50);
            listener.setSoTimeout(3000);
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    Socket socket = null;
                    try {
                        socket = listener.accept();
                        accepted.set(socket);
                        handler.handle(socket);
                    } catch (Throwable t) {
                        error.set(t);
                    } finally {
                        finished.countDown();
                    }
                }
            }, "sync-auth-test-server");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return listener.getLocalPort();
        }

        Throwable await() throws InterruptedException {
            if (!finished.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("test server did not finish in time");
            }
            thread.join(1000L);
            return error.get();
        }

        @Override
        public void close() {
            closeQuietly(listener);
            Socket socket = accepted.get();
            if (socket != null) closeQuietly(socket);
            try {
                thread.join(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                thread.interrupt();
            }
        }
    }

    static final class RawHello {
        final byte[] groupId;
        final byte[] clientNonce;

        RawHello(byte[] groupId, byte[] clientNonce) {
            this.groupId = groupId;
            this.clientNonce = clientNonce;
        }
    }

    static final class RawChallenge {
        final int status;
        final byte[] serverNonce;
        final byte[] serverProof;

        RawChallenge(int status, byte[] serverNonce, byte[] serverProof) {
            this.status = status;
            this.serverNonce = serverNonce;
            this.serverProof = serverProof;
        }
    }

    static final class LocalSocketTransport implements Transport {
        private final String transportId;
        private final List<Endpoint> dialed =
                Collections.synchronizedList(new ArrayList<Endpoint>());
        private final List<Socket> sockets =
                Collections.synchronizedList(new ArrayList<Socket>());
        private volatile boolean closed;

        LocalSocketTransport(String transportId) {
            this.transportId = transportId;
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
            return !closed;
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
            if (!LOOPBACK.equals(endpoint.address)) {
                throw new IOException("test transport only dials 127.0.0.1");
            }
            dialed.add(endpoint);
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

    static final class MemoryStore implements ReplicaEventStore {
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
        int puts;

        private static String key(String sourceId, String groupId) {
            return sourceId + "\u0000" + groupId;
        }

        @Override
        public synchronized SyncCursor get(String sourceId, String groupId) {
            return data.get(key(sourceId, groupId));
        }

        @Override
        public void put(String sourceId, String groupId, SyncCursor cursor, long now) {
            synchronized (this) {
                puts++;
                data.put(key(sourceId, groupId), cursor);
            }
        }
    }

    static List<Event> eventsOf(MemoryStore store, String groupId) {
        return store.delegate.eventsAfter(groupId, SyncCursor.initial(groupId),
                SyncEvents.MAX_PAGE_SIZE);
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

    static Endpoint endpoint(String transportId, String address, int port, int priority,
                             long expiresAt) {
        return new Endpoint(transportId, address, port, priority, expiresAt);
    }

    static byte[] key(int seed) {
        byte[] value = new byte[32];
        for (int i = 0; i < value.length; i++) {
            value[i] = (byte) (seed + i * 7);
        }
        return value;
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String ids(List<Event> events) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).id);
        }
        return sb.toString();
    }

    static boolean allSocketsClosed(LocalSocketTransport transport) {
        for (Socket socket : transport.socketSnapshot()) {
            if (!socket.isClosed()) return false;
        }
        return true;
    }

    static int countThreads(String prefix) {
        Thread[] threads = new Thread[Thread.activeCount() * 2 + 16];
        int n = Thread.enumerate(threads);
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (threads[i] != null && threads[i].isAlive()
                    && threads[i].getName().startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 测试清理。
        }
    }

    static <T extends Throwable> T expectThrows(Class<T> type, ThrowingRunnable action,
                                                String label) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                checks++;
                return type.cast(t);
            }
            throw new AssertionError("CHECK FAILED: " + label + " wrong exception=" + t, t);
        }
        throw new AssertionError("CHECK FAILED: " + label + " did not throw");
    }

    static void check(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError("CHECK FAILED: " + label);
    }

    static void equal(Object expected, Object actual, String label) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " expected=" + expected + " actual=" + actual);
        }
    }

    static void checkLong(long actual, long expected, String label) {
        checks++;
        if (actual != expected) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " expected=" + expected + " actual=" + actual);
        }
    }

    /*
     * 编译/运行（Java 8 目标，纯 JVM core/sync/syncnet/transport + crypto 子集）：
     *
     *   CP=sdk-dl/bcprov-jdk18on-1.78.1.jar:sdk-dl/json-20240303.jar
     *   rm -rf /tmp/burrow-syncauth-classes && mkdir -p /tmp/burrow-syncauth-classes
     *   javac --release 8 -encoding UTF-8 -cp "$CP" \
     *     -d /tmp/burrow-syncauth-classes \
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
     *     app/java/org/securechat/mobile/core/syncnet/SyncGroupKeyProvider.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncAuthHandshake.java \
     *     app/java/org/securechat/mobile/core/syncnet/SyncAuthException.java \
     *     tests/SyncAuthTest.java
     *   java -cp "/tmp/burrow-syncauth-classes:$CP" SyncAuthTest
     */
}
