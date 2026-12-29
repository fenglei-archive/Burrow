package org.securechat.mobile.core.importing;

/** 导入诊断信息；不丢弃数据，只提示旧文件里的异常或兼容性注意点。 */
public final class LegacyIssue {
    public static final String BLANK_SOURCE = "BLANK_SOURCE";
    public static final String ROLE_MISSING = "ROLE_MISSING";
    public static final String ROLE_VALUE_MISSING = "ROLE_VALUE_MISSING";
    public static final String HOST_STATE_WITHOUT_HOST_ROLE = "HOST_STATE_WITHOUT_HOST_ROLE";
    public static final String UNEXPECTED_TYPE = "UNEXPECTED_TYPE";
    public static final String NON_OBJECT_ENTRY = "NON_OBJECT_ENTRY";
    public static final String CONTACT_WITHOUT_ID = "CONTACT_WITHOUT_ID";
    public static final String DUPLICATE_CONTACT_ID = "DUPLICATE_CONTACT_ID";
    public static final String DUPLICATE_MEMBER_ID = "DUPLICATE_MEMBER_ID";
    public static final String DUPLICATE_MESSAGE_ID = "DUPLICATE_MESSAGE_ID";

    public final String code;
    public final String source;
    public final String detail;

    public LegacyIssue(String code, String source, String detail) {
        this.code = LegacySupport.nonNull(code);
        this.source = LegacySupport.nonNull(source);
        this.detail = LegacySupport.nonNull(detail);
    }

    @Override
    public String toString() {
        return code + " [" + source + "] " + detail;
    }
}
