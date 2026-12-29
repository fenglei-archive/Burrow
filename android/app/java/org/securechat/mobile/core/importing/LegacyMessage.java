package org.securechat.mobile.core.importing;

import java.util.List;

/**
 * 旧消息的统一只读模型。
 *
 * source 表示来源：group_host.json history、group_host.json dms（群主中转）或 dm_local.json msgs。
 * legacyId 是命名空间化的稳定旧 ID：有旧 id 时保留为 "...:id:<旧id>"，没有时用字段做 SHA-256；
 * 同一来源内出现重复值时追加 "#2"、"#3" 保证唯一。originalId 只在旧记录自带 id 时非空。
 * direction 对历史消息由 selfId 推导（in/out，sys 保持 sys）；群主 dms 还会出现 relay
 * （群主中转、双方都不是自己）；本地私聊直接保留旧 dir（in/out）；selfId 未知时用 unknown。
 */
public final class LegacyMessage {
    public static final String SOURCE_GROUP_HISTORY = "group_history";
    public static final String SOURCE_GROUP_RELAY_DM = "group_relay_dm";
    public static final String SOURCE_LOCAL_DM = "local_dm";

    public static final String CONVERSATION_GROUP = "group";
    public static final String CONVERSATION_DM = "dm";
    public static final String CONVERSATION_RELAY_DM = "relay_dm";

    public static final String DIRECTION_IN = "in";
    public static final String DIRECTION_OUT = "out";
    public static final String DIRECTION_SYS = "sys";
    public static final String DIRECTION_RELAY = "relay";
    public static final String DIRECTION_UNKNOWN = "unknown";

    public static final String KIND_DM = "dm";

    public final String legacyId;
    public final String originalId;
    public final String source;
    public final String conversationType;
    public final String conversationKey;
    public final String groupId;
    public final String peerId;
    public final String kind;
    public final String direction;
    public final String authorName;
    public final String authorId;
    public final String recipientId;
    public final String text;
    public final long timestamp;
    /** null 表示旧格式该条没有 read 字段（群主中转 dms）。 */
    public final Boolean read;
    public final String rawJson;
    public final List<LegacyField> unmappedFields;

    public LegacyMessage(String legacyId, String originalId, String source,
                         String conversationType, String conversationKey, String groupId,
                         String peerId, String kind, String direction, String authorName,
                         String authorId, String recipientId, String text, long timestamp,
                         Boolean read, String rawJson, List<LegacyField> unmappedFields) {
        this.legacyId = LegacySupport.nonNull(legacyId);
        this.originalId = originalId;
        this.source = LegacySupport.nonNull(source);
        this.conversationType = LegacySupport.nonNull(conversationType);
        this.conversationKey = LegacySupport.nonNull(conversationKey);
        this.groupId = LegacySupport.nonNull(groupId);
        this.peerId = LegacySupport.nonNull(peerId);
        this.kind = LegacySupport.nonNull(kind);
        this.direction = LegacySupport.nonNull(direction);
        this.authorName = LegacySupport.nonNull(authorName);
        this.authorId = LegacySupport.nonNull(authorId);
        this.recipientId = LegacySupport.nonNull(recipientId);
        this.text = LegacySupport.nonNull(text);
        this.timestamp = timestamp;
        this.read = read;
        this.rawJson = LegacySupport.nonNull(rawJson);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
    }

    public boolean hasOriginalId() {
        return originalId != null && !originalId.isEmpty();
    }
}
