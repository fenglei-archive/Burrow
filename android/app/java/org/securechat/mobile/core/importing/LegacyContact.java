package org.securechat.mobile.core.importing;

import java.util.List;

/**
 * private_contacts.json contacts[] 的一条记录。
 * host/join 模式下它是独立私聊联系人（不是群成员）；solo 模式下它是联系人名册。
 */
public final class LegacyContact {
    public static final String RELATION_EXTRA_CONTACT = "extra_contact";
    public static final String RELATION_SOLO_CONTACT = "solo_contact";
    public static final String RELATION_UNKNOWN = "unknown";

    public final String id;
    public final String name;
    public final String onion;
    public final String avatar;
    public final String i2p;
    public final String relationship;
    public final String rawJson;
    public final List<LegacyField> unmappedFields;

    public LegacyContact(String id, String name, String onion, String avatar, String i2p,
                         String relationship, String rawJson, List<LegacyField> unmappedFields) {
        this.id = LegacySupport.nonNull(id);
        this.name = LegacySupport.nonNull(name);
        this.onion = LegacySupport.nonNull(onion);
        this.avatar = LegacySupport.nonNull(avatar);
        this.i2p = LegacySupport.nonNull(i2p);
        this.relationship = LegacySupport.nonNull(relationship);
        this.rawJson = LegacySupport.nonNull(rawJson);
        this.unmappedFields = LegacySupport.freeze(unmappedFields);
    }
}
