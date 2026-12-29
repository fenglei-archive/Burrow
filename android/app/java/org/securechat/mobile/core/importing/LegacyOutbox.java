package org.securechat.mobile.core.importing;

import java.util.List;

/**
 * dm_local.json outbox[] 的一条待发送私聊。
 * 旧 outbox 没有 id，legacyId 由 (peer,text,ts) 稳定哈希生成；
 * linkedMessageLegacyId 指向同文件 msgs[] 中同 peer/text/ts 的出站消息（若存在）。
 */
public final class LegacyOutbox {
    public final String legacyId;
    public final String peerId;
    public final String text;
    public final long timestamp;
    public final String linkedMessageLegacyId;
    public final String rawJson;
    public final List<LegacyField> unmappedFields;

    public LegacyOutbox(String legacyId, String peerId, String text, long timestamp,
                        String linkedMessageLegacyId, String rawJson,
                        List<LegacyField> unmappedFields) {
        this.legacyId = LegacySupport.nonNull(legacyId);
        this.peerId = LegacySupport.nonNull(peerId);
        this.text = LegacySupport.nonNull(text);
        this.timestamp = timestamp;
        this.linkedMessageLegacyId = linkedMessageLegacyId == null || linkedMessageLegacyId.isEmpty()
                ? null : linkedMessageLegacyId;
        this.rawJson = LegacySupport.nonNull(rawJson);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
    }
}
