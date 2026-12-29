package org.securechat.mobile.core.importing;

import java.util.List;

/**
 * group_host.json 的内容（旧版只有群主节点会写这个文件）。
 * key 是旧会话 key "group:<群主指纹>"；group_host.json 只由本机 host 模式写入，
 * 因此 hostId 取导入上下文 selfId（或显式 groupKeyOverride 里的指纹），未知时为空字符串。
 * join 角色文件里的 fpr 是所加入群的群主，不能当作这个本地文件的群主。
 */
public final class LegacyGroup {
    public final String key;
    public final String hostId;
    public final String name;
    public final List<LegacyMember> members;
    public final List<LegacyMessage> history;
    public final List<LegacyMessage> relayDms;
    public final String rawJson;
    public final List<LegacyField> unmappedFields;

    public LegacyGroup(String key, String hostId, String name, List<LegacyMember> members,
                       List<LegacyMessage> history, List<LegacyMessage> relayDms,
                       String rawJson, List<LegacyField> unmappedFields) {
        this.key = LegacySupport.nonNull(key);
        this.hostId = LegacySupport.nonNull(hostId);
        this.name = LegacySupport.nonNull(name);
        this.members = LegacySupport.freeze(members);
        this.history = LegacySupport.freeze(history);
        this.relayDms = LegacySupport.freeze(relayDms);
        this.rawJson = LegacySupport.nonNull(rawJson);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
    }
}
