package org.securechat.mobile.core.community;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.EventHasher;
import org.securechat.mobile.core.syncnet.AuthorKeyProvider;
import org.securechat.mobile.core.syncnet.Ed25519EventValidator;
import org.securechat.mobile.crypto.Identity;
import org.securechat.mobile.crypto.Primitives;

/**
 * 纯 JVM 测试：GroupMessageCrypto 的编码/AEAD 与 HostEventChain 的作者链/签名。
 *
 * <p>不依赖 Android、数据库、网络或 Gradle；只使用 BouncyCastle 轻量级原语
 * 和现有 org.json（仅为编译 Identity 的既有依赖）。</p>
 */
public final class GroupEventCoreTest {
    static int checks = 0;

    public static void main(String[] args) throws Exception {
        Identity keySource = Identity.generate();
        byte[] groupKey = keySource.edSeed.clone();
        checkLong(groupKey.length, 32L, "Identity can supply a 32-byte group key fixture");

        messageEncodingRoundTrip();
        cryptoRoundTrip(groupKey);
        authenticationFailures(groupKey);
        limitsAndKeyValidation(groupKey);
        malformedEncodings(groupKey);
        chainFromEmptyAndSignature();
        chainRestore();
        chainRejectsInvalidAndOverflow();
        chainConcurrent();

        System.out.println("GROUP_EVENT_CORE_TEST_OK checks=" + checks);
    }

