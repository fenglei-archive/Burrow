package org.securechat.mobile.core;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 可复制的社区/群事件。第一阶段只定义数据模型和签名原文，不直接绑定 Tor/I2P。
 *
 * 设计目标：
 * - 事件是不可变的，id 全局唯一；
 * - 每个 (groupId, authorId) 有作者自己的递增 authorSeq；
 * - lamport 只用于跨作者排序，不代表可信时间；
 * - payload 是上层加密后的不透明字节，传输节点无法读取正文；
 * - prevHash 指向同一作者在同一群的上一条事件，用于形成作者链和发现缺失。
 */
public final class Event {
    public static final String TYPE_MESSAGE = "message";
    public static final String TYPE_MEMBERSHIP = "membership";
    public static final String TYPE_GROUP_META = "group_meta";
    public static final String TYPE_PROFILE = "profile";
    public static final String TYPE_KEY_ROTATION = "key_rotation";

    public final String id;
    public final String communityId;
    public final String groupId;
    public final String authorId;
    public final long authorSeq;
    public final long lamport;
    public final long timestamp;
    public final String type;
    public final byte[] payload;
    public final String prevHash;
    public final byte[] signature;

    public Event(String id, String communityId, String groupId, String authorId,
                 long authorSeq, long lamport, long timestamp, String type,
                 byte[] payload, String prevHash, byte[] signature) {
        if (id == null || id.trim().isEmpty()) throw new IllegalArgumentException("event id");
        if (groupId == null || groupId.trim().isEmpty()) throw new IllegalArgumentException("group id");
        if (authorId == null || authorId.trim().isEmpty()) throw new IllegalArgumentException("author id");
        if (authorSeq < 1) throw new IllegalArgumentException("authorSeq must start at 1");
        if (type == null || type.trim().isEmpty()) throw new IllegalArgumentException("event type");
        this.id = id;
        this.communityId = communityId == null ? "" : communityId;
        this.groupId = groupId;
        this.authorId = authorId;
        this.authorSeq = authorSeq;
        this.lamport = Math.max(0L, lamport);
        this.timestamp = timestamp;
        this.type = type;
        this.payload = payload == null ? new byte[0] : payload.clone();
        this.prevHash = prevHash == null ? "" : prevHash;
        this.signature = signature == null ? new byte[0] : signature.clone();
    }

    /** 签名原文。签名算法和密钥由身份层决定，这里只固定字段顺序。 */
    public byte[] signingMaterial() {
        String material = "burrow-event-v1\n"
                + communityId + "\n"
                + groupId + "\n"
                + authorId + "\n"
                + authorSeq + "\n"
                + lamport + "\n"
                + timestamp + "\n"
                + type + "\n"
                + prevHash + "\n"
                + Base64.getEncoder().encodeToString(payload);
        return material.getBytes(StandardCharsets.UTF_8);
    }

    public boolean isEncryptedPayload() {
        return payload.length > 0;
    }
}
