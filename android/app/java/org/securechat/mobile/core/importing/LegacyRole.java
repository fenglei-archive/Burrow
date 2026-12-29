package org.securechat.mobile.core.importing;

import java.util.List;

/**
 * group_role.json。role 是本地节点模式（host/join/solo），不是群成员角色。
 * join 模式的 fpr/onion 是所加入群的群主指纹/洋葱地址；host 模式文件不写 fpr。
 * useBridge 缺省为 true，与 GroupController.resumeIfSaved() 的 optBoolean 默认值一致。
 */
public final class LegacyRole {
    public final String role;
    public final String name;
    public final boolean useBridge;
    public final String onion;
    public final String fpr;
    public final String rawJson;
    public final List<LegacyField> unmappedFields;

    public LegacyRole(String role, String name, boolean useBridge, String onion, String fpr,
                      String rawJson, List<LegacyField> unmappedFields) {
        this.role = LegacySupport.nonNull(role);
        this.name = LegacySupport.nonNull(name);
        this.useBridge = useBridge;
        this.onion = LegacySupport.nonNull(onion);
        this.fpr = LegacySupport.nonNull(fpr);
        this.rawJson = LegacySupport.nonNull(rawJson);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
    }

    public boolean hasRole() {
        return !role.trim().isEmpty();
    }

    public boolean isHost() {
        return "host".equals(role);
    }

    public boolean isJoin() {
        return "join".equals(role);
    }

    public boolean isSolo() {
        return "solo".equals(role);
    }
}
