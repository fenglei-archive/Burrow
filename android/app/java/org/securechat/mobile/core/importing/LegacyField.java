package org.securechat.mobile.core.importing;

/**
 * 旧 JSON 中未被模型识别的字段。path 相对于所在对象，jsonValue 是原始 JSON 文本。
 * 即使解析器不认识这些字段，也保留原始键值，避免导入时静默丢失。
 */
public final class LegacyField {
    public final String path;
    public final String jsonValue;

    public LegacyField(String path, String jsonValue) {
        this.path = LegacySupport.nonNull(path);
        this.jsonValue = jsonValue == null ? "null" : jsonValue;
    }

    @Override
    public String toString() {
        return path + "=" + jsonValue;
    }
}
