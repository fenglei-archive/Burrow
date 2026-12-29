package org.securechat.mobile.core.importing;

import java.util.List;

/**
 * 迁移视角的会话容器：group 会话来自 group_host.json history；
 * dm 会话按 dm_local.json msgs 的 peer 分组，并带上该 peer 的 outbox。
 * 群主中转的第三方 dms 不进这里，它们在 LegacyGroup.relayDms 中单独保留。
 */
public final class LegacyConversation {
    public static final String TYPE_GROUP = "group";
    public static final String TYPE_DM = "dm";

    public final String key;
    public final String type;
    public final String peerId;
    public final String title;
    public final List<LegacyMessage> messages;
    public final List<LegacyOutbox> outbox;

    public LegacyConversation(String key, String type, String peerId, String title,
                              List<LegacyMessage> messages, List<LegacyOutbox> outbox) {
        this.key = LegacySupport.nonNull(key);
        this.type = LegacySupport.nonNull(type);
        this.peerId = LegacySupport.nonNull(peerId);
        this.title = LegacySupport.nonNull(title);
        this.messages = LegacySupport.freeze(messages);
        this.outbox = LegacySupport.freeze(outbox);
    }

    public boolean isGroup() {
        return TYPE_GROUP.equals(type);
    }
}
