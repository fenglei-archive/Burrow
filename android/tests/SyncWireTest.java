package org.securechat.mobile.core.syncnet;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.EventLog;
import org.securechat.mobile.core.sync.MergeResult;
import org.securechat.mobile.core.sync.SyncCursor;
import org.securechat.mobile.core.sync.SyncEvents;

/**
 * 纯 JVM 测试：复制同步拉取协议 syncnet。
 *
 * 只使用 127.0.0.1 的回环 ServerSocket/Socket、内存流和一个内存 Mock Socket；
 * 不连接任何外部网络，不依赖 Android 或第三方库。Java 8 目标编译。
 */
public final class SyncWireTest {
    static int checks = 0;

    // ------------------------------------------------------------------ test main

    public static void main(String[] args) throws Exception {
        wireRoundTripAndLargeEvent();
        requestCursorValidation();
        responseDecodeValidation();
        frameErrorsAndMultiFrame();
        storeAdapterSemantics();
        socketPullAndPagination();
        serverErrorResponsesAndLimits();
        serverStoreFailures();
        serverOversizeResponseError();
        timeoutCloseAndWriteError();
        System.out.println("SYNC_WIRE_TEST_OK checks=" + checks);
    }

    // ------------------------------------------------------------------ tests

    static void wireRoundTripAndLargeEvent() throws Exception {
        String group = "群组-α";
        String author = "作者-甲";
        byte[] payload = new byte[SyncWire.MAX_PAYLOAD_BYTES];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        payload[0] = 0;
        payload[payload.length - 1] = (byte) 0xA5;
        byte[] signature = new byte[SyncWire.MAX_SIGNATURE_BYTES];
        for (int i = 0; i < signature.length; i++) {
            signature[i] = (byte) ((i * 13 + 1) & 0xFF);
        }
        signature[signature.length - 1] = (byte) 0x5A;

        Event big = new Event("事件-1", "社区-β", group, author,
                9_000_000_000L, 4_000_000_000L, 1_700_000_000_123L,
                Event.TYPE_KEY_ROTATION, payload, "prev-hash-值", signature);
        SyncCursor cursor = SyncCursor.fromEvent(big);

        ByteArrayOutputStream reqBytes = new ByteArrayOutputStream();
        SyncWire.writeRequest(new DataOutputStream(reqBytes),
                new SyncWire.Request(group, cursor, 77));
        SyncWire.Request req = SyncWire.readRequest(input(reqBytes.toByteArray()));
        equal(req.groupId, group, "request group roundtrip");
        equal(req.cursor, cursor, "request cursor roundtrip");
        checkLong(req.limit, 77, "request limit roundtrip");

        ByteArrayOutputStream respBytes = new ByteArrayOutputStream();
        SyncWire.writeResponse(new DataOutputStream(respBytes),
                SyncWire.Response.ok(Collections.singletonList(big)));
        SyncWire.Response resp = SyncWire.readResponse(input(respBytes.toByteArray()));
        equal(resp.status, SyncWire.STATUS_OK, "response status roundtrip");
        equal(resp.error, "", "response error empty");
        checkLong(resp.events.size(), 1, "response event count");
        Event got = resp.events.get(0);
        equal(got.id, big.id, "event id roundtrip");
        equal(got.communityId, big.communityId, "event communityId roundtrip");
        equal(got.groupId, big.groupId, "event groupId roundtrip");
        equal(got.authorId, big.authorId, "event authorId roundtrip");
        checkLong(got.authorSeq, big.authorSeq, "event authorSeq roundtrip");
        checkLong(got.lamport, big.lamport, "event lamport roundtrip");
        checkLong(got.timestamp, big.timestamp, "event timestamp roundtrip");
        equal(got.type, big.type, "event type roundtrip");
        equal(got.prevHash, big.prevHash, "event prevHash roundtrip");
        check(Arrays.equals(got.payload, payload), "large payload exact (no truncation)");
        checkLong(got.payload.length, SyncWire.MAX_PAYLOAD_BYTES, "payload exact max length");
        checkLong(got.payload[got.payload.length - 1], (byte) 0xA5, "payload last byte exact");
        check(Arrays.equals(got.signature, signature), "signature exact (no truncation)");
        checkLong(got.signature.length, SyncWire.MAX_SIGNATURE_BYTES,
                "signature exact max length");
        check(Arrays.equals(got.signingMaterial(), big.signingMaterial()),
                "signing material identical after roundtrip");

        // 超长 payload 必须显式失败，且不能写出半帧。
        Event oversize = new Event("evt-too-big", "c", "g1", "alice", 1, 1, 1,
                Event.TYPE_MESSAGE, new byte[SyncWire.MAX_PAYLOAD_BYTES + 1], "",
                new byte[]{1});
        final ByteArrayOutputStream rejected = new ByteArrayOutputStream();
        expectWireError(() -> SyncWire.writeResponse(new DataOutputStream(rejected),
                        SyncWire.Response.ok(Collections.singletonList(oversize))),
                SyncWire.STATUS_LIMIT_EXCEEDED, "oversize payload rejected");
        checkLong(rejected.size(), 0, "oversize payload wrote no partial frame");

        // 9 个 1MiB payload 的事件超过 8MiB 单帧上限：整个响应在写出前失败。
        List<Event> many = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            many.add(new Event("frame-" + i, "c", "g1", "author-" + i, 1, i + 1, 10 + i,
                    Event.TYPE_MESSAGE, payload, "", new byte[]{1}));
        }
        final ByteArrayOutputStream rejectedFrame = new ByteArrayOutputStream();
        expectWireError(() -> SyncWire.writeResponse(new DataOutputStream(rejectedFrame),
                        SyncWire.Response.ok(many)),
                SyncWire.STATUS_LIMIT_EXCEEDED, "frame body cap rejected");
        checkLong(rejectedFrame.size(), 0, "oversize frame wrote no partial frame");
    }

    static void requestCursorValidation() throws Exception {
        String group = "g1";
        SyncWire.Request maxReq = roundTripRequest(group, SyncCursor.initial(group),
                SyncEvents.MAX_PAGE_SIZE);
        check(maxReq.cursor.isInitial(), "initial cursor roundtrip");
        checkLong(maxReq.limit, SyncEvents.MAX_PAGE_SIZE, "max limit roundtrip");

        SyncCursor zero = SyncCursor.of(group, 0L, "alice", "evt0");
        SyncWire.Request zeroReq = roundTripRequest(group, zero, 1);
        equal(zeroReq.cursor, zero, "lamport-zero non-initial cursor roundtrip");
        check(!zeroReq.cursor.isInitial(), "lamport-zero cursor is not initial");

        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        rawRequestBody(group, 0, "", "", 0)))),
                SyncWire.STATUS_BAD_REQUEST, "raw limit zero");
        SyncWireException over = expectWireError(() -> SyncWire.readRequest(input(frame(
                        SyncWire.TYPE_REQUEST,
                        rawRequestBody(group, 0, "", "", SyncEvents.MAX_PAGE_SIZE + 1)))),
                SyncWire.STATUS_LIMIT_EXCEEDED, "raw limit above protocol cap");
        check(over.isRecoverable(), "limit error frame is consumed and recoverable");
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        rawRequestBody(group, -1, "alice", "e1", 1)))),
                SyncWire.STATUS_BAD_REQUEST, "negative cursor lamport");
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        rawRequestBody(group, 5, "", "", 1)))),
                SyncWire.STATUS_BAD_REQUEST, "cursor missing author and id");
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        rawRequestBody(group, 5, "alice", "", 1)))),
                SyncWire.STATUS_BAD_REQUEST, "cursor missing id");
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        rawRequestBody("   ", 0, "", "", 1)))),
                SyncWire.STATUS_BAD_REQUEST, "blank request group");

        byte[] body = rawRequestBody(group, 0, "", "", 1);
        byte[] trailing = Arrays.copyOf(body, body.length + 1);
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST, trailing))),
                SyncWire.STATUS_BAD_REQUEST, "trailing request bytes");

        ByteArrayOutputStream hugeString = new ByteArrayOutputStream();
        DataOutputStream hugeOut = new DataOutputStream(hugeString);
        hugeOut.writeInt(SyncWire.MAX_STRING_BYTES + 1);
        hugeOut.flush();
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        hugeString.toByteArray()))),
                SyncWire.STATUS_LIMIT_EXCEEDED, "oversize request string length");

        ByteArrayOutputStream badUtf8 = new ByteArrayOutputStream();
        DataOutputStream badOut = new DataOutputStream(badUtf8);
        badOut.writeInt(2);
        badOut.write(new byte[]{(byte) 0xC3, 0x28});
        badOut.flush();
        expectWireError(() -> SyncWire.readRequest(input(frame(SyncWire.TYPE_REQUEST,
                        badUtf8.toByteArray()))),
                SyncWire.STATUS_BAD_REQUEST, "invalid UTF-8 request string");

        expectThrows(IllegalArgumentException.class,
                () -> new SyncWire.Request(group, SyncCursor.initial("g2"), 1),
                "local request cursor group mismatch");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncWire.Request(group, SyncCursor.initial(group),
                        SyncEvents.MAX_PAGE_SIZE + 1),
                "local request limit cap");
        expectThrows(IllegalArgumentException.class,
                () -> new SyncWire.Request("", SyncCursor.initial(group), 1),
                "local blank request group");
    }

    static void responseDecodeValidation() throws Exception {
        Event e = ev("r1", "g1", "alice", 1, 5, "hello");
        byte[] rawEvent = rawEventBody(e);
        SyncWire.Response ok = readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "", 1,
                Collections.singletonList(rawEvent)));
        equal(ok.status, SyncWire.STATUS_OK, "raw valid response status");
        checkLong(ok.events.size(), 1, "raw valid response event count");
        equal(ok.events.get(0).id, "r1", "raw valid response event id");

        // 每个非法字段都必须在构造 Event 前后显式失败，不能截断或钳制。
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "", 1,
                        Collections.singletonList(rawEventBody("r2", "c", "g1", "alice",
                                0, 5, 10, Event.TYPE_MESSAGE, new byte[]{1}, "", new byte[]{2})))),
                SyncWire.STATUS_PROTOCOL_ERROR, "authorSeq zero rejected");
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "", 1,
                        Collections.singletonList(rawEventBody("r3", "c", "g1", "alice",
                                1, -1, 10, Event.TYPE_MESSAGE, new byte[]{1}, "",
                                new byte[]{2})))),
                SyncWire.STATUS_PROTOCOL_ERROR, "negative lamport rejected (not clamped)");
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "", 1,
                        Collections.singletonList(rawEventBody("   ", "c", "g1", "alice",
                                1, 5, 10, Event.TYPE_MESSAGE, new byte[]{1}, "",
                                new byte[]{2})))),
                SyncWire.STATUS_PROTOCOL_ERROR, "blank event id rejected");
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "", 1,
                        Collections.singletonList(rawEventBody("r4", "c", "g1", "alice",
                                1, 5, 10, "   ", new byte[]{1}, "", new byte[]{2})))),
                SyncWire.STATUS_PROTOCOL_ERROR, "blank event type rejected");

        // 帧内声明 1001 个事件但不给数据：必须在循环前按上限拒绝。
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "",
                        SyncEvents.MAX_PAGE_SIZE + 1, Collections.<byte[]>emptyList())),
                SyncWire.STATUS_PROTOCOL_ERROR, "event count cap rejected");

        // payload 长度前缀超限，且不提供字节：必须在分配/读取前拒绝。
        ByteArrayOutputStream partialEvent = new ByteArrayOutputStream();
        DataOutputStream pe = new DataOutputStream(partialEvent);
        rawString(pe, "r5");
        rawString(pe, "c");
        rawString(pe, "g1");
        rawString(pe, "alice");
        pe.writeLong(1);
        pe.writeLong(5);
        pe.writeLong(10);
        rawString(pe, Event.TYPE_MESSAGE);
        pe.writeInt(SyncWire.MAX_PAYLOAD_BYTES + 1);
        pe.flush();
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "", 1,
                        Collections.singletonList(partialEvent.toByteArray()))),
                SyncWire.STATUS_PROTOCOL_ERROR, "oversize payload length prefix rejected");

        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_BAD_REQUEST,
                        "bad", 1, Collections.singletonList(rawEvent))),
                SyncWire.STATUS_PROTOCOL_ERROR, "error response carrying events rejected");
        expectWireError(() -> readRawResponse(rawResponseBody(99, "", 0,
                        Collections.<byte[]>emptyList())),
                SyncWire.STATUS_PROTOCOL_ERROR, "unknown response status rejected");
        expectWireError(() -> readRawResponse(rawResponseBody(SyncWire.STATUS_OK, "oops", 0,
                        Collections.<byte[]>emptyList())),
                SyncWire.STATUS_PROTOCOL_ERROR, "OK response with error text rejected");

        byte[] validEmpty = rawResponseBody(SyncWire.STATUS_OK, "", 0,
                Collections.<byte[]>emptyList());
        byte[] trailing = Arrays.copyOf(validEmpty, validEmpty.length + 1);
        expectWireError(() -> readRawResponse(trailing),
                SyncWire.STATUS_PROTOCOL_ERROR, "trailing response bytes rejected");

        ByteArrayOutputStream badUtf8 = new ByteArrayOutputStream();
        DataOutputStream badOut = new DataOutputStream(badUtf8);
        badOut.writeByte(SyncWire.STATUS_BAD_REQUEST);
        badOut.writeInt(2);
        badOut.write(new byte[]{(byte) 0xC3, 0x28});
        badOut.writeInt(0);
        badOut.flush();
        expectWireError(() -> readRawResponse(badUtf8.toByteArray()),
                SyncWire.STATUS_PROTOCOL_ERROR, "invalid UTF-8 response error text rejected");

        ByteArrayOutputStream errorBytes = new ByteArrayOutputStream();
        SyncWire.writeResponse(new DataOutputStream(errorBytes),
                SyncWire.Response.error(SyncWire.STATUS_INTERNAL_ERROR, "内部错误-α"));
        SyncWire.Response error = SyncWire.readResponse(input(errorBytes.toByteArray()));
        equal(error.status, SyncWire.STATUS_INTERNAL_ERROR, "error response status roundtrip");
        equal(error.error, "内部错误-α", "error response message UTF-8 roundtrip");
        check(error.events.isEmpty(), "error response has no events");

        // validatePage 覆盖客户端/服务端共用的分页约束。
        Event first = ev("v1", "g1", "alice", 1, 10, "first");
        Event second = ev("v2", "g1", "bob", 1, 11, "second");
        SyncCursor initial = SyncCursor.initial("g1");
        SyncWire.validatePage("g1", initial, 2, Arrays.asList(first, second));
        checks++;
        expectWireError(() -> SyncWire.validatePage("g1", initial, 2,
                        Arrays.asList(second, first)),
                SyncWire.STATUS_PROTOCOL_ERROR, "validatePage rejects unsorted page");
        expectWireError(() -> SyncWire.validatePage("g1", SyncCursor.fromEvent(first), 2,
                        Collections.singletonList(first)),
                SyncWire.STATUS_PROTOCOL_ERROR, "validatePage rejects event at cursor");
        expectWireError(() -> SyncWire.validatePage("g1", initial, 2,
                        Collections.singletonList(ev("v3", "g2", "bob", 1, 11, "other"))),
                SyncWire.STATUS_PROTOCOL_ERROR, "validatePage rejects cross-group event");
        expectWireError(() -> SyncWire.validatePage("g1", initial, 1,
                        Arrays.asList(first, second)),
                SyncWire.STATUS_PROTOCOL_ERROR, "validatePage rejects page above limit");
        expectThrows(IllegalArgumentException.class,
                () -> SyncWire.validatePage("g1", SyncCursor.initial("g2"), 1,
                        Collections.<Event>emptyList()),
                "validatePage rejects cursor group mismatch");
    }

    static void frameErrorsAndMultiFrame() throws Exception {
        ByteArrayOutputStream okBytes = new ByteArrayOutputStream();
        SyncWire.writeResponse(new DataOutputStream(okBytes),
                SyncWire.Response.ok(Collections.<Event>emptyList()));
        byte[] good = okBytes.toByteArray();

        byte[] badVersion = good.clone();
        badVersion[4] = 0;
        badVersion[5] = 2;
        SyncWireException versionError = expectWireError(
                () -> SyncWire.readResponse(input(badVersion)),
                SyncWire.STATUS_PROTOCOL_ERROR, "unknown version");
        check(!versionError.isRecoverable(), "unknown version is nonrecoverable");
        checkContains(versionError.getMessage(), "version", "unknown version message");

        byte[] badMagic = good.clone();
        badMagic[0] ^= 0x7F;
        SyncWireException magicError = expectWireError(
                () -> SyncWire.readResponse(input(badMagic)),
                SyncWire.STATUS_PROTOCOL_ERROR, "bad magic");
        check(!magicError.isRecoverable(), "bad magic is nonrecoverable");

        // 只发 12 字节帧头，声明 body 超过上限；解码器不能继续读或分配。
        ByteArrayOutputStream declared = new ByteArrayOutputStream();
        DataOutputStream dd = new DataOutputStream(declared);
        dd.writeInt(SyncWire.MAGIC);
        dd.writeShort(SyncWire.VERSION);
        dd.writeByte(SyncWire.TYPE_RESPONSE);
        dd.writeByte(0);
        dd.writeInt(SyncWire.MAX_BODY_BYTES + 1);
        dd.flush();
        SyncWireException lengthError = expectWireError(
                () -> SyncWire.readResponse(input(declared.toByteArray())),
                SyncWire.STATUS_LIMIT_EXCEEDED, "declared oversize frame body");
        check(!lengthError.isRecoverable(), "declared oversize frame is nonrecoverable");

        byte[] negativeLength = declared.toByteArray();
        negativeLength[8] = (byte) 0xFF;
        negativeLength[9] = (byte) 0xFF;
        negativeLength[10] = (byte) 0xFF;
        negativeLength[11] = (byte) 0xFF;
        expectWireError(() -> SyncWire.readResponse(input(negativeLength)),
                SyncWire.STATUS_PROTOCOL_ERROR, "negative frame body length");

        byte[] fiveBytes = Arrays.copyOf(good, 5);
        SyncWireException headerError = expectWireError(
                () -> SyncWire.readResponse(input(fiveBytes)),
                SyncWire.STATUS_PROTOCOL_ERROR, "truncated frame header");
        check(!headerError.isRecoverable(), "truncated header is nonrecoverable");

        ByteArrayOutputStream nonEmpty = new ByteArrayOutputStream();
        SyncWire.writeResponse(new DataOutputStream(nonEmpty),
                SyncWire.Response.ok(Collections.singletonList(
                        ev("cut", "g1", "alice", 1, 1, "payload"))));
        byte[] fullFrame = nonEmpty.toByteArray();
        byte[] cutBody = Arrays.copyOf(fullFrame, fullFrame.length - 5);
        SyncWireException bodyError = expectWireError(
                () -> SyncWire.readResponse(input(cutBody)),
                SyncWire.STATUS_PROTOCOL_ERROR, "truncated frame body");
        check(!bodyError.isRecoverable(), "truncated body is nonrecoverable");
        checkContains(bodyError.getMessage(), "truncated", "truncated body message");

        // 帧边界上的 EOF 是干净结束，不是损坏帧。
        expectThrows(EOFException.class, () -> SyncWire.readResponse(input(new byte[0])),
                "clean EOF at frame boundary");

        SyncWireException wrongTypeRequest = expectWireError(
                () -> SyncWire.readRequest(input(good)),
                SyncWire.STATUS_BAD_REQUEST, "response frame fed to server decoder");
        check(wrongTypeRequest.isRecoverable(),
                "wrong frame type is recoverable after body consumed");

        ByteArrayOutputStream requestBytes = new ByteArrayOutputStream();
        SyncWire.writeRequest(new DataOutputStream(requestBytes),
                new SyncWire.Request("g1", SyncCursor.initial("g1"), 1));
        SyncWireException wrongTypeResponse = expectWireError(
                () -> SyncWire.readResponse(input(requestBytes.toByteArray())),
                SyncWire.STATUS_PROTOCOL_ERROR, "request frame fed to client decoder");
        check(wrongTypeResponse.isRecoverable(),
                "wrong response frame type is recoverable after body consumed");

        byte[] badFlags = good.clone();
        badFlags[7] = 1;
        SyncWireException flagsError = expectWireError(
                () -> SyncWire.readResponse(input(badFlags)),
                SyncWire.STATUS_PROTOCOL_ERROR, "nonzero flags rejected");
        check(flagsError.isRecoverable(), "nonzero flags error frame is consumed");

        // 同一流中连续两个响应帧可以依次解码。
        ByteArrayOutputStream twoFrames = new ByteArrayOutputStream();
        DataOutputStream twoOut = new DataOutputStream(twoFrames);
        SyncWire.writeResponse(twoOut, SyncWire.Response.ok(Collections.<Event>emptyList()));
        SyncWire.writeResponse(twoOut, SyncWire.Response.error(SyncWire.STATUS_BAD_REQUEST,
                "second"));
        DataInputStream twoIn = input(twoFrames.toByteArray());
        SyncWire.Response firstResp = SyncWire.readResponse(twoIn);
        SyncWire.Response secondResp = SyncWire.readResponse(twoIn);
        equal(firstResp.status, SyncWire.STATUS_OK, "multi-frame first status");
        equal(secondResp.status, SyncWire.STATUS_BAD_REQUEST, "multi-frame second status");
        equal(secondResp.error, "second", "multi-frame second message");
        expectThrows(EOFException.class, () -> SyncWire.readResponse(twoIn),
                "EOF after two sequential frames");
    }

    static void storeAdapterSemantics() {
        EventLog log = new EventLog();
        Event a1 = ev("a1", "g1", "alice", 1, 1, "a1");
        Event b1 = ev("b1", "g1", "bob", 1, 3, "b1");
        Event x1 = ev("x1", "g2", "carol", 1, 2, "x1");
        Event a2 = ev("a2", "g1", "alice", 2, 4, "a2");
        log.add(b1);
        log.add(x1);
        log.add(a1);
        EventLogReplicaStore store = new EventLogReplicaStore(log);

        equal(ids(store.eventsAfter("g1", SyncCursor.initial("g1"), 10)), "a1,b1",
                "adapter filters group and sorts");
        check(store.eventsAfter("missing", SyncCursor.initial("missing"), 10).isEmpty(),
                "adapter unknown group returns empty page");
        expectThrows(IllegalArgumentException.class,
                () -> store.eventsAfter("g2", SyncCursor.initial("g1"), 10),
                "adapter rejects cursor of another group");
        expectThrows(IllegalArgumentException.class,
                () -> store.eventsAfter("g1", SyncCursor.initial("g1"), 0),
                "adapter limit zero");
        expectThrows(IllegalArgumentException.class,
                () -> store.eventsAfter("g1", SyncCursor.initial("g1"),
                        SyncEvents.MAX_PAGE_SIZE + 1),
                "adapter limit cap");
        expectThrows(IllegalArgumentException.class,
                () -> new EventLogReplicaStore(null), "adapter null log");

        Event conflict = ev("a1-conflict", "g1", "alice", 1, 9, "evil");
        Event wrongGroup = ev("x-new", "g2", "carol", 2, 5, "x2");
        Event duplicate = ev("a1", "g1", "alice", 1, 1, "a1");
        List<Event> page = Arrays.asList(duplicate, conflict, a2, null, wrongGroup, a2);
        MergeResult first = store.merge("source-a", "g1", page, 12345L);
        checkLong(first.added, 1, "adapter merge added");
        checkLong(first.duplicate, 2, "adapter merge duplicate");
        checkLong(first.conflict, 1, "adapter merge conflict");
        checkLong(first.invalid, 2, "adapter merge invalid (null + cross-group)");
        checkLong(first.total(), 6, "adapter merge total");
        checkLong(log.size(), 4, "adapter log size after merge");
        checkLong(log.conflicts().size(), 1, "adapter conflict recorded once");
        equal(log.conflicts().get(0).id, "a1-conflict", "adapter conflict id");
        equal(ids(store.eventsAfter("g2", SyncCursor.initial("g2"), 10)), "x1",
                "cross-group event counted invalid and not inserted");
        equal(ids(store.eventsAfter("g1", SyncCursor.initial("g1"), 10)), "a1,b1,a2",
                "adapter merge accepted only g1 event");

        MergeResult repeat = store.merge("source-a", "g1", page, 999L);
        checkLong(repeat.added, 0, "repeat merge added");
        checkLong(repeat.duplicate, 3, "repeat merge duplicate");
        checkLong(repeat.conflict, 1, "repeat merge conflict retried");
        checkLong(repeat.invalid, 2, "repeat merge invalid");
        checkLong(repeat.total(), 6, "repeat merge total");

        MergeResult empty = store.merge("source-a", "g1", null, 1L);
        checkLong(empty.total(), 0, "null page behaves as empty page");
        expectThrows(IllegalArgumentException.class,
                () -> store.merge(" ", "g1", Collections.<Event>emptyList(), 1L),
                "adapter blank sourceId");
        expectThrows(IllegalArgumentException.class,
                () -> store.merge("s", " ", Collections.<Event>emptyList(), 1L),
                "adapter blank groupId");
    }

    static void socketPullAndPagination() throws Exception {
        EventLog log = new EventLog();
        Event e1 = ev("e1", "g1", "alice", 1, 1, "one");
        Event e2 = ev("e2", "g1", "bob", 1, 2, "two");
        Event e3 = ev("e3", "g1", "carol", 1, 2, "three");
        Event e4 = ev("e4", "g1", "alice", 2, 3, "four");
        Event e5 = ev("e5", "g1", "bob", 2, 3, "five");
        Event x1 = ev("x1", "g2", "zoe", 1, 2, "other");
        log.addAll(Arrays.asList(e4, e3, x1, e1, e5, e2));
        ReplicaEventStore store = new EventLogReplicaStore(log);
        ServerHarness harness = ServerHarness.start(store, 2000, 64);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1", harness.port())) {
                SyncCursor initial = SyncCursor.initial("g1");
                ReplicaSyncClient.PullResult p1 = client.pullOnce("g1", initial, 2);
                equal(ids(p1.events), "e1,e2", "socket first page");
                equal(p1.cursor, SyncCursor.fromEvent(e2), "cursor after first page");
                checkLong(p1.pages, 1, "pullOnce pages");
                check(!p1.emptyPageReached, "non-empty page marker");
                equal(p1.groupId, "g1", "pull result group");

                Event got = p1.events.get(1);
                equal(got.id, e2.id, "socket event id");
                equal(got.communityId, e2.communityId, "socket event communityId");
                equal(got.groupId, e2.groupId, "socket event groupId");
                equal(got.authorId, e2.authorId, "socket event authorId");
                checkLong(got.authorSeq, e2.authorSeq, "socket event authorSeq");
                checkLong(got.lamport, e2.lamport, "socket event lamport");
                checkLong(got.timestamp, e2.timestamp, "socket event timestamp");
                equal(got.type, e2.type, "socket event type");
                equal(got.prevHash, e2.prevHash, "socket event prevHash");
                check(Arrays.equals(got.payload, e2.payload), "socket event payload");
                check(Arrays.equals(got.signature, e2.signature), "socket event signature");

                ReplicaSyncClient.PullResult p2 = client.pullOnce("g1", p1.cursor, 2);
                equal(ids(p2.events), "e3,e4", "socket second page");
                equal(p2.cursor, SyncCursor.fromEvent(e4), "cursor after second page");

                ReplicaSyncClient.PullResult p3 = client.pullOnce("g1", p2.cursor, 2);
                equal(ids(p3.events), "e5", "socket third page");
                equal(p3.cursor, SyncCursor.fromEvent(e5), "cursor after third page");

                ReplicaSyncClient.PullResult empty = client.pullOnce("g1", p3.cursor, 2);
                check(empty.events.isEmpty(), "empty page at tail");
                equal(empty.cursor, p3.cursor, "empty page keeps cursor");
                check(empty.emptyPageReached, "empty page marker");

                ReplicaSyncClient.PullResult missing = client.pullOnce("unknown",
                        SyncCursor.initial("unknown"), 5);
                check(missing.events.isEmpty(), "unknown group returns empty page");
                check(missing.cursor.isInitial(), "unknown group cursor stays initial");

                expectThrows(IllegalArgumentException.class,
                        () -> client.pullOnce("g1", SyncCursor.initial("g2"), 1),
                        "client rejects cursor of another group locally");
                expectThrows(IllegalArgumentException.class,
                        () -> client.pullOnce("g1", initial, 0), "client rejects limit zero");
                expectThrows(IllegalArgumentException.class,
                        () -> client.pullOnce("g1", initial, SyncEvents.MAX_PAGE_SIZE + 1),
                        "client rejects limit above cap");
                ReplicaSyncClient.PullResult still = client.pullOnce("g1", initial, 1);
                equal(ids(still.events), "e1",
                        "connection usable after local argument errors");

                ReplicaSyncClient.PullResult all = client.pullPages("g1", initial, 2, 10);
                equal(ids(all.events), "e1,e2,e3,e4,e5", "pullPages aggregates all pages");
                equal(all.cursor, SyncCursor.fromEvent(e5), "pullPages final cursor");
                checkLong(all.pages, 4, "pullPages counts pages through empty page");
                check(all.emptyPageReached, "pullPages stops on empty page");

                ReplicaSyncClient.PullResult firstTwo = client.pullPages("g1", initial, 2, 2);
                equal(ids(firstTwo.events), "e1,e2,e3,e4", "pullPages maxPages limits events");
                equal(firstTwo.cursor, SyncCursor.fromEvent(e4), "pullPages maxPages cursor");
                checkLong(firstTwo.pages, 2, "pullPages maxPages page count");
                check(!firstTwo.emptyPageReached, "pullPages maxPages stop marker");

                ReplicaSyncClient.PullResult rest = client.pullPages("g1", firstTwo.cursor,
                        2, 10);
                equal(ids(rest.events), "e5", "pullPages resumes after maxPages");
                equal(rest.cursor, SyncCursor.fromEvent(e5), "pullPages resume cursor");
                checkLong(rest.pages, 2, "pullPages resume pages until empty");
                check(rest.emptyPageReached, "pullPages resume stops on empty page");

                ReplicaSyncClient.PullResult onePage = client.pullPages("g1", initial, 1, 1);
                equal(ids(onePage.events), "e1", "pullPages maxPages one");
                checkLong(onePage.pages, 1, "pullPages maxPages one page count");
                check(!onePage.emptyPageReached, "pullPages maxPages one stop marker");

                expectThrows(IllegalArgumentException.class,
                        () -> client.pullPages("g1", initial, 1, 0), "pullPages maxPages zero");
                expectThrows(IllegalArgumentException.class,
                        () -> client.pullPages("g1", initial, 1,
                                ReplicaSyncClient.MAX_PAGES_PER_PULL + 1),
                        "pullPages maxPages cap");
                ReplicaSyncClient.PullResult after = client.pullOnce("g1", initial, 1);
                equal(ids(after.events), "e1", "connection usable after pullPages arg errors");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void serverErrorResponsesAndLimits() throws Exception {
        ReplicaEventStore store = new EventLogReplicaStore(sampleLog());

        // A) 原始 Socket 发送非法请求：服务端回错误响应并保持连接可用。
        ServerHarness rawHarness = ServerHarness.start(store, 2000, 32, 2);
        try {
            try (Socket raw = new Socket("127.0.0.1", rawHarness.port())) {
                raw.setSoTimeout(2000);
                DataInputStream in = new DataInputStream(
                        new BufferedInputStream(raw.getInputStream()));
                DataOutputStream out = new DataOutputStream(
                        new BufferedOutputStream(raw.getOutputStream()));

                writeRawFrame(out, SyncWire.TYPE_REQUEST,
                        rawRequestBody("g1", 0, "", "", SyncEvents.MAX_PAGE_SIZE + 1));
                SyncWire.Response response = SyncWire.readResponse(in);
                equal(response.status, SyncWire.STATUS_LIMIT_EXCEEDED,
                        "raw over-cap limit status");
                check(response.events.isEmpty(), "raw over-cap limit has no events");
                checkContains(response.error, "limit", "raw over-cap limit error message");

                SyncWire.writeRequest(out,
                        new SyncWire.Request("g1", SyncCursor.initial("g1"), 3));
                response = SyncWire.readResponse(in);
                equal(response.status, SyncWire.STATUS_LIMIT_EXCEEDED,
                        "server max-events limit status");
                check(response.events.isEmpty(), "server max-events error has no events");
                checkContains(response.error, "2", "server max-events error message");

                SyncWire.writeRequest(out,
                        new SyncWire.Request("g1", SyncCursor.initial("g1"), 2));
                response = SyncWire.readResponse(in);
                equal(response.status, SyncWire.STATUS_OK, "valid request after errors");
                equal(ids(response.events), "e1,e2", "valid page after errors");
                check(response.error.isEmpty(), "OK response has empty error");

                writeRawFrame(out, SyncWire.TYPE_REQUEST,
                        rawRequestBody("g1", 0, "", "", 0));
                response = SyncWire.readResponse(in);
                equal(response.status, SyncWire.STATUS_BAD_REQUEST, "raw zero limit status");
                checkContains(response.error, "limit", "raw zero limit error message");

                writeRawFrame(out, SyncWire.TYPE_REQUEST,
                        rawRequestBody("g1", -1, "alice", "e1", 1));
                response = SyncWire.readResponse(in);
                equal(response.status, SyncWire.STATUS_BAD_REQUEST,
                        "raw negative cursor status");

                SyncWire.writeRequest(out,
                        new SyncWire.Request("g1", SyncCursor.initial("g1"), 1));
                response = SyncWire.readResponse(in);
                equal(response.status, SyncWire.STATUS_OK, "valid request after raw errors");
                equal(ids(response.events), "e1", "valid event after raw errors");
            }
            rawHarness.awaitClean();
        } finally {
            rawHarness.close();
        }

        // B) ReplicaSyncClient 收到非 OK 状态后连接仍可用，可用较小 limit 重试。
        ServerHarness limitHarness = ServerHarness.start(store, 2000, 16, 2);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    limitHarness.port())) {
                SyncCursor initial = SyncCursor.initial("g1");
                SyncWireException error = expectWireError(
                        () -> client.pullOnce("g1", initial, 3),
                        SyncWire.STATUS_LIMIT_EXCEEDED, "client receives server max error");
                checkContains(error.getMessage(), "2", "client server-max error message");
                ReplicaSyncClient.PullResult ok = client.pullOnce("g1", initial, 2);
                equal(ids(ok.events), "e1,e2", "client connection usable after server error");
            }
            limitHarness.awaitClean();
        } finally {
            limitHarness.close();
        }

        // C) 连接级请求数上限：超过 maxRequests 的下一个请求收到错误，随后连接结束。
        ServerHarness capHarness = ServerHarness.start(store, 2000, 2);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    capHarness.port())) {
                SyncCursor initial = SyncCursor.initial("g1");
                equal(ids(client.pullOnce("g1", initial, 1).events), "e1",
                        "request cap first request");
                equal(ids(client.pullOnce("g1", initial, 1).events), "e1",
                        "request cap second request");
                SyncWireException capped = expectWireError(
                        () -> client.pullOnce("g1", initial, 1),
                        SyncWire.STATUS_LIMIT_EXCEEDED, "request cap exceeded");
                checkContains(capped.getMessage(), "max requests",
                        "request cap error message");
                expectThrows(IOException.class, () -> client.pullOnce("g1", initial, 1),
                        "connection ends after request cap");
            }
            capHarness.awaitClean();
        } finally {
            capHarness.close();
        }
    }

    static void serverStoreFailures() throws Exception {
        final ReplicaEventStore healthy = new EventLogReplicaStore(sampleLog());
        final int[] calls = {0};
        ReplicaEventStore flaky = new ReplicaEventStore() {
            @Override
            public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
                calls[0]++;
                if (calls[0] == 1) throw new IllegalStateException("store boom");
                if (calls[0] == 2) {
                    return Collections.singletonList(
                            ev("wrong-group", "g2", "zoe", 9, 99, "bad"));
                }
                return healthy.eventsAfter(groupId, cursor, limit);
            }

            @Override
            public MergeResult merge(String sourceId, String groupId, List<Event> page,
                                     long now) {
                return healthy.merge(sourceId, groupId, page, now);
            }
        };
        ServerHarness harness = ServerHarness.start(flaky, 2000, 16);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                SyncCursor initial = SyncCursor.initial("g1");
                SyncWireException failure = expectWireError(
                        () -> client.pullOnce("g1", initial, 1),
                        SyncWire.STATUS_INTERNAL_ERROR, "store exception becomes INTERNAL_ERROR");
                checkContains(failure.getMessage(), "store boom", "store exception message");
                SyncWireException invalidPage = expectWireError(
                        () -> client.pullOnce("g1", initial, 1),
                        SyncWire.STATUS_INTERNAL_ERROR, "invalid store page becomes INTERNAL_ERROR");
                checkContains(invalidPage.getMessage(), "invalid page",
                        "invalid store page message");
                ReplicaSyncClient.PullResult ok = client.pullOnce("g1", initial, 1);
                equal(ids(ok.events), "e1", "connection survives store failures");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void serverOversizeResponseError() throws Exception {
        final ReplicaEventStore healthy = new EventLogReplicaStore(sampleLog());
        final boolean[] first = {true};
        final Event oversize = new Event("too-big", "community-1", "g1", "alice",
                1, 1, 10, Event.TYPE_MESSAGE,
                new byte[SyncWire.MAX_PAYLOAD_BYTES + 1], "", new byte[]{1});
        ReplicaEventStore store = new ReplicaEventStore() {
            @Override
            public List<Event> eventsAfter(String groupId, SyncCursor cursor, int limit) {
                if (first[0]) {
                    first[0] = false;
                    return Collections.singletonList(oversize);
                }
                return healthy.eventsAfter(groupId, cursor, limit);
            }

            @Override
            public MergeResult merge(String sourceId, String groupId, List<Event> page,
                                     long now) {
                return healthy.merge(sourceId, groupId, page, now);
            }
        };
        ServerHarness harness = ServerHarness.start(store, 2000, 16);
        try {
            try (ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    harness.port())) {
                SyncCursor initial = SyncCursor.initial("g1");
                SyncWireException error = expectWireError(
                        () -> client.pullOnce("g1", initial, 1),
                        SyncWire.STATUS_LIMIT_EXCEEDED,
                        "server oversize event becomes LIMIT_EXCEEDED");
                checkContains(error.getMessage(), "payload",
                        "server oversize event error message");
                ReplicaSyncClient.PullResult ok = client.pullOnce("g1", initial, 1);
                equal(ids(ok.events), "e1",
                        "connection usable after server oversize response error");
            }
            harness.awaitClean();
        } finally {
            harness.close();
        }
    }

    static void timeoutCloseAndWriteError() throws Exception {
        final ReplicaEventStore store = new EventLogReplicaStore(sampleLog());

        // A) 服务端读超时：serveConnection 以 SocketTimeoutException 退出并关闭 peer。
        ServerHarness timeoutHarness = ServerHarness.start(store, 200, 8);
        try {
            Socket raw = new Socket("127.0.0.1", timeoutHarness.port());
            try {
                raw.setSoTimeout(3000);
                timeoutHarness.join(5000);
                check(timeoutHarness.failure.get() instanceof SocketTimeoutException,
                        "idle server connection times out: " + timeoutHarness.failure.get());
                equal(raw.getInputStream().read(), -1,
                        "server closed idle connection after timeout");
            } finally {
                raw.close();
            }
        } finally {
            timeoutHarness.close();
        }

        // B) 客户端读超时：自有 Socket 自动关闭，mock 服务端观察到 EOF。
        final ServerSocket mockListener = new ServerSocket(0, 1,
                InetAddress.getByName("127.0.0.1"));
        final AtomicReference<Throwable> mockFailure = new AtomicReference<>();
        final AtomicBoolean sawClientClose = new AtomicBoolean(false);
        Thread mockThread = new Thread(() -> {
            try (Socket accepted = mockListener.accept()) {
                accepted.setSoTimeout(3000);
                DataInputStream in = new DataInputStream(
                        new BufferedInputStream(accepted.getInputStream()));
                SyncWire.Request request = SyncWire.readRequest(in);
                if (!"g1".equals(request.groupId)) {
                    throw new AssertionError("mock received wrong group");
                }
                // 故意不回响应，等待客户端超时并关闭连接。
                int next = in.read();
                sawClientClose.set(next == -1);
            } catch (Throwable t) {
                mockFailure.set(t);
            }
        }, "syncwire-test-mock-server");
        mockThread.setDaemon(true);
        mockThread.start();
        try {
            ReplicaSyncClient client = new ReplicaSyncClient("127.0.0.1",
                    mockListener.getLocalPort(), 1000, 200);
            try {
                expectThrows(SocketTimeoutException.class,
                        () -> client.pullOnce("g1", SyncCursor.initial("g1"), 1),
                        "client read timeout");
                expectThrows(IOException.class,
                        () -> client.pullOnce("g1", SyncCursor.initial("g1"), 1),
                        "client closed after timeout");
            } finally {
                client.close();
            }
            mockThread.join(3000);
            check(!mockThread.isAlive(), "mock server thread finished");
            check(mockFailure.get() == null, "mock server failure=" + mockFailure.get());
            check(sawClientClose.get(), "client timeout closed owned socket (server saw EOF)");
        } finally {
            mockListener.close();
            mockThread.interrupt();
        }

        // C) 外部 Socket 所有权：client.close() 不关闭调用方的 Socket。
        final ServerSocket externalListener = new ServerSocket(0, 1,
                InetAddress.getByName("127.0.0.1"));
        final AtomicReference<Throwable> externalFailure = new AtomicReference<>();
        Thread externalThread = new Thread(() -> {
            try (Socket accepted = externalListener.accept()) {
                while (accepted.getInputStream().read() != -1) {
                    // 等待调用方关闭外部 Socket。
                }
            } catch (Throwable t) {
                externalFailure.set(t);
            }
        }, "syncwire-test-external-server");
        externalThread.setDaemon(true);
        externalThread.start();
        try {
            Socket external = new Socket("127.0.0.1", externalListener.getLocalPort());
            try {
                ReplicaSyncClient client = new ReplicaSyncClient(external);
                try {
                    client.close();
                    check(!external.isClosed(),
                            "caller-owned socket stays open after client.close()");
                    expectThrows(IOException.class,
                            () -> client.pullOnce("g1", SyncCursor.initial("g1"), 1),
                            "externally owned client is unusable after close");
                } finally {
                    client.close();
                }
            } finally {
                external.close();
            }
            externalThread.join(3000);
            check(!externalThread.isAlive(), "external ownership mock finished");
            check(externalFailure.get() == null,
                    "external ownership mock failure=" + externalFailure.get());
        } finally {
            externalListener.close();
            externalThread.interrupt();
        }

        // D) 干净 EOF：连接后立即关闭，服务端正常返回，不抛异常也不死循环。
        ServerHarness eofHarness = ServerHarness.start(store, 2000, 8);
        try {
            Socket raw = new Socket("127.0.0.1", eofHarness.port());
            raw.close();
            eofHarness.awaitClean();
        } finally {
            eofHarness.close();
        }

        // E) 帧内截断：客户端写 5 字节后关闭，服务端抛不可恢复协议错误并结束。
        ServerHarness cutHarness = ServerHarness.start(store, 2000, 8);
        try {
            Socket raw = new Socket("127.0.0.1", cutHarness.port());
            raw.getOutputStream().write(new byte[]{0x42, 0x55, 0x52, 0x57, 0x00});
            raw.getOutputStream().flush();
            raw.close();
            cutHarness.join(5000);
            check(cutHarness.failure.get() instanceof SyncWireException,
                    "partial header raises SyncWireException: " + cutHarness.failure.get());
            check(!((SyncWireException) cutHarness.failure.get()).isRecoverable(),
                    "partial header error is nonrecoverable");
        } finally {
            cutHarness.close();
        }

        // F) 写失败：使用内存 Mock Socket 让响应写入立即抛 IOException；
        //    serveConnection 必须退出并关闭 Socket，不能吞异常重试。
        ReplicaSyncServer writeServer = new ReplicaSyncServer(store, 500, 8);
        ByteArrayOutputStream requestBytes = new ByteArrayOutputStream();
        SyncWire.writeRequest(new DataOutputStream(requestBytes),
                new SyncWire.Request("g1", SyncCursor.initial("g1"), 1));
        final byte[] requestFrame = requestBytes.toByteArray();
        final AtomicBoolean failingClosed = new AtomicBoolean(false);
        Socket failingSocket = new Socket() {
            @Override
            public synchronized void setSoTimeout(int timeout) {
                // already in-memory; no socket option to set
            }

            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(requestFrame);
            }

            @Override
            public OutputStream getOutputStream() {
                return new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("write boom");
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        throw new IOException("write boom");
                    }
                };
            }

            @Override
            public void close() {
                failingClosed.set(true);
            }
        };
        try {
            expectThrows(IOException.class, () -> writeServer.serveConnection(failingSocket),
                    "write failure propagates and stops connection");
            check(failingClosed.get(), "write failure still closes peer socket");
        } finally {
            writeServer.close();
        }
    }

    // ------------------------------------------------------------------ fixtures & helpers

    static EventLog sampleLog() {
        EventLog log = new EventLog();
        log.addAll(Arrays.asList(
                ev("e4", "g1", "alice", 2, 3, "four"),
                ev("e3", "g1", "carol", 1, 2, "three"),
                ev("x1", "g2", "zoe", 1, 2, "other"),
                ev("e1", "g1", "alice", 1, 1, "one"),
                ev("e5", "g1", "bob", 2, 3, "five"),
                ev("e2", "g1", "bob", 1, 2, "two")));
        return log;
    }

    static Event ev(String id, String group, String author, long seq, long lamport,
                    String payload) {
        return new Event(id, "community-1", group, author, seq, lamport,
                1_700_000_000_000L + lamport, Event.TYPE_MESSAGE,
                payload.getBytes(StandardCharsets.UTF_8), "prev-" + id, new byte[]{1, 2, 3});
    }

    static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static String ids(List<Event> events) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).id);
        }
        return sb.toString();
    }

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static void equal(Object actual, Object expected, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    static void checkLong(long actual, long expected, String label) {
        if (actual != expected) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    static void checkContains(String text, String part, String label) {
        if (text == null || !text.contains(part)) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " text=" + text + " missing=" + part);
        }
        checks++;
    }

    interface Action {
        void run() throws Throwable;
    }

    static void expectThrows(Class<? extends Throwable> expected, Action action, String label) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                checks++;
                return;
            }
            throw new AssertionError("CHECK FAILED: " + label
                    + " wrong exception=" + t, t);
        }
        throw new AssertionError("CHECK FAILED: " + label + " did not throw");
    }

    static SyncWireException expectWireError(Action action, int expectedStatus, String label) {
        try {
            action.run();
        } catch (SyncWireException e) {
            if (e.getStatus() != expectedStatus) {
                throw new AssertionError("CHECK FAILED: " + label
                        + " expected status=" + expectedStatus
                        + " actual=" + e.getStatus() + " message=" + e.getMessage(), e);
            }
            checks++;
            return e;
        } catch (Throwable t) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " wrong exception=" + t, t);
        }
        throw new AssertionError("CHECK FAILED: " + label + " did not throw");
    }

    static DataInputStream input(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }

    static SyncWire.Request roundTripRequest(String groupId, SyncCursor cursor, int limit)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        SyncWire.writeRequest(new DataOutputStream(bytes),
                new SyncWire.Request(groupId, cursor, limit));
        return SyncWire.readRequest(input(bytes.toByteArray()));
    }

    // ---- independent raw frame constructors for malformed-input tests

    static byte[] frame(int type, byte[] body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(SyncWire.MAGIC);
        out.writeShort(SyncWire.VERSION);
        out.writeByte(type);
        out.writeByte(0);
        out.writeInt(body.length);
        out.write(body);
        out.flush();
        return bytes.toByteArray();
    }

    static void writeRawFrame(DataOutputStream out, int type, byte[] body) throws IOException {
        out.write(frame(type, body));
        out.flush();
    }

    static void rawString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = utf8(value);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static void rawBytes(DataOutputStream out, byte[] value) throws IOException {
        out.writeInt(value.length);
        out.write(value);
    }

    static byte[] rawRequestBody(String groupId, long lamport, String authorId, String id,
                                 int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        rawString(out, groupId);
        out.writeLong(lamport);
        rawString(out, authorId);
        rawString(out, id);
        out.writeInt(limit);
        out.flush();
        return bytes.toByteArray();
    }

    static byte[] rawEventBody(String id, String communityId, String groupId,
                               String authorId, long authorSeq, long lamport, long timestamp,
                               String type, byte[] payload, String prevHash, byte[] signature)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        rawString(out, id);
        rawString(out, communityId);
        rawString(out, groupId);
        rawString(out, authorId);
        out.writeLong(authorSeq);
        out.writeLong(lamport);
        out.writeLong(timestamp);
        rawString(out, type);
        rawBytes(out, payload);
        rawString(out, prevHash);
        rawBytes(out, signature);
        out.flush();
        return bytes.toByteArray();
    }

    static byte[] rawEventBody(Event event) throws IOException {
        return rawEventBody(event.id, event.communityId, event.groupId, event.authorId,
                event.authorSeq, event.lamport, event.timestamp, event.type, event.payload,
                event.prevHash, event.signature);
    }

    static byte[] rawResponseBody(int status, String error, int eventCount,
                                  List<byte[]> rawEvents) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(status);
        rawString(out, error);
        out.writeInt(eventCount);
        for (byte[] event : rawEvents) {
            out.write(event);
        }
        out.flush();
        return bytes.toByteArray();
    }

    static SyncWire.Response readRawResponse(byte[] body) throws IOException {
        return SyncWire.readResponse(input(frame(SyncWire.TYPE_RESPONSE, body)));
    }

    static final class ServerHarness implements AutoCloseable {
        final ServerSocket listener;
        final ReplicaSyncServer server;
        final Thread thread;
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        private ServerHarness(ServerSocket listener, ReplicaSyncServer server) {
            this.listener = listener;
            this.server = server;
            this.thread = new Thread(() -> {
                try {
                    server.serveOne(listener);
                } catch (Throwable t) {
                    failure.set(t);
                }
            }, "syncwire-test-server");
            this.thread.setDaemon(true);
        }

        static ServerHarness start(ReplicaEventStore store, int soTimeoutMillis,
                                   int maxRequestsPerConnection) throws IOException {
            return start(store, soTimeoutMillis, maxRequestsPerConnection,
                    SyncEvents.MAX_PAGE_SIZE);
        }

        static ServerHarness start(ReplicaEventStore store, int soTimeoutMillis,
                                   int maxRequestsPerConnection, int maxEventsPerPage)
                throws IOException {
            ServerSocket listener = new ServerSocket(0, 50,
                    InetAddress.getByName("127.0.0.1"));
            ReplicaSyncServer server = new ReplicaSyncServer(store, soTimeoutMillis,
                    maxRequestsPerConnection, maxEventsPerPage);
            ServerHarness harness = new ServerHarness(listener, server);
            harness.thread.start();
            return harness;
        }

        int port() {
            return listener.getLocalPort();
        }

        void join(long millis) throws InterruptedException {
            thread.join(millis);
            if (thread.isAlive()) {
                throw new AssertionError("server thread still alive after " + millis + "ms");
            }
        }

        void awaitClean() throws InterruptedException {
            join(5000);
            Throwable t = failure.get();
            if (t != null) throw new AssertionError("server failed", t);
            checks++;
        }

        @Override
        public void close() {
            server.close();
            try {
                listener.close();
            } catch (IOException ignored) {
                // test cleanup
            }
            try {
                thread.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) thread.interrupt();
        }
    }

    /*
     * 编译/运行（Java 8 目标，仅 core 事件模型 + core.sync + syncnet + 测试）：
     *
     *   rm -rf /tmp/burrow-syncwire-classes
     *   mkdir -p /tmp/burrow-syncwire-classes
     *   javac --release 8 -encoding UTF-8 -d /tmp/burrow-syncwire-classes \
     *     app/java/org/securechat/mobile/core/Event.java \
     *     app/java/org/securechat/mobile/core/EventOrdering.java \
     *     app/java/org/securechat/mobile/core/EventLog.java \
     *     app/java/org/securechat/mobile/core/sync/*.java \
     *     app/java/org/securechat/mobile/core/syncnet/*.java \
     *     tests/SyncWireTest.java \
     *     tests/SyncCoreTest.java
     *   java -cp /tmp/burrow-syncwire-classes \
     *     org.securechat.mobile.core.syncnet.SyncWireTest
     *   java -cp /tmp/burrow-syncwire-classes \
     *     org.securechat.mobile.core.sync.SyncCoreTest
     *
     * 测试只绑定 127.0.0.1 随机端口，不使用外部网络。
     */
}
