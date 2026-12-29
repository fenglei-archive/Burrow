package org.securechat.mobile.core.syncnet;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventOrdering;
import org.securechat.mobile.core.sync.SyncCursor;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * Burrow 复制同步拉取协议 v1 的编解码器。
 *
 * <h3>帧格式（全部大端）</h3>
 * <pre>
 * int  magic       = 0x42555257 ("BURW")
 * short version    = 1
 * byte type        = 1 请求 / 2 响应
 * byte flags       = 0（v1 必须为 0）
 * int  bodyLength  = 后续 body 字节数，0..MAX_BODY_BYTES
 * byte[bodyLength] body
 * </pre>
 *
 * <p>一个请求帧对应一个响应帧，帧严格按顺序排列；同一条 TCP/Socket 连接上可以
 * 连续交换多对帧，直到一方关闭、超时或超过连接级请求数上限。帧是自定界的，
 * 解码器绝不根据未经验证的长度分配内存。</p>
 *
 * <h3>请求体</h3>
 * <pre>
 * string groupId
 * long   cursor.lamport
 * string cursor.authorId
 * string cursor.id
 * int    limit                  1..SyncEvents.MAX_PAGE_SIZE
 * </pre>
 * 游标起点编码为 lamport=0、authorId=""/id=""，解码为
 * {@code SyncCursor.initial(groupId)}；其余组合必须能由 SyncCursor.of 构造。
 *
 * <h3>响应体</h3>
 * <pre>
 * byte   status                 0 OK / 1 BAD_REQUEST / 2 LIMIT_EXCEEDED / 3 INTERNAL_ERROR
 * string errorMessage           非 OK 时非空；OK 时为空
 * int    eventCount             0..MAX_EVENTS_PER_FRAME；非 OK 时必须为 0
 * Event[eventCount]
 * </pre>
 * 事件字段顺序：id、communityId、groupId、authorId、authorSeq、lamport、timestamp、
 * type、payload、prevHash、signature。字符串是 int 字节长度 + 严格 UTF-8；
 * payload/signature 是 int 字节长度 + 原始字节。NULL 字符串写成空字符串，
 * 解码后所有字段都必须通过 Event 构造校验，且 lamport 必须非负。
 *
 * <h3>上限与错误</h3>
 * <ul>
 *   <li>单帧（含 12 字节头）最多 {@link #MAX_FRAME_BYTES}；</li>
 *   <li>字符串最多 {@link #MAX_STRING_BYTES} 字节，payload 最多
 *       {@link #MAX_PAYLOAD_BYTES}，signature 最多 {@link #MAX_SIGNATURE_BYTES}；</li>
 *   <li>单帧事件数最多 {@link #MAX_EVENTS_PER_FRAME}（等于 SyncEvents.MAX_PAGE_SIZE）；</li>
 *   <li>连接级请求帧上限由服务端/客户端配置（硬上限
 *       {@link #MAX_REQUESTS_PER_CONNECTION}），每请求至多一响应，因此总帧数有界。</li>
 * </ul>
 *
 * <p>未知版本、坏魔数、超长/负长度、截断帧属于不可恢复的帧错误，抛出
 * {@link SyncWireException} 后连接必须关闭；版本 v1 内字段非法但帧已完整读入的
 * 错误标记为 recoverable，服务端可回错误响应后继续。超限字段/帧从不静默截断，
 * 一律抛 {@link SyncWireException}（status 为 LIMIT_EXCEEDED 或 PROTOCOL_ERROR）。</p>
 *
 * <p>本类只负责结构校验，不验证签名、不验证 prevHash 链，也不合并事件；验签和
 * merge 由调用方完成。写入方法会 flush 输出流；读取方法的 EOF 仅在帧边界之间
 * 表现为 {@link EOFException}，帧内截断会变成 SyncWireException。</p>
 *
 * <p><b>资源与超时：</b>SyncWire 不打开、也不关闭任何 Socket/流。直接调用本类
 * 的代码必须给底层输入流设置读超时（例如已连接 Socket 的 SO_TIMEOUT），否则对端
 * 只发半帧后停住时，readFully 会在协议上限内一直等待；ReplicaSyncServer 和
 * ReplicaSyncClient 会负责设置超时与关闭所有权明确的 Socket。</p>
 */
public final class SyncWire {
    /** 帧魔数 "BURW"（Burrow Replication Wire）。 */
    public static final int MAGIC = 0x42555257;
    public static final short VERSION = 1;
    public static final int TYPE_REQUEST = 1;
    public static final int TYPE_RESPONSE = 2;
    public static final int HEADER_BYTES = 12;

    /** 单帧上限（含 12 字节帧头）。 */
    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;
    public static final int MAX_BODY_BYTES = MAX_FRAME_BYTES - HEADER_BYTES;
    public static final int MAX_STRING_BYTES = 64 * 1024;
    public static final int MAX_PAYLOAD_BYTES = 1024 * 1024;
    public static final int MAX_SIGNATURE_BYTES = 16 * 1024;
    public static final int MAX_EVENTS_PER_FRAME = SyncEvents.MAX_PAGE_SIZE;

    /** 单连接可处理的请求硬上限；每请求至多一响应，总帧数至多 2x。 */
    public static final int MAX_REQUESTS_PER_CONNECTION = 1024;
    public static final int DEFAULT_MAX_REQUESTS_PER_CONNECTION = 256;
    public static final int DEFAULT_TIMEOUT_MILLIS = 10_000;

    public static final int STATUS_OK = 0;
    public static final int STATUS_BAD_REQUEST = 1;
    public static final int STATUS_LIMIT_EXCEEDED = 2;
    public static final int STATUS_INTERNAL_ERROR = 3;
    /**
     * 仅本地使用：客户端解出的响应结构非法、帧错误或本地校验失败。
     * 服务端不会在线上发送该状态；线上错误状态只有 OK/BAD_REQUEST/LIMIT_EXCEEDED/INTERNAL_ERROR。
     */
    public static final int STATUS_PROTOCOL_ERROR = 4;

    private SyncWire() {}

    /** 一次拉取请求。构造时进行本地校验，失败抛 IllegalArgumentException。 */
    public static final class Request {
        public final String groupId;
        public final SyncCursor cursor;
        public final int limit;

        public Request(String groupId, SyncCursor cursor, int limit) {
            requireText(groupId, "groupId");
            if (cursor == null) throw new IllegalArgumentException("cursor");
            if (!groupId.equals(cursor.groupId)) {
                throw new IllegalArgumentException("cursor group does not match groupId");
            }
            if (limit < 1 || limit > SyncEvents.MAX_PAGE_SIZE) {
                throw new IllegalArgumentException("limit must be 1.." + SyncEvents.MAX_PAGE_SIZE);
            }
            this.groupId = groupId;
            this.cursor = cursor;
            this.limit = limit;
        }
    }

    /** 一次拉取响应。status 不是 OK 时 events 必须为空；OK 时 error 必须为空。 */
    public static final class Response {
        public final int status;
        public final String error;
        public final List<Event> events;

        public Response(int status, String error, List<Event> events) {
            if (!isWireStatus(status)) {
                throw new IllegalArgumentException("status must be one of OK/BAD_REQUEST/LIMIT_EXCEEDED/INTERNAL_ERROR");
            }
            if (status == STATUS_OK) {
                if (error != null && !error.isEmpty()) {
                    throw new IllegalArgumentException("OK response must not carry an error message");
                }
                if (events == null) throw new IllegalArgumentException("events");
            } else {
                if (error == null) throw new IllegalArgumentException("error");
                if (events != null && !events.isEmpty()) {
                    throw new IllegalArgumentException("error response must not carry events");
                }
            }
            List<Event> copy = new ArrayList<>();
            if (events != null) {
                for (Event event : events) {
                    if (event == null) throw new IllegalArgumentException("null event");
                    copy.add(event);
                }
            }
            this.status = status;
            this.error = error == null ? "" : error;
            this.events = Collections.unmodifiableList(copy);
        }

        public static Response ok(List<Event> events) {
            return new Response(STATUS_OK, "", events);
        }

        public static Response error(int status, String message) {
            if (status == STATUS_OK) throw new IllegalArgumentException("error status expected");
            return new Response(status, message == null ? "" : message,
                    Collections.<Event>emptyList());
        }
    }

    /**
     * 写一个完整请求帧并 flush。编码失败时在写出任何帧字节前抛出
     * SyncWireException（例如字符串/帧超限）。
     */
    public static void writeRequest(DataOutputStream out, Request request) throws IOException {
        if (out == null) throw new IllegalArgumentException("out");
        if (request == null) throw new IllegalArgumentException("request");
        writeFrame(out, TYPE_REQUEST, encodeRequestBody(request));
    }

    /**
     * 从流中读一个请求帧。干净的帧间 EOF 抛 EOFException；帧内截断、未知版本/
     * 魔数、超长长度抛不可恢复 SyncWireException；字段非法但帧已读完抛可恢复
     * SyncWireException（status 为 BAD_REQUEST 或 LIMIT_EXCEEDED）。
     */
    public static Request readRequest(DataInputStream in) throws IOException {
        if (in == null) throw new IllegalArgumentException("in");
        Frame frame = readFrame(in);
        if (frame.flags != 0) {
            throw new SyncWireException(STATUS_BAD_REQUEST,
                    "unsupported frame flags " + frame.flags, true);
        }
        if (frame.type != TYPE_REQUEST) {
            throw new SyncWireException(STATUS_BAD_REQUEST,
                    "expected request frame, got type " + frame.type, true);
        }
        DataInputStream body = new DataInputStream(new ByteArrayInputStream(frame.body));
        try {
            String groupId = readString(body, STATUS_BAD_REQUEST, STATUS_LIMIT_EXCEEDED);
            if (groupId.trim().isEmpty()) {
                throw new SyncWireException(STATUS_BAD_REQUEST, "blank groupId", true);
            }
            long lamport = body.readLong();
            String authorId = readString(body, STATUS_BAD_REQUEST, STATUS_LIMIT_EXCEEDED);
            String id = readString(body, STATUS_BAD_REQUEST, STATUS_LIMIT_EXCEEDED);
            int limit = body.readInt();
            if (body.read() != -1) {
                throw new SyncWireException(STATUS_BAD_REQUEST, "trailing bytes after request", true);
            }
            if (limit < 1) {
                throw new SyncWireException(STATUS_BAD_REQUEST, "limit must be >= 1", true);
            }
            if (limit > SyncEvents.MAX_PAGE_SIZE) {
                throw new SyncWireException(STATUS_LIMIT_EXCEEDED,
                        "limit " + limit + " exceeds " + SyncEvents.MAX_PAGE_SIZE, true);
            }
            if (lamport < 0L) {
                throw new SyncWireException(STATUS_BAD_REQUEST,
                        "negative cursor lamport " + lamport, true);
            }
            SyncCursor cursor;
            if (lamport == 0L && authorId.isEmpty() && id.isEmpty()) {
                cursor = SyncCursor.initial(groupId);
            } else if (authorId.trim().isEmpty() || id.trim().isEmpty()) {
                throw new SyncWireException(STATUS_BAD_REQUEST,
                        "invalid cursor: lamport, authorId and id must describe one position", true);
            } else {
                try {
                    cursor = SyncCursor.of(groupId, lamport, authorId, id);
                } catch (IllegalArgumentException e) {
                    throw new SyncWireException(STATUS_BAD_REQUEST,
                            "invalid cursor: " + e.getMessage(), true);
                }
            }
            try {
                return new Request(groupId, cursor, limit);
            } catch (IllegalArgumentException e) {
                throw new SyncWireException(STATUS_BAD_REQUEST,
                        "invalid request: " + e.getMessage(), true);
            }
        } catch (EOFException e) {
            throw new SyncWireException(STATUS_BAD_REQUEST, "truncated request body", true, e);
        } catch (IllegalArgumentException e) {
            throw new SyncWireException(STATUS_BAD_REQUEST,
                    "invalid request: " + e.getMessage(), true);
        }
    }

    /**
     * 写一个完整响应帧并 flush。响应体先完整编码（受单帧上限约束），编码失败时
     * 不会写出半帧；调用方可捕获 SyncWireException 后发送更小的错误响应。
     */
    public static void writeResponse(DataOutputStream out, Response response) throws IOException {
        if (out == null) throw new IllegalArgumentException("out");
        if (response == null) throw new IllegalArgumentException("response");
        writeFrame(out, TYPE_RESPONSE, encodeResponseBody(response));
    }

    /**
     * 从流中读一个响应帧。干净帧间 EOF 抛 EOFException；其余协议/字段错误抛
     * status=STATUS_PROTOCOL_ERROR 的 SyncWireException（绝不按恶意长度分配内存）。
     */
    public static Response readResponse(DataInputStream in) throws IOException {
        if (in == null) throw new IllegalArgumentException("in");
        Frame frame = readFrame(in);
        if (frame.flags != 0) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "unsupported frame flags " + frame.flags, true);
        }
        if (frame.type != TYPE_RESPONSE) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "expected response frame, got type " + frame.type, true);
        }
        DataInputStream body = new DataInputStream(new ByteArrayInputStream(frame.body));
        try {
            int status = body.readUnsignedByte();
            String error = readString(body, STATUS_PROTOCOL_ERROR, STATUS_PROTOCOL_ERROR);
            int count = body.readInt();
            if (count < 0 || count > MAX_EVENTS_PER_FRAME) {
                throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                        "event count " + count + " outside 0.." + MAX_EVENTS_PER_FRAME, true);
            }
            if (!isWireStatus(status)) {
                throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                        "unknown response status " + status, true);
            }
            List<Event> events = new ArrayList<>(Math.min(count, 64));
            for (int i = 0; i < count; i++) {
                events.add(readEvent(body, STATUS_PROTOCOL_ERROR, STATUS_PROTOCOL_ERROR));
            }
            if (body.read() != -1) {
                throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                        "trailing bytes after response", true);
            }
            if (status == STATUS_OK) {
                if (!error.isEmpty()) {
                    throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                            "OK response carries an error message", true);
                }
            } else if (!events.isEmpty()) {
                throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                        "error response carries events", true);
            }
            try {
                return new Response(status, error, events);
            } catch (IllegalArgumentException e) {
                throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                        "invalid response: " + e.getMessage(), true);
            }
        } catch (EOFException e) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "truncated response body", true, e);
        } catch (IllegalArgumentException e) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "invalid response: " + e.getMessage(), true);
        }
    }

    /**
     * 校验一页事件：非 null、数量不超过 limit、全部属于 groupId、严格排在 cursor
     * 之后且按 EventOrdering 严格升序。用于服务端检查 store 输出，也用于客户端
     * 检查服务端响应，防止游标停步或跨群事件进入本地存储。
     *
     * <p>本地参数非法抛 IllegalArgumentException；分页内容非法抛
     * status=STATUS_PROTOCOL_ERROR 的 SyncWireException。</p>
     */
    public static void validatePage(String groupId, SyncCursor cursor, int limit,
                                    List<Event> events) throws SyncWireException {
        requireText(groupId, "groupId");
        if (cursor == null) throw new IllegalArgumentException("cursor");
        if (!groupId.equals(cursor.groupId)) {
            throw new IllegalArgumentException("cursor group does not match groupId");
        }
        if (limit < 1 || limit > SyncEvents.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be 1.." + SyncEvents.MAX_PAGE_SIZE);
        }
        if (events == null) {
            throw protocolError("page is null");
        }
        if (events.size() > limit) {
            throw protocolError("page size " + events.size() + " exceeds limit " + limit);
        }
        Event previous = null;
        for (Event event : events) {
            if (event == null) throw protocolError("page contains null event");
            if (!groupId.equals(event.groupId)) {
                throw protocolError("event " + event.id + " belongs to group " + event.groupId
                        + ", expected " + groupId);
            }
            if (cursor.compareToEvent(event) >= 0) {
                throw protocolError("event " + event.id + " is not strictly after cursor");
            }
            if (previous != null && EventOrdering.INSTANCE.compare(previous, event) >= 0) {
                throw protocolError("page events are not strictly ordered at " + event.id);
            }
            previous = event;
        }
    }

    private static SyncWireException protocolError(String message) {
        return new SyncWireException(STATUS_PROTOCOL_ERROR, message, true);
    }

    private static void writeFrame(DataOutputStream out, int type, byte[] body) throws IOException {
        if (body.length > MAX_BODY_BYTES) {
            throw new SyncWireException(STATUS_LIMIT_EXCEEDED,
                    "frame body length " + body.length + " exceeds " + MAX_BODY_BYTES, false);
        }
        out.writeInt(MAGIC);
        out.writeShort(VERSION);
        out.writeByte(type);
        out.writeByte(0);
        out.writeInt(body.length);
        out.write(body);
        out.flush();
    }

    private static byte[] encodeRequestBody(Request request) throws IOException {
        BoundedOutputStream body = new BoundedOutputStream(MAX_BODY_BYTES);
        DataOutputStream out = new DataOutputStream(body);
        writeString(out, request.groupId);
        out.writeLong(request.cursor.lamport);
        writeString(out, request.cursor.authorId);
        writeString(out, request.cursor.id);
        out.writeInt(request.limit);
        out.flush();
        return body.toByteArray();
    }

    private static byte[] encodeResponseBody(Response response) throws IOException {
        BoundedOutputStream body = new BoundedOutputStream(MAX_BODY_BYTES);
        DataOutputStream out = new DataOutputStream(body);
        out.writeByte(response.status);
        writeString(out, response.error);
        out.writeInt(response.events.size());
        for (Event event : response.events) {
            writeEvent(out, event);
        }
        out.flush();
        return body.toByteArray();
    }

    private static void writeEvent(DataOutputStream out, Event event) throws IOException {
        if (event == null) {
            throw new SyncWireException(STATUS_BAD_REQUEST, "null event", true);
        }
        writeString(out, event.id);
        writeString(out, event.communityId);
        writeString(out, event.groupId);
        writeString(out, event.authorId);
        out.writeLong(event.authorSeq);
        out.writeLong(event.lamport);
        out.writeLong(event.timestamp);
        writeString(out, event.type);
        writeByteArray(out, event.payload, MAX_PAYLOAD_BYTES, "payload");
        writeString(out, event.prevHash);
        writeByteArray(out, event.signature, MAX_SIGNATURE_BYTES, "signature");
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            throw new SyncWireException(STATUS_BAD_REQUEST, "null string", true);
        }
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        byte[] bytes;
        try {
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(value));
            bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
        } catch (CharacterCodingException e) {
            throw new SyncWireException(STATUS_BAD_REQUEST,
                    "string is not valid UTF-16 (unpaired surrogate)", true, e);
        }
        if (bytes.length > MAX_STRING_BYTES) {
            throw new SyncWireException(STATUS_LIMIT_EXCEEDED,
                    "string length " + bytes.length + " exceeds " + MAX_STRING_BYTES, true);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void writeByteArray(DataOutputStream out, byte[] value,
                                       int maxBytes, String name) throws IOException {
        byte[] bytes = value == null ? new byte[0] : value;
        if (bytes.length > maxBytes) {
            throw new SyncWireException(STATUS_LIMIT_EXCEEDED,
                    name + " length " + bytes.length + " exceeds " + maxBytes, true);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int badStatus, int limitStatus)
            throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new SyncWireException(badStatus, "negative string length", true);
        }
        if (length > MAX_STRING_BYTES) {
            throw new SyncWireException(limitStatus,
                    "string length " + length + " exceeds " + MAX_STRING_BYTES, true);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new SyncWireException(badStatus, "invalid UTF-8 string", true, e);
        }
    }

    private static byte[] readByteArray(DataInputStream in, int maxBytes, String name,
                                        int badStatus, int limitStatus) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new SyncWireException(badStatus, "negative " + name + " length", true);
        }
        if (length > maxBytes) {
            throw new SyncWireException(limitStatus,
                    name + " length " + length + " exceeds " + maxBytes, true);
        }
        byte[] value = new byte[length];
        in.readFully(value);
        return value;
    }

    private static Event readEvent(DataInputStream in, int badStatus, int limitStatus)
            throws IOException {
        String id = readString(in, badStatus, limitStatus);
        String communityId = readString(in, badStatus, limitStatus);
        String groupId = readString(in, badStatus, limitStatus);
        String authorId = readString(in, badStatus, limitStatus);
        long authorSeq = in.readLong();
        long lamport = in.readLong();
        long timestamp = in.readLong();
        String type = readString(in, badStatus, limitStatus);
        byte[] payload = readByteArray(in, MAX_PAYLOAD_BYTES, "payload", badStatus, limitStatus);
        String prevHash = readString(in, badStatus, limitStatus);
        byte[] signature = readByteArray(in, MAX_SIGNATURE_BYTES, "signature",
                badStatus, limitStatus);
        if (authorSeq < 1L) {
            throw new SyncWireException(badStatus,
                    "invalid event: authorSeq must be >= 1", true);
        }
        if (lamport < 0L) {
            throw new SyncWireException(badStatus,
                    "invalid event: lamport must be >= 0", true);
        }
        try {
            return new Event(id, communityId, groupId, authorId, authorSeq, lamport,
                    timestamp, type, payload, prevHash, signature);
        } catch (IllegalArgumentException e) {
            throw new SyncWireException(badStatus, "invalid event: " + e.getMessage(), true);
        }
    }

    private static boolean isWireStatus(int status) {
        return status == STATUS_OK || status == STATUS_BAD_REQUEST
                || status == STATUS_LIMIT_EXCEEDED || status == STATUS_INTERNAL_ERROR;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }

    private static Frame readFrame(DataInputStream in) throws IOException {
        int first = in.read();
        if (first == -1) throw new EOFException("end of stream between frames");
        byte[] header = new byte[HEADER_BYTES];
        header[0] = (byte) first;
        try {
            in.readFully(header, 1, HEADER_BYTES - 1);
        } catch (EOFException e) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR, "truncated frame header",
                    false, e);
        }
        DataInputStream h = new DataInputStream(new ByteArrayInputStream(header));
        int magic = h.readInt();
        int version = h.readUnsignedShort();
        int type = h.readUnsignedByte();
        int flags = h.readUnsignedByte();
        int bodyLength = h.readInt();
        if (magic != MAGIC) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "bad frame magic 0x" + Integer.toHexString(magic), false);
        }
        if (version != VERSION) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "unsupported wire version " + version + " (expected " + VERSION + ")",
                    false);
        }
        if (bodyLength < 0) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR,
                    "negative frame body length " + bodyLength, false);
        }
        if (bodyLength > MAX_BODY_BYTES) {
            throw new SyncWireException(STATUS_LIMIT_EXCEEDED,
                    "frame body length " + bodyLength + " exceeds " + MAX_BODY_BYTES, false);
        }
        byte[] body = new byte[bodyLength];
        try {
            in.readFully(body);
        } catch (EOFException e) {
            throw new SyncWireException(STATUS_PROTOCOL_ERROR, "truncated frame body",
                    false, e);
        }
        return new Frame(type, flags, body);
    }

    private static final class Frame {
        final int type;
        final int flags;
        final byte[] body;

        Frame(int type, int flags, byte[] body) {
            this.type = type;
            this.flags = flags;
            this.body = body;
        }
    }

    /**
     * 有硬上限的字节缓冲。超限立即抛 SyncWireException（status=LIMIT_EXCEEDED），
     * 扩容不会超过 maxBytes，避免恶意/过大响应在写出前耗尽内存。
     */
    private static final class BoundedOutputStream extends OutputStream {
        private final int maxBytes;
        private byte[] buffer;
        private int count;

        BoundedOutputStream(int maxBytes) {
            this.maxBytes = maxBytes;
            this.buffer = new byte[Math.min(256, maxBytes)];
        }

        @Override
        public void write(int b) throws IOException {
            ensureCapacity(1);
            buffer[count++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException("b");
            if (off < 0 || len < 0 || off > b.length - len) {
                throw new IndexOutOfBoundsException();
            }
            ensureCapacity(len);
            System.arraycopy(b, off, buffer, count, len);
            count += len;
        }

        private void ensureCapacity(int len) throws IOException {
            if (len < 0 || (long) count + (long) len > (long) maxBytes) {
                throw new SyncWireException(STATUS_LIMIT_EXCEEDED,
                        "encoded frame body exceeds " + maxBytes + " bytes", true);
            }
            int required = count + len;
            if (required > buffer.length) {
                long doubled = (long) buffer.length * 2L;
                int newCapacity = (int) Math.min((long) maxBytes,
                        Math.max((long) required, doubled));
                buffer = Arrays.copyOf(buffer, newCapacity);
            }
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buffer, count);
        }
    }
}
