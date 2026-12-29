package org.securechat.mobile.core.session;

/**
 * 持久化会话注册表中的一条记录（对应 sessions 表的一行），不可变。
 *
 * <p>设计用于后续接管 GroupController 的 host / join / solo，以及社区级会话：
 * <ul>
 *   <li>{@link #id}：会话的稳定本地标识；同一 id 的 upsert 不会产生重复行。</li>
 *   <li>{@link #kind}：{@link #KIND_HOST} / {@link #KIND_JOIN} / {@link #KIND_SOLO} /
 *       {@link #KIND_COMMUNITY}，与 GroupController 当前的角色名保持一致。</li>
 *   <li>{@link #groupKey}：聊天会话 key；群聊沿用 GroupController 的
 *       {@code "group:" + fpr} 形式（fpr 未知时为空）。</li>
 *   <li>{@link #hostOnion} / {@link #hostFpr}：群主（host）的邀请地址与指纹；
 *       join 模式来自邀请，host 模式在自身地址就绪后填入，solo 可为空。</li>
 *   <li>{@link #configJson}：由调用方序列化的会话配置，本类与注册表只当作不透明字符串，
 *       不解析、不校验 JSON。建议直接映射现有 group_role.json 的字段：
 *       {@code role}、{@code name}、{@code useBridge}、{@code onion}、{@code fpr}，
 *       并可附加 {@code communityName}、{@code bridged} 等扩展项。</li>
 *   <li>{@link #active}：是否当前激活会话；注册表保证至多一条为 true。</li>
 * </ul>
 *
 * <p>传入 null 的字符串字段统一落为空串；id 与 kind 必须为非空白字符串。
 */
public final class SessionRecord {
    public static final String KIND_HOST = "host";
    public static final String KIND_JOIN = "join";
    public static final String KIND_SOLO = "solo";
    public static final String KIND_COMMUNITY = "community";

    public final String id;
    public final String kind;
    public final String title;
    public final String groupKey;
    public final String hostOnion;
    public final String hostFpr;
    public final boolean active;
    public final String configJson;
    public final long createdAt;
    public final long updatedAt;
    public final long lastActiveAt;

    public SessionRecord(String id, String kind, String title, String groupKey,
                         String hostOnion, String hostFpr, boolean active, String configJson,
                         long createdAt, long updatedAt, long lastActiveAt) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("session id");
        }
        if (kind == null || kind.trim().isEmpty()) {
            throw new IllegalArgumentException("session kind");
        }
        this.id = id;
        this.kind = kind;
        this.title = safe(title);
        this.groupKey = safe(groupKey);
        this.hostOnion = safe(hostOnion);
        this.hostFpr = safe(hostFpr);
        this.active = active;
        this.configJson = safe(configJson);
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.lastActiveAt = lastActiveAt;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SessionRecord)) return false;
        SessionRecord o = (SessionRecord) other;
        return active == o.active
                && createdAt == o.createdAt
                && updatedAt == o.updatedAt
                && lastActiveAt == o.lastActiveAt
                && id.equals(o.id)
                && kind.equals(o.kind)
                && title.equals(o.title)
                && groupKey.equals(o.groupKey)
                && hostOnion.equals(o.hostOnion)
                && hostFpr.equals(o.hostFpr)
                && configJson.equals(o.configJson);
    }

    @Override
    public int hashCode() {
        int result = id.hashCode();
        result = 31 * result + kind.hashCode();
        result = 31 * result + title.hashCode();
        result = 31 * result + groupKey.hashCode();
        result = 31 * result + hostOnion.hashCode();
        result = 31 * result + hostFpr.hashCode();
        result = 31 * result + (active ? 1 : 0);
        result = 31 * result + configJson.hashCode();
        result = 31 * result + (int) (createdAt ^ (createdAt >>> 32));
        result = 31 * result + (int) (updatedAt ^ (updatedAt >>> 32));
        result = 31 * result + (int) (lastActiveAt ^ (lastActiveAt >>> 32));
        return result;
    }

    @Override
    public String toString() {
        return "SessionRecord{id='" + id + "', kind='" + kind + "', title='" + title
                + "', groupKey='" + groupKey + "', active=" + active
                + ", createdAt=" + createdAt + ", updatedAt=" + updatedAt
                + ", lastActiveAt=" + lastActiveAt + '}';
    }
}
