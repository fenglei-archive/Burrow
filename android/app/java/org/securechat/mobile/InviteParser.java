package org.securechat.mobile;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从剪贴板的邀请文本里识别洋葱地址与身份指纹（onion=... / fpr=... 或单独地址/指纹）。 */
public final class InviteParser {
    private static final Pattern ONION = Pattern.compile("([a-z2-7]{56}\\.onion)");
    private static final Pattern FPR = Pattern.compile("(?i)\\b([a-z2-7]{4}(?:-[a-z2-7]{4}){3})\\b");
    private static final Pattern FPR_RAW = Pattern.compile("(?i)\\bfpr\\s*[=:：]\\s*([a-z2-7\\s-]{16,24})");
    private static final Pattern I2P = Pattern.compile("(?i)\\bi2p\\s*[=:：]\\s*([A-Za-z0-9+/=\\-~]{300,2000})");
    private static final Pattern I2P_B32 = Pattern.compile(
            "(?i)\\b([a-z2-7]{52}\\.b32\\.i2p)\\b");
    private static final Pattern I2P_RAW = Pattern.compile(
            "([A-Za-z0-9+/=\\-~]{300,2000})");

    private InviteParser() {}

    /** 返回 {onion, fpr}，没识别到的项为空字符串；输入为 null 时返回空数组。 */
    public static String[] parse(String text) {
        String[] out = {"", ""};
        if (text == null) return out;
        try {
            String s = text.trim();
            if (s.isEmpty()) return out;
            String lower = s.toLowerCase(Locale.ROOT);
            Matcher mo = ONION.matcher(lower);
            if (mo.find()) out[0] = mo.group(1);
            Matcher mf = FPR.matcher(lower);
            if (mf.find()) {
                out[1] = normalizeFpr(mf.group(1));
            } else {
                Matcher mr = FPR_RAW.matcher(lower);
                if (mr.find()) {
                    String f = normalizeFpr(mr.group(1));
                    if (f != null) out[1] = f;
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static boolean hasInvite(String text) {
        String[] p = parse(text);
        return !p[0].isEmpty() || !p[1].isEmpty();
    }

    public static String parseI2p(String text) {
        if (text == null) return "";
        try {
            String s = text.trim();
            Matcher m = I2P.matcher(s);
            if (m.find()) {
                String dest = I2pSam.sanitizeDestination(m.group(1));
                if (!dest.isEmpty()) return dest;
            }
            Matcher b32 = I2P_B32.matcher(s);
            if (b32.find()) {
                String dest = I2pSam.sanitizeDestination(b32.group(1));
                if (!dest.isEmpty()) return dest;
            }
            Matcher raw = I2P_RAW.matcher(s);
            while (raw.find()) {
                String dest = I2pSam.sanitizeDestination(raw.group(1));
                if (!dest.isEmpty()) return dest;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /** 规范化为 xxxx-xxxx-xxxx-xxxx，无效返回 null。 */
    public static String normalizeFpr(String s) {
        if (s == null) return null;
        String raw = s.trim().toLowerCase(Locale.ROOT).replace("-", "").replace(" ", "");
        if (!raw.matches("[a-z2-7]{16}")) return null;
        return raw.substring(0, 4) + "-" + raw.substring(4, 8) + "-"
                + raw.substring(8, 12) + "-" + raw.substring(12, 16);
    }
}
