package org.securechat.mobile.core.importing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 旧 JSON 的完整只读快照，供下一阶段写入 CommunityDatabase（本包不触碰 SQLite）。 */
public final class LegacySnapshot {
    /**
     * 与 CommunityDatabase v1 表结构相比，旧 JSON 中存在但没有直接列可落的语义。
     * 这些值已经保留在对应模型字段和 rawJson 中；写入阶段需要编码进 events.payload /
     * outbox.payload 或扩展表，不能假装它们能直接写进现有列。
     */
    private static final List<String> DATABASE_V1_GAPS = Collections.unmodifiableList(Arrays.asList(
            "group_role.role / useBridge：本地节点模式和桥接开关，无表列；role 也不是群成员角色",
            "group_role.onion / fpr：join 时是被加入群的群主端点/指纹，无独立会话表列",
            "members[].name / contacts[].name：显示名；group_members 只有 id/role/status/changed_at",
            "members[].avatar / contacts[].avatar：头像 spec，无表列",
            "members[].onion / contacts[].onion / contacts[].i2p：只能落到 endpoints.transport/address，旧数据没有 port/expires_at/signature",
            "contacts[].relationship：由 role 推导的 extra/solo 关系，无联系人关系表",
            "history[].kind(chat/sys) 与 from 显示名：events 没有对应列，可编码进 type/payload",
            "消息 direction/read/recipientId/peerId/conversationKey/kind：events 只有 group_id/author_id/ts 等列",
            "群主 dms 中转记录(relay)：第三方私聊，不是本机会话，无直接表列",
            "originalId/rawJson/unmappedFields：需要编码进 payload 或旁表，events 只有 id/payload",
            "events.author_seq/lamport/prev_hash/signature：旧 JSON 不存在，导入时必须生成",
            "events.payload：旧消息是明文，schema 面向加密不透明字节；旧数据没有密钥/epoch 元数据",
            "group_members.role/status/changed_at：旧文件均无；最多从 hostId 推 host",
            "chat_groups.created_at/updated_at、communities：旧文件没有群创建/更新时间或社区概念",
            "outbox.state/attempts/next_attempt_at/group_id/id：旧 outbox 只有 peer/text/ts，id 由本包生成",
            "dm_local msgs 的 dir/read 与 outbox 关联：无列，linkedMessageLegacyId 为推导值",
            "join 模式的群历史/成员：旧代码只保存在内存、不写 JSON，无法从文件恢复",
            "旧代码截断：history 300、dms 800、每 peer 私聊 400、内存 messages 400，被截断数据已不在 JSON",
            "重复来源：群主收到发给自己的中转 DM 同时写 group_host.dms 与 dm_local.msgs（内容同、id 不同），当前保留两条并在 duplicates 中配对"
    ));

    /** 可能为 null（旧版 reset 会删除 group_role.json，但保留其它文件）。 */
    public final LegacyRole role;
    /** 可能为 null（没有 group_host.json，或解析失败时异常）。 */
    public final LegacyGroup group;
    public final List<LegacyContact> contacts;
    /** 群会话（若有 group）+ 本地私聊会话（按 peer 分组）。 */
    public final List<LegacyConversation> conversations;
    /** dm_local.json msgs[] 的全部记录（保持文件顺序）。 */
    public final List<LegacyMessage> localDmMessages;
    public final List<LegacyOutbox> outbox;
    public final List<LegacyIssue> issues;
    /** 所有无法识别、仅按原样保留的字段（已加文件名前缀）。 */
    public final List<LegacyField> unmappedFields;
    public final List<LegacyDuplicate> duplicates;
    /** 实际读取到的文件原始 JSON 文本：group_role.json / group_host.json / private_contacts.json / dm_local.json。 */
    public final Map<String, String> rawSources;

    LegacySnapshot(LegacyRole role, LegacyGroup group, List<LegacyContact> contacts,
                   List<LegacyConversation> conversations, List<LegacyMessage> localDmMessages,
                   List<LegacyOutbox> outbox, List<LegacyIssue> issues,
                   List<LegacyField> unmappedFields, List<LegacyDuplicate> duplicates,
                   Map<String, String> rawSources) {
        this.role = role;
        this.group = group;
        this.contacts = LegacySupport.freeze(contacts);
        this.conversations = LegacySupport.freeze(conversations);
        this.localDmMessages = LegacySupport.freeze(localDmMessages);
        this.outbox = LegacySupport.freeze(outbox);
        this.issues = LegacySupport.freeze(issues);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
        this.duplicates = LegacySupport.freeze(duplicates);
        this.rawSources = Collections.unmodifiableMap(new LinkedHashMap<String, String>(rawSources));
    }

    public boolean hasRole() {
        return role != null;
    }

    public List<LegacyMessage> groupHistory() {
        return group == null ? Collections.<LegacyMessage>emptyList() : group.history;
    }

    public List<LegacyMessage> relayDms() {
        return group == null ? Collections.<LegacyMessage>emptyList() : group.relayDms;
    }

    /** 群历史 + 群主中转 DM + 本地私聊消息，全部按各来源文件顺序。 */
    public List<LegacyMessage> messages() {
        List<LegacyMessage> all = new ArrayList<>();
        all.addAll(groupHistory());
        all.addAll(relayDms());
        all.addAll(localDmMessages);
        return Collections.unmodifiableList(all);
    }

    public LegacyConversation conversation(String key) {
        String k = key == null ? "" : key;
        for (LegacyConversation c : conversations) {
            if (k.equals(c.key)) return c;
        }
        return null;
    }

    public List<LegacyMessage> messagesForConversation(String key) {
        LegacyConversation c = conversation(key);
        return c == null ? Collections.<LegacyMessage>emptyList() : c.messages;
    }

    public List<String> presentSources() {
        return Collections.unmodifiableList(new ArrayList<String>(rawSources.keySet()));
    }

    public static List<String> databaseV1Gaps() {
        return DATABASE_V1_GAPS;
    }
}
