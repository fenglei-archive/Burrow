package org.securechat.mobile.core.syncnet;

import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 复制同步端点的基于群密钥的挑战-响应握手认证。
 *
 * <p><b>安全目标：</b>只有持有该 groupId 的 32 字节群密钥的成员才能与同步端点
 * 建立可用的 SyncWire 会话，从而避免任意拿到 onion 地址的人拉取事件元数据/事件。
 * 握手只在线路上发送随机 nonce 和 HMAC proof，不发送群密钥或派生密钥。</p>
 *
 * <p><b>握手格式（全部大端，无额外缓冲；字段带严格长度校验）：</b></p>
 * <pre>
 * 1. ClientHello    : int MAGIC(0x42554131) | short VERSION(1) | byte TYPE(1) | byte 0
 *                     | int groupIdLen(1..512) | groupId(UTF-8)
 *                     | int clientNonceLen(32) | clientNonce(32)
 * 2. ServerChallenge: int MAGIC | short VERSION | byte TYPE(2) | byte 0 | byte status
 *                     | int nonceLen | serverNonce | int proofLen | serverProof
 *                     status=0 挑战：nonceLen=32，proofLen=32；
 *                     status=1 拒绝：nonceLen=0，proofLen=0。
 * 3. ClientProof    : int MAGIC | short VERSION | byte TYPE(3) | byte 0
 *                     | int proofLen(32) | clientProof(32)
 * 4. ServerResult   : int MAGIC | short VERSION | byte TYPE(4) | byte 0 | byte status
 *                     status=0 成功，status=1 拒绝。
 * </pre>
 *
 * <p><b>密钥与 proof：</b></p>
 * <pre>
 * clientKey = HMAC-SHA256(groupKey, "securechat/sync-auth/v1/client-key")
 * serverKey = HMAC-SHA256(groupKey, "securechat/sync-auth/v1/server-key")
 * clientProof = HMAC-SHA256(clientKey,
 *     "securechat/sync-auth/v1/client-proof" || uint32(len(groupId)) || groupId
 *     || clientNonce || serverNonce)
 * serverProof = HMAC-SHA256(serverKey,
 *     "securechat/sync-auth/v1/server-proof" || uint32(len(groupId)) || groupId
 *     || clientNonce || serverNonce)
 * </pre>
 * 群密钥只作为 HMAC 输入派生两个用途隔离的认证密钥；群密钥本身不参与任何
 * 线路消息。服务端用 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比较
 * proof，客户端也校验服务端 proof（双向认证）。nonce 每次握手由
 * {@link SecureRandom} 生成 32 字节，客户端不接受旧 transcript 的重放。</p>
 *
 * <p><b>流与资源约定：</b>握手直接使用 {@link Socket#getInputStream()} 与
 * {@link Socket#getOutputStream()} 的原始流，只按字段精确长度读取，不使用
 * BufferedInputStream/带预读的包装，因此握手成功后同一 Socket 上剩余的字节
 * 完整留给后续 {@link SyncWire} 的 DataInput/Output（{@link ReplicaSyncClient}/
 * {@link ReplicaSyncServer} 会各自构造自己的缓冲流）。成功时 Socket 保持打开并
 * 恢复握手前的 SO_TIMEOUT，所有权仍归调用方；任何失败（格式/长度非法、拒绝、
 * proof 不匹配、EOF、超时、底层 I/O 失败、密钥缺失）都会关闭 Socket 并抛出
 * {@link SyncAuthException}（IOException 子类）。认证成功不代表事件可信：
 * 事件签名/作者链仍需由调用方的 {@link EventValidator}（例如
 * {@link Ed25519EventValidator}）独立校验。</p>
 *
 * <p><b>超时：</b>timeoutMillis 是整次握手读取阶段的总期限（不是每次 read
 * 重新计时），通过读前把剩余时间写入 SO_TIMEOUT 实现；到期抛
 * {@link SyncAuthException} 并关闭 Socket。写操作使用平台默认的阻塞语义。</p>
 *
 * <p><b>并发：</b>本类无可变共享状态；静态 SecureRandom 线程安全。每个
 * Socket 同一时刻只允许一个线程做握手（调用方保证）。</p>
 */
public final class SyncAuthHandshake {
    /**
     * 握手魔数 "BUA1"（Burrow Auth v1）。刻意不同于 {@link SyncWire#MAGIC}，
     * 避免未认证的 SyncWire 请求被误当作握手消息（跨协议混淆）。
     */
    public static final int MAGIC = 0x42554131;
    /** 握手协议版本。 */
    public static final int VERSION = 1;
    /** 群密钥长度（字节）。 */
    public static final int GROUP_KEY_BYTES = 32;
    /** groupId UTF-8 编码后的最大长度（字节）。 */
    public static final int GROUP_ID_MAX_BYTES = 512;
    /** nonce 长度（字节）。 */
    public static final int NONCE_BYTES = 32;
    /** HMAC-SHA256 proof 长度（字节）。 */
    public static final int PROOF_BYTES = 32;

    public static final int TYPE_CLIENT_HELLO = 1;
    public static final int TYPE_SERVER_CHALLENGE = 2;
    public static final int TYPE_CLIENT_PROOF = 3;
    public static final int TYPE_SERVER_RESULT = 4;

    public static final int STATUS_CHALLENGE = 0;
    public static final int STATUS_REJECT = 1;
    public static final int RESULT_OK = 0;
    public static final int RESULT_REJECT = 1;

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final byte[] CLIENT_KEY_LABEL =
            "securechat/sync-auth/v1/client-key".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SERVER_KEY_LABEL =
            "securechat/sync-auth/v1/server-key".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CLIENT_PROOF_CONTEXT =
            "securechat/sync-auth/v1/client-proof".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SERVER_PROOF_CONTEXT =
            "securechat/sync-auth/v1/server-proof".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();

    private SyncAuthHandshake() {}

    /**
     * 客户端完成握手（验证服务端 proof，发送自己的 proof，等待成功结果）。
     *
     * @throws IllegalArgumentException 本地参数非法（null/未连接 Socket、非法
     *                                  groupId、群密钥不是 32 字节、timeout < 1）
     * @throws IOException              握手失败；抛出时 Socket 已被关闭
     */
    public static void authenticateClient(Socket socket, String groupId, byte[] groupKey,
                                          int timeoutMillis) throws IOException {
        requireSocket(socket);
        byte[] groupIdBytes = encodeGroupId(groupId);
        if (groupKey == null || groupKey.length != GROUP_KEY_BYTES) {
            throw new IllegalArgumentException("groupKey must be exactly 32 bytes");
        }
        requireTimeout(timeoutMillis);

        int previousTimeout;
        try {
            previousTimeout = socket.getSoTimeout();
            socket.setSoTimeout(timeoutMillis);
        } catch (IOException e) {
            closeQuietly(socket);
            throw new SyncAuthException("sync authentication setup failed", e);
        }
        byte[] keyCopy = groupKey.clone();
        try {
            runClient(socket, groupIdBytes, keyCopy, timeoutMillis);
            socket.setSoTimeout(previousTimeout);
        } catch (IOException e) {
            closeQuietly(socket);
            throw asAuthException(e, "client");
        } catch (RuntimeException e) {
            closeQuietly(socket);
            throw new SyncAuthException("sync authentication failed during client handshake", e);
        } finally {
            Arrays.fill(keyCopy, (byte) 0);
        }
    }

    /**
     * 服务端完成握手：读取 ClientHello、按 provider 查群密钥、发送随机
     * serverNonce/serverProof、常量时间校验 clientProof、返回 OK/拒绝。
     *
     * @throws IllegalArgumentException 本地参数非法（null/未连接 Socket、
     *                                  provider 为 null、timeout < 1）
     * @throws IOException              握手失败（未知群/密钥缺失、格式/长度非法、
     *                                  proof 不匹配、EOF、超时等）；抛出时 Socket
     *                                  已被关闭
     */
    public static void authenticateServer(Socket socket, SyncGroupKeyProvider provider,
                                          int timeoutMillis) throws IOException {
        requireSocket(socket);
        if (provider == null) throw new IllegalArgumentException("provider");
        requireTimeout(timeoutMillis);

        int previousTimeout;
        try {
            previousTimeout = socket.getSoTimeout();
            socket.setSoTimeout(timeoutMillis);
        } catch (IOException e) {
            closeQuietly(socket);
            throw new SyncAuthException("sync authentication setup failed", e);
        }
        try {
            runServer(socket, provider, timeoutMillis);
            socket.setSoTimeout(previousTimeout);
        } catch (IOException e) {
            closeQuietly(socket);
            throw asAuthException(e, "server");
        } catch (RuntimeException e) {
            closeQuietly(socket);
            throw new SyncAuthException("sync authentication failed during server handshake", e);
        }
    }

    // ------------------------------------------------------------------ client

    private static void runClient(Socket socket, byte[] groupIdBytes, byte[] groupKey,
                                  int timeoutMillis) throws IOException {
        DeadlineInput in = new DeadlineInput(socket, timeoutMillis);
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        byte[] clientNonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(clientNonce);
        byte[] clientKey = null;
        byte[] serverKey = null;
        try {
            try {
                clientKey = deriveKey(groupKey, CLIENT_KEY_LABEL);
                serverKey = deriveKey(groupKey, SERVER_KEY_LABEL);
            } catch (GeneralSecurityException e) {
                throw new SyncAuthException("sync authentication crypto unavailable", e);
            }

            writeHeader(out, TYPE_CLIENT_HELLO);
            out.writeInt(groupIdBytes.length);
            out.write(groupIdBytes);
            out.writeInt(NONCE_BYTES);
            out.write(clientNonce);
            out.flush();

            readHeader(in, TYPE_SERVER_CHALLENGE);
            int status = in.readUnsignedByte();
            if (status == STATUS_REJECT) {
                int nonceLen = in.readInt();
                int proofLen = in.readInt();
                if (nonceLen != 0 || proofLen != 0) {
                    throw new SyncAuthException("invalid server rejection message");
                }
                throw new SyncAuthException("sync authentication rejected by server");
            }
            if (status != STATUS_CHALLENGE) {
                throw new SyncAuthException("invalid server challenge status " + status);
            }
            byte[] serverNonce = readFixed(in, NONCE_BYTES);
            byte[] serverProof = readFixed(in, PROOF_BYTES);

            byte[] expectedServerProof;
            try {
                expectedServerProof = hmac(serverKey, proofInput(
                        SERVER_PROOF_CONTEXT, groupIdBytes, clientNonce, serverNonce));
            } catch (GeneralSecurityException e) {
                throw new SyncAuthException("sync authentication crypto unavailable", e);
            }
            if (!MessageDigest.isEqual(expectedServerProof, serverProof)) {
                closeQuietly(socket);
                throw new SyncAuthException("server authentication failed");
            }

            byte[] clientProof;
            try {
                clientProof = hmac(clientKey, proofInput(
                        CLIENT_PROOF_CONTEXT, groupIdBytes, clientNonce, serverNonce));
            } catch (GeneralSecurityException e) {
                throw new SyncAuthException("sync authentication crypto unavailable", e);
            }
            writeHeader(out, TYPE_CLIENT_PROOF);
            out.writeInt(PROOF_BYTES);
            out.write(clientProof);
            out.flush();

            readHeader(in, TYPE_SERVER_RESULT);
            int result = in.readUnsignedByte();
            if (result != RESULT_OK) {
                throw new SyncAuthException("sync authentication rejected by server");
            }
        } finally {
            wipe(clientKey);
            wipe(serverKey);
        }
    }

    // ------------------------------------------------------------------ server

    private static void runServer(Socket socket, SyncGroupKeyProvider provider,
                                  int timeoutMillis) throws IOException {
        DeadlineInput in = new DeadlineInput(socket, timeoutMillis);
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        readHeader(in, TYPE_CLIENT_HELLO);
        byte[] groupIdBytes = readGroupIdBytes(in);
        String groupId = decodeGroupId(groupIdBytes);
        byte[] clientNonce = readFixed(in, NONCE_BYTES);

        byte[] groupKey = null;
        byte[] clientKey = null;
        byte[] serverKey = null;
        try {
            try {
                byte[] provided = provider.getGroupKey(groupId);
                if (provided != null && provided.length == GROUP_KEY_BYTES) {
                    groupKey = provided.clone();
                }
            } catch (RuntimeException e) {
                writeRejectChallenge(out);
                throw new SyncAuthException("group key lookup failed", e);
            }
            if (groupKey == null) {
                writeRejectChallenge(out);
                throw new SyncAuthException("unknown group or missing group key");
            }
            try {
                clientKey = deriveKey(groupKey, CLIENT_KEY_LABEL);
                serverKey = deriveKey(groupKey, SERVER_KEY_LABEL);
            } catch (GeneralSecurityException e) {
                throw new SyncAuthException("sync authentication crypto unavailable", e);
            }

            byte[] serverNonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(serverNonce);
            byte[] serverProof;
            try {
                serverProof = hmac(serverKey, proofInput(
                        SERVER_PROOF_CONTEXT, groupIdBytes, clientNonce, serverNonce));
            } catch (GeneralSecurityException e) {
                throw new SyncAuthException("sync authentication crypto unavailable", e);
            }
            writeHeader(out, TYPE_SERVER_CHALLENGE);
            out.writeByte(STATUS_CHALLENGE);
            out.writeInt(NONCE_BYTES);
            out.write(serverNonce);
            out.writeInt(PROOF_BYTES);
            out.write(serverProof);
            out.flush();

            readHeader(in, TYPE_CLIENT_PROOF);
            byte[] clientProof = readFixed(in, PROOF_BYTES);
            byte[] expectedClientProof;
            try {
                expectedClientProof = hmac(clientKey, proofInput(
                        CLIENT_PROOF_CONTEXT, groupIdBytes, clientNonce, serverNonce));
            } catch (GeneralSecurityException e) {
                throw new SyncAuthException("sync authentication crypto unavailable", e);
            }
            if (!MessageDigest.isEqual(expectedClientProof, clientProof)) {
                writeResult(out, RESULT_REJECT);
                throw new SyncAuthException("client authentication failed");
            }
            writeResult(out, RESULT_OK);
        } finally {
            wipe(groupKey);
            wipe(clientKey);
            wipe(serverKey);
        }
    }

    // ------------------------------------------------------------------ wire helpers

    private static void writeHeader(DataOutputStream out, int type) throws IOException {
        out.writeInt(MAGIC);
        out.writeShort(VERSION);
        out.writeByte(type);
        out.writeByte(0);
    }

    private static void writeRejectChallenge(DataOutputStream out) throws IOException {
        writeHeader(out, TYPE_SERVER_CHALLENGE);
        out.writeByte(STATUS_REJECT);
        out.writeInt(0);
        out.writeInt(0);
        out.flush();
    }

    private static void writeResult(DataOutputStream out, int result) throws IOException {
        writeHeader(out, TYPE_SERVER_RESULT);
        out.writeByte(result);
        out.flush();
    }

    private static void readHeader(DeadlineInput in, int expectedType) throws IOException {
        int magic = in.readInt();
        int version = in.readUnsignedShort();
        int type = in.readUnsignedByte();
        int reserved = in.readUnsignedByte();
        if (magic != MAGIC) {
            throw new SyncAuthException("bad sync authentication magic");
        }
        if (version != VERSION) {
            throw new SyncAuthException("unsupported sync authentication version " + version);
        }
        if (type != expectedType) {
            throw new SyncAuthException("unexpected sync authentication message type " + type);
        }
        if (reserved != 0) {
            throw new SyncAuthException("invalid sync authentication reserved byte");
        }
    }

    private static byte[] readGroupIdBytes(DeadlineInput in) throws IOException {
        int length = in.readInt();
        if (length < 1 || length > GROUP_ID_MAX_BYTES) {
            throw new SyncAuthException("invalid groupId length " + length);
        }
        return in.readBytes(length);
    }

    private static byte[] readFixed(DeadlineInput in, int expected) throws IOException {
        int length = in.readInt();
        if (length != expected) {
            throw new SyncAuthException("invalid handshake field length " + length);
        }
        return in.readBytes(expected);
    }

    // ------------------------------------------------------------------ text/crypto helpers

    private static byte[] encodeGroupId(String groupId) {
        if (groupId == null || groupId.trim().isEmpty()) {
            throw new IllegalArgumentException("groupId");
        }
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        byte[] bytes;
        try {
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(groupId));
            bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("groupId is not valid UTF-16", e);
        }
        if (bytes.length > GROUP_ID_MAX_BYTES) {
            throw new IllegalArgumentException(
                    "groupId exceeds " + GROUP_ID_MAX_BYTES + " UTF-8 bytes");
        }
        return bytes;
    }

    private static String decodeGroupId(byte[] bytes) throws SyncAuthException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String groupId;
        try {
            groupId = decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new SyncAuthException("invalid groupId encoding", e);
        }
        if (groupId.trim().isEmpty()) {
            throw new SyncAuthException("invalid groupId");
        }
        return groupId;
    }

    private static byte[] deriveKey(byte[] groupKey, byte[] label)
            throws GeneralSecurityException {
        return hmac(groupKey, label);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        mac.init(new SecretKeySpec(key, HMAC_SHA256));
        return mac.doFinal(data);
    }

    private static byte[] proofInput(byte[] context, byte[] groupId,
                                     byte[] clientNonce, byte[] serverNonce) {
        int total = context.length + 4 + groupId.length
                + clientNonce.length + serverNonce.length;
        byte[] out = new byte[total];
        int offset = 0;
        System.arraycopy(context, 0, out, offset, context.length);
        offset += context.length;
        out[offset++] = (byte) (groupId.length >>> 24);
        out[offset++] = (byte) (groupId.length >>> 16);
        out[offset++] = (byte) (groupId.length >>> 8);
        out[offset++] = (byte) groupId.length;
        System.arraycopy(groupId, 0, out, offset, groupId.length);
        offset += groupId.length;
        System.arraycopy(clientNonce, 0, out, offset, clientNonce.length);
        offset += clientNonce.length;
        System.arraycopy(serverNonce, 0, out, offset, serverNonce.length);
        return out;
    }

    // ------------------------------------------------------------------ validation/io helpers

    private static void requireSocket(Socket socket) {
        if (socket == null) throw new IllegalArgumentException("socket");
        if (socket.isClosed() || !socket.isConnected()) {
            throw new IllegalArgumentException("socket must be connected and open");
        }
    }

    private static void requireTimeout(int timeoutMillis) {
        if (timeoutMillis < 1) {
            throw new IllegalArgumentException("timeoutMillis must be >= 1");
        }
    }

    private static SyncAuthException asAuthException(IOException e, String side) {
        if (e instanceof SyncAuthException) return (SyncAuthException) e;
        if (e instanceof SocketTimeoutException) {
            return new SyncAuthException(
                    "sync authentication timed out during " + side + " handshake", e);
        }
        if (e instanceof EOFException) {
            return new SyncAuthException("unexpected EOF during sync authentication", e);
        }
        return new SyncAuthException(
                "sync authentication failed during " + side + " handshake", e);
    }

    private static void wipe(byte[] value) {
        if (value != null) Arrays.fill(value, (byte) 0);
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // 关闭阶段的异常不覆盖原始握手结果。
        }
    }

    /**
     * 直接包装原始 InputStream 的精确长度读取器，并把每次阻塞读的 SO_TIMEOUT
     * 设置为握手总期限的剩余时间；不使用缓冲，因此不会预读握手后的同步帧。
     */
    private static final class DeadlineInput {
        private final Socket socket;
        private final InputStream in;
        private final long deadlineNanos;

        DeadlineInput(Socket socket, int timeoutMillis) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.deadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos((long) timeoutMillis);
        }

        private int remainingMillis() throws IOException {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                throw new SyncAuthException("sync authentication timed out");
            }
            long millis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
            if (millis < 1L) millis = 1L;
            return millis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) millis;
        }

        void readFully(byte[] buffer, int offset, int length) throws IOException {
            while (length > 0) {
                socket.setSoTimeout(remainingMillis());
                int read = in.read(buffer, offset, length);
                if (read < 0) {
                    throw new EOFException("unexpected EOF during sync authentication");
                }
                if (read == 0) continue;
                offset += read;
                length -= read;
            }
        }

        byte[] readBytes(int length) throws IOException {
            byte[] value = new byte[length];
            readFully(value, 0, length);
            return value;
        }

        int readUnsignedByte() throws IOException {
            return readBytes(1)[0] & 0xFF;
        }

        int readUnsignedShort() throws IOException {
            byte[] b = readBytes(2);
            return ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
        }

        int readInt() throws IOException {
            byte[] b = readBytes(4);
            return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16)
                    | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        }
    }
}
