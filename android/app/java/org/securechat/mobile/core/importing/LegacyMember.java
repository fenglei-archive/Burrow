package org.securechat.mobile.core.importing;

import java.util.List;

/** group_host.json members[] 的一条记录。旧文件里没有成员角色、状态、加入时间。 */
public final class LegacyMember {
    public final String id;
    public final String name;
    public final String onion;
    public final String avatar;
    public final String rawJson;
    public final List<LegacyField> unmappedFields;

    public LegacyMember(String id, String name, String onion, String avatar,
                        String rawJson, List<LegacyField> unmappedFields) {
        this.id = LegacySupport.nonNull(id);
        this.name = LegacySupport.nonNull(name);
        this.onion = LegacySupport.nonNull(onion);
        this.avatar = LegacySupport.nonNull(avatar);
        this.rawJson = LegacySupport.nonNull(rawJson);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
    }
}
