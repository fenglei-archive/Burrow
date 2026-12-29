package org.securechat.mobile.core.importing;

/** 旧 JSON 整体损坏或根节点不是对象时抛出，避免静默跳过丢失数据。 */
public final class LegacyImportException extends Exception {
    public final String source;

    public LegacyImportException(String source, String message) {
        super(prefix(source, message));
        this.source = LegacySupport.nonNull(source);
    }

    public LegacyImportException(String source, String message, Throwable cause) {
        super(prefix(source, message), cause);
        this.source = LegacySupport.nonNull(source);
    }

    private static String prefix(String source, String message) {
        String s = LegacySupport.nonNull(source);
        return s.isEmpty() ? LegacySupport.nonNull(message) : s + ": " + LegacySupport.nonNull(message);
    }
}
