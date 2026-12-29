package org.securechat.mobile.core.importing;

/**
 * 跨来源疑似重复的消息对。典型情况：群主收到发给自己的中转 DM 时，
 * 同时写入 group_host.json dms（无 id）与 dm_local.json msgs（新随机 id），两者 ts/text/fromId 相同。
 * 导入方可以保留两条并记录关联，或按需去重；解析器本身不丢弃任何一条。
 */
public final class LegacyDuplicate {
    public final LegacyMessage first;
    public final LegacyMessage second;
    public final String reason;

    public LegacyDuplicate(LegacyMessage first, LegacyMessage second, String reason) {
        this.first = first;
        this.second = second;
        this.reason = LegacySupport.nonNull(reason);
    }
}
