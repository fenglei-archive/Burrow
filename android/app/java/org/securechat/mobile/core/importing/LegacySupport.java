package org.securechat.mobile.core.importing;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** importing 包内部的小工具，不依赖 Android。 */
final class LegacySupport {
    private LegacySupport() {}

    static String nonNull(String s) {
        return s == null ? "" : s;
    }

    static <T> List<T> freeze(List<T> values) {
        return Collections.unmodifiableList(new ArrayList<T>(values));
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 把 JSON 值转成可保存的文本，不丢失对象/数组内容。 */
    static String jsonText(Object value) {
        if (value == null || value == JSONObject.NULL) return "null";
        if (value instanceof String) return JSONObject.quote((String) value);
        if (value instanceof JSONObject || value instanceof JSONArray) return value.toString();
        return String.valueOf(value);
    }
}