    static void messageEncodingRoundTrip() {
        GroupMessage in = new GroupMessage("msg-1", GroupMessage.DIR_IN, "alice-id",
                "Alice 小明", "你好, Burrow!\n第二行 🐚", 1700000000123L, false);
        byte[] encoded = GroupMessageCrypto.encode(in);
        check(encoded.length > 0, "encoded message is non-empty");
        checkLong(encoded[0] & 0xFF, 1L, "message encoding version byte");
        checkLong(encoded[1] & 0xFF, 7L, "message encoding field count");

        GroupMessage decoded = GroupMessageCrypto.decode(encoded);
        equal(decoded.msgId, in.msgId, "msgId roundtrip");
        equal(decoded.dir, in.dir, "dir roundtrip");
        equal(decoded.fromId, in.fromId, "fromId roundtrip");
        equal(decoded.from, in.from, "from roundtrip");
        equal(decoded.text, in.text, "Unicode/newline text roundtrip");
        checkLong(decoded.ts, in.ts, "ts roundtrip");
        equal(decoded.read, in.read, "read=false roundtrip");

        GroupMessage out = new GroupMessage("msg-2", GroupMessage.DIR_OUT, "bob-id",
                "Bob", "short", 0L, true);
        GroupMessage outBack = GroupMessageCrypto.decode(GroupMessageCrypto.encode(out));
        equal(outBack.read, Boolean.TRUE, "read=true roundtrip");
        equal(outBack.text, out.text, "ASCII text roundtrip");
        checkLong(outBack.ts, 0L, "ts zero roundtrip");

        GroupMessage sys = new GroupMessage("sys-1", GroupMessage.DIR_SYS, "", "",
                "系统提示", 1700000000456L, true);
        GroupMessage sysBack = GroupMessageCrypto.decode(GroupMessageCrypto.encode(sys));
        equal(sysBack.dir, GroupMessage.DIR_SYS, "system dir");
        equal(sysBack.fromId, "", "system fromId may be empty");
        equal(sysBack.from, "", "system from may be empty");

        StringBuilder max = new StringBuilder(GroupMessageCrypto.MAX_TEXT_BYTES);
        for (int i = 0; i < GroupMessageCrypto.MAX_TEXT_BYTES; i++) max.append('a');
        GroupMessage maxText = new GroupMessage("max-text", GroupMessage.DIR_IN,
                "alice-id", "Alice", max.toString(), 1L, false);
        equal(GroupMessageCrypto.decode(GroupMessageCrypto.encode(maxText)).text.length(),
                GroupMessageCrypto.MAX_TEXT_BYTES, "max-size text roundtrip");

        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> new GroupMessage("too-long", GroupMessage.DIR_IN, "alice-id",
                        "Alice", max.toString() + "x", 1L, false),
                "text over limit rejected");
        expectReason(GroupMessageException.Reason.INVALID_UTF8,
                () -> new GroupMessage("bad-utf8", GroupMessage.DIR_IN, "alice-id",
                        "Alice", "bad\uD800text", 1L, false),
                "unpaired surrogate rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage(null, GroupMessage.DIR_IN, "a", "A", "x", 1L, true),
                "null msgId rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage("", GroupMessage.DIR_IN, "a", "A", "x", 1L, true),
                "empty msgId rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage("m", "sideways", "a", "A", "x", 1L, true),
                "unknown dir rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage("m", GroupMessage.DIR_IN, "", "A", "x", 1L, true),
                "non-system empty fromId rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage("m", GroupMessage.DIR_OUT, "a", "", "x", 1L, true),
                "non-system empty from rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage("m", GroupMessage.DIR_IN, "a", "A", "", 1L, true),
                "empty text rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> new GroupMessage("m", GroupMessage.DIR_IN, "a", "A", "x", -1L, true),
                "negative ts rejected");
        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> new GroupMessage(repeat('m', GroupMessageCrypto.MAX_MSG_ID_BYTES + 1),
                        GroupMessage.DIR_IN, "a", "A", "x", 1L, true),
                "overlong msgId rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(new byte[0]),
                "empty encoded message rejected");
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(null),
                "null encoded message rejected");
    }

    static void cryptoRoundTrip(byte[] key) {
        final String group = "group-a";
        GroupMessage message = new GroupMessage("msg-1", GroupMessage.DIR_IN, "alice-id",
                "Alice", "加密群消息 🐚", 1700000000999L, false);
        byte[] plaintext = GroupMessageCrypto.encode(message);

        byte[] payload1 = GroupMessageCrypto.encryptMessage(key, group, message);
        byte[] payload2 = GroupMessageCrypto.encryptMessage(key, group, message);
        checkLong(payload1[0] & 0xFF, GroupMessageCrypto.PAYLOAD_VERSION,
                "payload version byte");
        check(payload1.length > GroupMessageCrypto.HEADER_BYTES + GroupMessageCrypto.TAG_BYTES,
                "payload has nonce/ciphertext/tag");
        checkLong(payload1.length,
                GroupMessageCrypto.HEADER_BYTES + plaintext.length + GroupMessageCrypto.TAG_BYTES,
                "payload length is header + plaintext + tag");

        byte[] nonce1 = Arrays.copyOfRange(payload1, 1, GroupMessageCrypto.HEADER_BYTES);
        byte[] nonce2 = Arrays.copyOfRange(payload2, 1, GroupMessageCrypto.HEADER_BYTES);
        checkLong(nonce1.length, 12L, "nonce length");
        check(!Arrays.equals(nonce1, nonce2), "two encryptions use different random nonces");
        check(!Arrays.equals(payload1, payload2), "ciphertext differs with random nonce");

        checkBytes(GroupMessageCrypto.decrypt(key, group, payload1), plaintext,
                "raw decrypt returns encoded plaintext");
        GroupMessage back = GroupMessageCrypto.decryptMessage(key, group, payload1);
        equal(back.msgId, message.msgId, "decryptMessage msgId");
        equal(back.from, message.from, "decryptMessage from");
        equal(back.text, message.text, "decryptMessage text");
        checkLong(back.ts, message.ts, "decryptMessage ts");
        equal(back.read, message.read, "decryptMessage read");
        equal(GroupMessageCrypto.decryptMessage(key, group, payload2).text,
                message.text, "second nonce also decrypts");

        checkArrays(GroupMessageCrypto.associatedData(group),
                ("burrow-group-msg-v1|" + group).getBytes(StandardCharsets.UTF_8),
                "associated data is domain/version/groupId bound");

        byte[] raw = new byte[]{0, 1, 2, (byte) 0xFF, 7, 8, 9};
        byte[] rawPayload = GroupMessageCrypto.encrypt(key, group, raw);
        checkBytes(GroupMessageCrypto.decrypt(key, group, rawPayload), raw,
                "raw encrypt/decrypt roundtrip");
        byte[] emptyPayload = GroupMessageCrypto.encrypt(key, group, new byte[0]);
        checkLong(emptyPayload.length,
                GroupMessageCrypto.HEADER_BYTES + GroupMessageCrypto.TAG_BYTES,
                "raw empty plaintext payload length");
        checkBytes(GroupMessageCrypto.decrypt(key, group, emptyPayload), new byte[0],
                "raw empty plaintext roundtrip");
    }

    static void authenticationFailures(byte[] key) {
        final String group = "group-a";
        final GroupMessage message = new GroupMessage("msg-auth", GroupMessage.DIR_OUT,
                "alice-id", "Alice", "authenticated", 1700000001111L, true);
        final byte[] plaintext = GroupMessageCrypto.encode(message);
        final byte[] payload = GroupMessageCrypto.encryptMessage(key, group, message);

        final byte[] wrongKey = key.clone();
        wrongKey[0] ^= 0x01;
        expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                () -> GroupMessageCrypto.decrypt(wrongKey, group, payload),
                "wrong key rejected");
        expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                () -> GroupMessageCrypto.decryptMessage(wrongKey, group, payload),
                "wrong key rejected by decryptMessage");
        expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                () -> GroupMessageCrypto.decrypt(key, "group-b", payload),
                "wrong groupId rejected");
        expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                () -> GroupMessageCrypto.decryptMessage(key, "group-b", payload),
                "wrong groupId rejected by decryptMessage");

        int[] tamperOffsets = new int[]{GroupMessageCrypto.HEADER_BYTES, payload.length - 1};
        for (final int offset : tamperOffsets) {
            final byte[] tampered = payload.clone();
            tampered[offset] ^= 0x01;
            expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                    () -> GroupMessageCrypto.decrypt(key, group, tampered),
                    "tampered ciphertext/tag at " + offset + " rejected");
        }
        final byte[] nonceTampered = payload.clone();
        nonceTampered[1] ^= 0x01;
        expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                () -> GroupMessageCrypto.decrypt(key, group, nonceTampered),
                "tampered nonce rejected");
        final byte[] versionTampered = payload.clone();
        versionTampered[0] = 2;
        expectReason(GroupMessageException.Reason.UNSUPPORTED_VERSION,
                () -> GroupMessageCrypto.decrypt(key, group, versionTampered),
                "unknown payload version rejected before decryption");

        // 用同一密钥和“另一个群”的 AD 直接加密，证明 AD 确实绑定了 groupId。
        final byte[] nonce = Primitives.randomBytes(GroupMessageCrypto.NONCE_BYTES);
        final byte[] adOther = GroupMessageCrypto.associatedData("group-b");
        final byte[] ctOther = Primitives.aeadEncrypt(key, nonce, plaintext, adOther);
        final byte[] forged = concat(new byte[]{(byte) GroupMessageCrypto.PAYLOAD_VERSION},
                nonce, ctOther);
        expectReason(GroupMessageException.Reason.AUTHENTICATION_FAILED,
                () -> GroupMessageCrypto.decrypt(key, group, forged),
                "payload encrypted under another group AD does not decrypt here");
        equal(GroupMessageCrypto.decryptMessage(key, "group-b", forged).msgId,
                message.msgId, "same payload verifies only under its bound group");
    }

    static void limitsAndKeyValidation(byte[] key) {
        final String group = "group-a";
        final GroupMessage message = new GroupMessage("m", GroupMessage.DIR_IN,
                "a", "A", "x", 1L, true);
        final byte[] payload = GroupMessageCrypto.encryptMessage(key, group, message);

        expectReason(GroupMessageException.Reason.INVALID_KEY,
                () -> GroupMessageCrypto.encrypt(null, group, new byte[1]),
                "null key encrypt");
        expectReason(GroupMessageException.Reason.INVALID_KEY,
                () -> GroupMessageCrypto.encrypt(new byte[31], group, new byte[1]),
                "31-byte key encrypt");
        expectReason(GroupMessageException.Reason.INVALID_KEY,
                () -> GroupMessageCrypto.encrypt(new byte[33], group, new byte[1]),
                "33-byte key encrypt");
        expectReason(GroupMessageException.Reason.INVALID_KEY,
                () -> GroupMessageCrypto.decrypt(new byte[31], group, payload),
                "wrong-length key decrypt");
        expectReason(GroupMessageException.Reason.INVALID_KEY,
                () -> GroupMessageCrypto.encryptMessage(new byte[31], group, message),
                "wrong key length encryptMessage");

        expectReason(GroupMessageException.Reason.INVALID_PLAINTEXT,
                () -> GroupMessageCrypto.encrypt(key, group, null),
                "null raw plaintext");
        final byte[] tooLargePlaintext =
                new byte[GroupMessageCrypto.MAX_PLAINTEXT_BYTES + 1];
        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> GroupMessageCrypto.encrypt(key, group, tooLargePlaintext),
                "raw plaintext over limit");

        expectReason(GroupMessageException.Reason.INVALID_PAYLOAD,
                () -> GroupMessageCrypto.decrypt(key, group, null),
                "null payload");
        expectReason(GroupMessageException.Reason.INVALID_PAYLOAD,
                () -> GroupMessageCrypto.decrypt(key, group, new byte[0]),
                "empty payload");
        expectReason(GroupMessageException.Reason.INVALID_PAYLOAD,
                () -> GroupMessageCrypto.decrypt(key, group,
                        Arrays.copyOf(payload, GroupMessageCrypto.HEADER_BYTES
                                + GroupMessageCrypto.TAG_BYTES - 1)),
                "truncated payload");
        final byte[] hugePayload =
                new byte[GroupMessageCrypto.MAX_PAYLOAD_BYTES + 1];
        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> GroupMessageCrypto.decrypt(key, group, hugePayload),
                "payload over limit");
        final byte[] hugePayloadForMessage = new byte[GroupMessageCrypto.MAX_PAYLOAD_BYTES + 1];
        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> GroupMessageCrypto.decryptMessage(key, group, hugePayloadForMessage),
                "decryptMessage payload over limit");

        expectReason(GroupMessageException.Reason.INVALID_GROUP,
                () -> GroupMessageCrypto.encrypt(key, null, new byte[1]),
                "null groupId");
        expectReason(GroupMessageException.Reason.INVALID_GROUP,
                () -> GroupMessageCrypto.encrypt(key, "   ", new byte[1]),
                "blank groupId");
        expectReason(GroupMessageException.Reason.INVALID_GROUP,
                () -> GroupMessageCrypto.associatedData(""),
                "empty groupId for AD");
        final String tooLongGroup = repeat('g', GroupMessageCrypto.MAX_GROUP_ID_BYTES + 1);
        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> GroupMessageCrypto.encrypt(key, tooLongGroup, new byte[1]),
                "overlong groupId");

        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.encode(null),
                "encode null message");
    }

    static void malformedEncodings(byte[] key) {
        final String group = "group-a";
        final byte[] valid = GroupMessageCrypto.encode(new GroupMessage("m1",
                GroupMessage.DIR_IN, "alice-id", "Alice", "hello", 1700000000000L, false));

        final byte[] wrongVersion = valid.clone();
        wrongVersion[0] = 2;
        expectReason(GroupMessageException.Reason.UNSUPPORTED_VERSION,
                () -> GroupMessageCrypto.decode(wrongVersion),
                "unknown message version");

        final byte[] wrongCount = valid.clone();
        wrongCount[1] = 6;
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(wrongCount),
                "wrong field count");

        final byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(trailing),
                "trailing byte rejected");

        final byte[] truncated = Arrays.copyOf(valid, valid.length - 1);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(truncated),
                "truncated field rejected");

        byte[][] f = fieldsFor("m1", "in", "alice-id", "Alice",
                bytes("hello"), 1700000000000L, 1);
        byte[][] missingText = new byte[][]{f[0], f[1], f[2], f[3], f[5], f[6]};
        final byte[] missingTextPlain = buildPlaintext(missingText);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(missingTextPlain),
                "missing text field rejected");

        byte[][] reordered = new byte[][]{f[0], f[1], f[2], f[3], f[5], f[4], f[6]};
        final byte[] reorderedPlain = buildPlaintext(reordered);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(reorderedPlain),
                "reordered fields rejected");

        byte[][] duplicate = new byte[][]{f[0], f[1], f[2], f[3], f[3], f[5], f[6]};
        final byte[] duplicatePlain = buildPlaintext(duplicate);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(duplicatePlain),
                "duplicate field tag rejected");

        byte[][] unknown = new byte[][]{f[0], f[1], f[2], f[3],
                tlv(9, bytes("x")), f[5], f[6]};
        final byte[] unknownPlain = buildPlaintext(unknown);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(unknownPlain),
                "unknown field tag rejected");

        byte[][] badTsLength = new byte[][]{f[0], f[1], f[2], f[3], f[4],
                tlv(6, new byte[7]), f[6]};
        final byte[] badTsPlain = buildPlaintext(badTsLength);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(badTsPlain),
                "bad ts field length rejected");

        byte[][] badReadValue = new byte[][]{f[0], f[1], f[2], f[3], f[4], f[5],
                tlv(7, new byte[]{2})};
        final byte[] badReadPlain = buildPlaintext(badReadValue);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(badReadPlain),
                "read flag other than 0/1 rejected");

        byte[][] badReadLength = new byte[][]{f[0], f[1], f[2], f[3], f[4], f[5],
                tlv(7, new byte[]{0, 1})};
        final byte[] badReadLengthPlain = buildPlaintext(badReadLength);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(badReadLengthPlain),
                "bad read field length rejected");

        byte[][] emptyId = new byte[][]{tlv(1, new byte[0]), f[1], f[2], f[3],
                f[4], f[5], f[6]};
        final byte[] emptyIdPlain = buildPlaintext(emptyId);
        expectReason(GroupMessageException.Reason.INVALID_MESSAGE,
                () -> GroupMessageCrypto.decode(emptyIdPlain),
                "empty msgId inside plaintext rejected");

        byte[][] overlongText = new byte[][]{f[0], f[1], f[2], f[3],
                tlv(5, repeat('t', GroupMessageCrypto.MAX_TEXT_BYTES + 1).getBytes(
                        StandardCharsets.UTF_8)), f[5], f[6]};
        final byte[] overlongTextPlain = buildPlaintext(overlongText);
        expectReason(GroupMessageException.Reason.LIMIT_EXCEEDED,
                () -> GroupMessageCrypto.decode(overlongTextPlain),
                "overlong decoded text rejected");

        byte[][] invalidUtf8 = fieldsFor("m1", "in", "alice-id", "Alice",
                new byte[]{(byte) 0xFF, (byte) 0xFE}, 1700000000000L, 1);
        final byte[] invalidUtf8Plain = buildPlaintext(invalidUtf8);
        expectReason(GroupMessageException.Reason.INVALID_UTF8,
                () -> GroupMessageCrypto.decode(invalidUtf8Plain),
                "invalid UTF-8 plaintext rejected");
        final byte[] invalidUtf8Payload =
                GroupMessageCrypto.encrypt(key, group, invalidUtf8Plain);
        expectReason(GroupMessageException.Reason.INVALID_UTF8,
                () -> GroupMessageCrypto.decryptMessage(key, group, invalidUtf8Payload),
                "authenticated but invalid UTF-8 message rejected");
    }

    static void chainFromEmptyAndSignature() {
        final String group = "group-chain";
        final String author = "alice";
        Identity alice = Identity.generate();
        byte[] groupKey = Identity.generate().edSeed.clone();
        HostEventChain chain = new HostEventChain(group, author, alice.edSeed);

        equal(chain.groupId(), group, "chain groupId");
        equal(chain.authorId(), author, "chain authorId");
        check(chain.lastEvent() == null, "empty chain has no last event");
        checkLong(chain.authorSeq(), 0L, "empty chain authorSeq");
        checkLong(chain.lamport(), 0L, "empty chain lamport");
        equal(chain.prevHash(), "", "empty chain prevHash");
        checkLong(chain.nextAuthorSeq(), 1L, "empty chain nextAuthorSeq");
        checkLong(chain.nextLamport(), 1L, "empty chain nextLamport");

        final GroupMessage m1 = new GroupMessage("m-1", GroupMessage.DIR_OUT, author,
                "Alice", "first", 1700000001000L, true);
        final GroupMessage m2 = new GroupMessage("m-2", GroupMessage.DIR_IN, "bob",
                "Bob", "second", 1700000002000L, false);
        final byte[] p1 = GroupMessageCrypto.encryptMessage(groupKey, group, m1);
        final byte[] p2 = GroupMessageCrypto.encryptMessage(groupKey, group, m2);

        Event e1 = chain.nextEvent("ev-1", "comm-1", 1700000001000L,
                Event.TYPE_MESSAGE, p1);
        equal(e1.id, "ev-1", "first event id");
        equal(e1.communityId, "comm-1", "first event communityId");
        equal(e1.groupId, group, "first event groupId");
        equal(e1.authorId, author, "first event authorId");
        checkLong(e1.authorSeq, 1L, "first event authorSeq");
        checkLong(e1.lamport, 1L, "first event lamport");
        checkLong(e1.timestamp, 1700000001000L, "first event timestamp");
        equal(e1.type, Event.TYPE_MESSAGE, "first event type");
        equal(e1.prevHash, "", "first event prevHash");
        checkBytes(e1.payload, p1, "first event payload");
        checkLong(e1.signature.length, 64L, "first event signature length");
        check(Primitives.ed25519Verify(alice.edPub, e1.signingMaterial(), e1.signature),
                "first event Ed25519 signature verifies");
        checkLong(chain.authorSeq(), 1L, "chain authorSeq after e1");
        checkLong(chain.lamport(), 1L, "chain lamport after e1");
        equal(chain.prevHash(), EventHasher.hashEvent(e1), "chain prevHash is EventHasher(e1)");

        Ed25519EventValidator validator = new Ed25519EventValidator(
                new AuthorKeyProvider() {
                    @Override
                    public byte[] publicKeyFor(String g, String a) {
                        return group.equals(g) && author.equals(a) ? alice.edPub : null;
                    }
                });
        validator.validate(group, e1);

        Event e2 = chain.nextEvent("ev-2", "comm-1", 1700000002000L,
                Event.TYPE_MESSAGE, p2);
        checkLong(e2.authorSeq, 2L, "second event authorSeq");
        checkLong(e2.lamport, 2L, "second event lamport");
        equal(e2.prevHash, EventHasher.hashEvent(e1), "second event prevHash");
        validator.validate(group, e2);
        check(Primitives.ed25519Verify(alice.edPub, e2.signingMaterial(), e2.signature),
                "second event signature verifies");
        equal(GroupMessageCrypto.decryptMessage(groupKey, group, e2.payload).text,
                m2.text, "event payload decrypts to group message");

        Event e3 = chain.nextEvent("ev-3", "comm-1", 1700000003000L,
                Event.TYPE_MESSAGE, GroupMessageCrypto.encryptMessage(groupKey, group, m1));
        checkLong(e3.authorSeq, 3L, "third event authorSeq");
        checkLong(e3.lamport, 3L, "third event lamport");
        equal(e3.prevHash, EventHasher.hashEvent(e2), "third event prevHash");
        validator.validate(group, e3);
        equal(chain.lastEvent().id, "ev-3", "lastEvent after third event");
        equal(chain.prevHash(), EventHasher.hashEvent(e3), "chain prevHash after third event");

        // 回调签名：签名原文必须与返回事件完全一致。
        final byte[][] captured = new byte[1][];
        HostEventChain callbackChain = new HostEventChain(group, author,
                signingMaterial -> {
                    captured[0] = signingMaterial.clone();
                    return Primitives.ed25519Sign(alice.edSeed, signingMaterial);
                });
        Event callbackEvent = callbackChain.nextEvent("ev-cb", "comm-1",
                1700000004000L, Event.TYPE_MESSAGE, p1);
        checkArrays(captured[0], callbackEvent.signingMaterial(),
                "signer callback receives event.signingMaterial()");
        validator.validate(group, callbackEvent);

        // id 不参与签名：相同字段、不同 id 的两个首事件签名相同。
        HostEventChain chainA = new HostEventChain(group, author, alice.edSeed);
        HostEventChain chainB = new HostEventChain(group, author, alice.edSeed);
        Event idA = chainA.nextEvent("id-A", "comm-1", 1700000005000L,
                Event.TYPE_MESSAGE, p1);
        Event idB = chainB.nextEvent("id-B", "comm-1", 1700000005000L,
                Event.TYPE_MESSAGE, p1);
        check(!idA.id.equals(idB.id), "fixture event ids differ");
        checkArrays(idA.signingMaterial(), idB.signingMaterial(),
                "event id is absent from signingMaterial");
        checkArrays(idA.signature, idB.signature,
                "different ids produce the same deterministic signature");
        validator.validate(group, idA);
        validator.validate(group, idB);
    }

    static void chainRestore() {
        final String group = "group-restore";
        final String author = "alice";
        Identity alice = Identity.generate();
        byte[] groupKey = Identity.generate().edSeed.clone();
        HostEventChain original = new HostEventChain(group, author, alice.edSeed);
        HostEventChain emptyFromNull = new HostEventChain(group, author,
                alice.edSeed, null);
        check(emptyFromNull.lastEvent() == null, "null lastEvent starts empty chain");
        checkLong(emptyFromNull.authorSeq(), 0L, "null lastEvent authorSeq");

        byte[] p1 = GroupMessageCrypto.encryptMessage(groupKey, group,
                new GroupMessage("r-1", GroupMessage.DIR_IN, author, "Alice",
                        "one", 1700000010000L, false));
        byte[] p2 = GroupMessageCrypto.encryptMessage(groupKey, group,
                new GroupMessage("r-2", GroupMessage.DIR_OUT, author, "Alice",
                        "two", 1700000011000L, true));
        Event e1 = original.nextEvent("ev-r1", "comm-r", 1700000010000L,
                Event.TYPE_MESSAGE, p1);
        Event e2 = original.nextEvent("ev-r2", "comm-r", 1700000011000L,
                Event.TYPE_MESSAGE, p2);

        HostEventChain restored = new HostEventChain(group, author,
                alice.edSeed, e2);
        checkLong(restored.authorSeq(), 2L, "restored authorSeq");
        checkLong(restored.lamport(), 2L, "restored lamport");
        equal(restored.prevHash(), EventHasher.hashEvent(e2),
                "restored prevHash recomputed by EventHasher");
        equal(restored.lastEvent().id, "ev-r2", "restored lastEvent id");
        checkLong(restored.lastEvent().authorSeq, 2L, "restored lastEvent seq");

        final String nextGroup = group;
        final String nextAuthor = author;
        final byte[] nextPayload = GroupMessageCrypto.encryptMessage(groupKey, group,
                new GroupMessage("r-3", GroupMessage.DIR_IN, "bob", "Bob",
                        "three", 1700000012000L, false));
        HostEventChain restoredAgain = new HostEventChain(group, author,
                alice.edSeed, restored.lastEvent());
        Event e3 = restoredAgain.nextEvent("ev-r3", "comm-r", 1700000012000L,
                Event.TYPE_MESSAGE, nextPayload);
        checkLong(e3.authorSeq, 3L, "continued chain authorSeq");
        checkLong(e3.lamport, 3L, "continued chain lamport");
        equal(e3.prevHash, EventHasher.hashEvent(e2),
                "continued chain prevHash");
        equal(GroupMessageCrypto.decryptMessage(groupKey, group, e3.payload).msgId,
                "r-3", "continued chain payload decrypts");

        Ed25519EventValidator validator = new Ed25519EventValidator(
                new AuthorKeyProvider() {
                    @Override
                    public byte[] publicKeyFor(String g, String a) {
                        return nextGroup.equals(g) && nextAuthor.equals(a)
                                ? alice.edPub : null;
                    }
                });
        validator.validate(group, e3);
        checkLong(restoredAgain.authorSeq(), 3L, "state seq after continued event");
        checkLong(restoredAgain.lamport(), 3L, "state lamport after continued event");

        HostEventChain observedClock = new HostEventChain(group, author, alice.edSeed);
        observedClock.observeLamport(41L);
        checkLong(observedClock.authorSeq(), 0L, "observing lamport does not change authorSeq");
        checkLong(observedClock.lamport(), 41L, "observeLamport raises clock");
        Event observedEvent = observedClock.nextEvent("ev-observed", "comm-r",
                1700000013000L, Event.TYPE_MESSAGE, nextPayload);
        checkLong(observedEvent.authorSeq, 1L, "observed clock first event seq");
        checkLong(observedEvent.lamport, 42L, "next event uses observed clock + 1");
        equal(observedEvent.prevHash, "", "observed clock does not change prevHash");
        observedClock.observeLamport(10L);
        checkLong(observedClock.lamport(), 42L, "observeLamport never moves clock backwards");
        observedClock.observeLamport(100L);
        checkLong(observedClock.lamport(), 100L, "observeLamport advances clock again");
        expectThrows(IllegalArgumentException.class,
                () -> observedClock.observeLamport(-1L),
                "observeLamport rejects negative clock");
    }

    static void chainRejectsInvalidAndOverflow() {
        final String group = "group-invalid";
        final String author = "alice";
        final Identity alice = Identity.generate();
        final byte[] payload = bytes("payload");
        final long ts = 1700000020000L;

        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain(null, author, alice.edSeed),
                "null chain groupId");
        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain(group, "  ", alice.edSeed),
                "blank chain authorId");
        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain(group, author, new byte[31]),
                "short signing seed");
        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain(group, author, (byte[]) null),
                "null signing seed");
        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain(group, author, (HostEventChain.Signer) null),
                "null signer");

        HostEventChain chain = new HostEventChain(group, author, alice.edSeed);
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent(null, "comm", ts, Event.TYPE_MESSAGE, payload),
                "null event id");
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent("", "comm", ts, Event.TYPE_MESSAGE, payload),
                "empty event id");
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent("   ", "comm", ts, Event.TYPE_MESSAGE, payload),
                "blank event id");
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent("id", null, ts, Event.TYPE_MESSAGE, payload),
                "null communityId");
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent("id", "comm", -1L, Event.TYPE_MESSAGE, payload),
                "negative timestamp");
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent("id", "comm", ts, "", payload),
                "empty event type");
        expectThrows(IllegalArgumentException.class,
                () -> chain.nextEvent("id", "comm", ts, Event.TYPE_MESSAGE, null),
                "null event payload");
        checkLong(chain.authorSeq(), 0L, "invalid calls do not advance authorSeq");
        check(chain.lastEvent() == null, "invalid calls do not install lastEvent");

        final int[] signerCalls = new int[]{0};
        HostEventChain badSigner = new HostEventChain(group, author,
                signingMaterial -> {
                    signerCalls[0]++;
                    return new byte[63];
                });
        expectThrows(IllegalStateException.class,
                () -> badSigner.nextEvent("bad-sig", "comm", ts,
                        Event.TYPE_MESSAGE, payload),
                "short signer output rejected");
        checkLong(signerCalls[0], 1L, "bad signer was called once");
        check(badSigner.lastEvent() == null, "failed signing does not install event");
        checkLong(badSigner.authorSeq(), 0L, "failed signing does not advance seq");

        HostEventChain throwingSigner = new HostEventChain(group, author,
                signingMaterial -> {
                    throw new IllegalStateException("signer unavailable");
                });
        expectThrows(IllegalStateException.class,
                () -> throwingSigner.nextEvent("throw", "comm", ts,
                        Event.TYPE_MESSAGE, payload),
                "signer exception is surfaced");
        check(throwingSigner.lastEvent() == null,
                "throwing signer does not install event");
        checkLong(throwingSigner.authorSeq(), 0L,
                "throwing signer does not advance seq");

        HostEventChain source = new HostEventChain(group, author, alice.edSeed);
        Event first = source.nextEvent("ev-first", "comm", ts,
                Event.TYPE_MESSAGE, payload);
        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain("other-group", author, alice.edSeed, first),
                "restore rejects group mismatch");
        expectThrows(IllegalArgumentException.class,
                () -> new HostEventChain(group, "bob", alice.edSeed, first),
                "restore rejects author mismatch");

        Event seqMax = new Event("seq-max", "comm", group, author,
                Long.MAX_VALUE, 7L, ts, Event.TYPE_MESSAGE, payload, "", new byte[0]);
        final HostEventChain seqOverflow = new HostEventChain(group, author,
                alice.edSeed, seqMax);
        expectThrows(IllegalStateException.class,
                () -> seqOverflow.nextEvent("after-seq-max", "comm", ts,
                        Event.TYPE_MESSAGE, payload),
                "authorSeq overflow at Long.MAX_VALUE");
        checkLong(seqOverflow.authorSeq(), Long.MAX_VALUE, "seq overflow preserves state");
        equal(seqOverflow.lastEvent().id, "seq-max", "seq overflow preserves lastEvent");
        expectThrows(IllegalStateException.class,
                () -> seqOverflow.nextAuthorSeq(),
                "nextAuthorSeq reports overflow");

        Event lamportMax = new Event("lamport-max", "comm", group, author,
                1L, Long.MAX_VALUE, ts, Event.TYPE_MESSAGE, payload, "", new byte[0]);
        final HostEventChain lamportOverflow = new HostEventChain(group, author,
                alice.edSeed, lamportMax);
        expectThrows(IllegalStateException.class,
                () -> lamportOverflow.nextEvent("after-lamport-max", "comm", ts,
                        Event.TYPE_MESSAGE, payload),
                "lamport overflow at Long.MAX_VALUE");
        checkLong(lamportOverflow.authorSeq(), 1L,
                "lamport overflow does not advance seq");
        checkLong(lamportOverflow.lamport(), Long.MAX_VALUE,
                "lamport overflow preserves lamport");
        equal(lamportOverflow.lastEvent().id, "lamport-max",
                "lamport overflow preserves lastEvent");
        expectThrows(IllegalStateException.class,
                () -> lamportOverflow.nextLamport(),
                "nextLamport reports overflow");
    }

    static void chainConcurrent() throws Exception {
        final String group = "group-concurrent";
        final String author = "alice";
        final Identity alice = Identity.generate();
        final HostEventChain chain = new HostEventChain(group, author, alice.edSeed);
        final Ed25519EventValidator validator = new Ed25519EventValidator(
                new AuthorKeyProvider() {
                    @Override
                    public byte[] publicKeyFor(String g, String a) {
                        return group.equals(g) && author.equals(a) ? alice.edPub : null;
                    }
                });

        final int threads = 6;
        final int perThread = 12;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final List<Event> events = Collections.synchronizedList(new ArrayList<Event>());
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int worker = t;
            workers[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            Event event = chain.nextEvent("thread-" + worker + "-" + i,
                                    "comm-concurrent", 1700000030000L + i,
                                    Event.TYPE_MESSAGE, bytes("payload-" + worker + "-" + i));
                            events.add(event);
                        }
                    } catch (Throwable x) {
                        failure.compareAndSet(null, x);
                    }
                }
            }, "group-chain-test-" + t);
            workers[t].start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(10000L);
            if (worker.isAlive()) {
                throw new AssertionError("CHECK FAILED: worker did not finish");
            }
        }
        if (failure.get() != null) {
            throw new AssertionError("CHECK FAILED: concurrent nextEvent threw", failure.get());
        }
        checks++;

        final int total = threads * perThread;
        checkLong(events.size(), total, "concurrent event count");
        List<Event> sorted = new ArrayList<Event>(events);
        Collections.sort(sorted, new Comparator<Event>() {
            @Override
            public int compare(Event a, Event b) {
                return Long.compare(a.authorSeq, b.authorSeq);
            }
        });
        Set<String> ids = new HashSet<String>();
        String expectedPrev = "";
        for (int i = 0; i < total; i++) {
            Event event = sorted.get(i);
            checkLong(event.authorSeq, i + 1L, "concurrent seq " + (i + 1));
            checkLong(event.lamport, i + 1L, "concurrent lamport " + (i + 1));
            equal(event.prevHash, expectedPrev, "concurrent prevHash at seq " + (i + 1));
            check(ids.add(event.id), "concurrent event id unique: " + event.id);
            validator.validate(group, event);
            expectedPrev = EventHasher.hashEvent(event);
        }
        equal(chain.prevHash(), expectedPrev, "concurrent chain tip hash");
        checkLong(chain.authorSeq(), total, "concurrent final chain authorSeq");
        checkLong(chain.lamport(), total, "concurrent final chain lamport");
    }

    static byte[][] fieldsFor(String msgId, String dir, String fromId, String from,
                              byte[] textBytes, long ts, int read) {
        return new byte[][]{
                tlv(1, bytes(msgId)),
                tlv(2, bytes(dir)),
                tlv(3, bytes(fromId)),
                tlv(4, bytes(from)),
                tlv(5, textBytes),
                tlv(6, longBytes(ts)),
                tlv(7, new byte[]{(byte) read})
        };
    }

    static byte[] buildPlaintext(byte[]... fields) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(GroupMessageCrypto.MESSAGE_VERSION);
        out.write(fields.length);
        for (byte[] field : fields) {
            out.write(field, 0, field.length);
        }
        return out.toByteArray();
    }

    static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        out.write((value.length >>> 24) & 0xFF);
        out.write((value.length >>> 16) & 0xFF);
        out.write((value.length >>> 8) & 0xFF);
        out.write(value.length & 0xFF);
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    static byte[] longBytes(long value) {
        return new byte[]{
                (byte) (value >>> 56), (byte) (value >>> 48),
                (byte) (value >>> 40), (byte) (value >>> 32),
                (byte) (value >>> 24), (byte) (value >>> 16),
                (byte) (value >>> 8), (byte) value
        };
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) sb.append(c);
        return sb.toString();
    }

    static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError("CHECK FAILED: " + label);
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

    static void checkBytes(byte[] actual, byte[] expected, String label) {
        if (!Arrays.equals(actual, expected)) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " actualLength=" + (actual == null ? "null" : actual.length)
                    + " expectedLength=" + (expected == null ? "null" : expected.length));
        }
        checks++;
    }

    static void checkArrays(byte[] actual, byte[] expected, String label) {
        checkBytes(actual, expected, label);
    }

    static void expectReason(GroupMessageException.Reason reason, Runnable action,
                             String label) {
        try {
            action.run();
        } catch (GroupMessageException e) {
            if (e.getReason() != reason) {
                throw new AssertionError("CHECK FAILED: " + label
                        + " expectedReason=" + reason + " actualReason=" + e.getReason()
                        + " message=" + e.getMessage(), e);
            }
            checks++;
            return;
        } catch (Throwable t) {
            throw new AssertionError("CHECK FAILED: " + label
                    + " wrong exception=" + t, t);
        }
        throw new AssertionError("CHECK FAILED: " + label + " did not throw");
    }

    static void expectThrows(Class<? extends Throwable> expected, Runnable action,
                             String label) {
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

    /*
     * 编译/运行（Java 8 目标；纯 JVM，仅依赖现有 BouncyCastle 与 org.json）：
     *
     *   CP=sdk-dl/bcprov-jdk18on-1.78.1.jar:sdk-dl/json-20240303.jar
     *   rm -rf /tmp/burrow-group-event-classes && mkdir -p /tmp/burrow-group-event-classes
     *   javac --release 8 -encoding UTF-8 -cp "$CP" -d /tmp/burrow-group-event-classes \
     *     app/java/org/securechat/mobile/core/Event.java \
     *     app/java/org/securechat/mobile/core/sync/EventHasher.java \
     *     app/java/org/securechat/mobile/crypto/Primitives.java \
     *     app/java/org/securechat/mobile/crypto/ProtocolException.java \
     *     app/java/org/securechat/mobile/crypto/Identity.java \
     *     app/java/org/securechat/mobile/core/syncnet/AuthorKeyProvider.java \
     *     app/java/org/securechat/mobile/core/syncnet/EventValidationException.java \
     *     app/java/org/securechat/mobile/core/syncnet/EventValidator.java \
     *     app/java/org/securechat/mobile/core/syncnet/StructuralEventValidator.java \
     *     app/java/org/securechat/mobile/core/syncnet/Ed25519EventValidator.java \
     *     app/java/org/securechat/mobile/core/community/*.java \
     *     tests/GroupEventCoreTest.java
     *   java -cp "/tmp/burrow-group-event-classes:$CP" \
     *     org.securechat.mobile.core.community.GroupEventCoreTest
     */
}
