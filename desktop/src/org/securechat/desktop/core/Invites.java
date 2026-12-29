package org.securechat.desktop.core;

import org.json.JSONObject;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parsing and validation for v3 onion cards and group/contact invitations. */
public final class Invites {
    private Invites() {}

    public static final Pattern ONION = Pattern.compile("(?i)\\b([a-z2-7]{56}\\.onion)\\b");
    public static final Pattern I2P = Pattern.compile("(?i)\\bi2p\\s*[=:：]\\s*([A-Za-z0-9+/=\\-~]{300,2000})");
    public static final Pattern FPR = Pattern.compile("(?i)(?<![a-z2-7])([a-z2-7]{4}(?:-[a-z2-7]{4}){3}|[a-z2-7]{16})(?![a-z2-7])");

    public static String normalizeOnion(String s) {
        if (s == null) return "";
        String v = s.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("http://")) v = v.substring(7);
        if (v.startsWith("https://")) v = v.substring(8);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    public static boolean validOnion(String s) {
        return s != null && s.matches("[a-z2-7]{56}\\.onion");
    }

    /** Returns canonical xxxx-xxxx-xxxx-xxxx or null. */
    public static String normalizeFpr(String s) {
        if (s == null) return null;
        String raw = s.trim().toLowerCase(Locale.ROOT).replace("-", "").replace(" ", "");
        if (!raw.matches("[a-z2-7]{16}")) return null;
        return raw.substring(0, 4) + "-" + raw.substring(4, 8) + "-"
                + raw.substring(8, 12) + "-" + raw.substring(12, 16);
    }

    public static String rawFpr(String fpr) {
        return fpr == null ? "" : fpr.replace("-", "").toLowerCase(Locale.ROOT);
    }

    /** Names are display-only; strip control characters and cap length like Android. */
    public static String sanitizeName(String name, String fallback) {
        if (name == null) name = "";
        name = name.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").trim().replaceAll("\\s+", " ");
        if (name.length() > 24) name = name.substring(0, 24).trim();
        if (name.isEmpty()) name = fallback == null || fallback.isEmpty() ? "盆友" : fallback;
        return name;
    }

    public static String shortId(String id) {
        if (id == null) return "????";
        int dash = id.indexOf('-');
        if (dash > 0) return id.substring(0, dash);
        return id.substring(0, Math.min(4, id.length()));
    }

    public static class Invite {
        public String onion = "";
        public String i2p = "";
        public String fpr = "";
        public String name = "";

        public boolean complete() { return (!onion.isEmpty() || !i2p.isEmpty()) && !fpr.isEmpty(); }
    }

    /**
     * Understands the Android card ("Burrow 名片 / onion=... / fpr=..."),
     * JSON invites and free-form text containing an onion address and fingerprint.
     */
    public static Invite parse(String text) {
        Invite inv = new Invite();
        if (text == null) return inv;
        String s = text.trim();
        // JSON invite, e.g. {"onion":"...","fpr":"...","name":"..."}
        if (s.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(s);
                inv.onion = normalizeOnion(o.optString("onion", ""));
                inv.i2p = I2pSam.sanitizeDestination(o.optString("i2p", ""));
                String f = normalizeFpr(o.optString("fpr", o.optString("fingerprint", "")));
                inv.fpr = f == null ? "" : f;
                inv.name = sanitizeName(o.optString("name", ""), "");
                if (!validOnion(inv.onion)) inv.onion = "";
                return inv;
            } catch (Exception ignored) {
                // fall through to text parsing
            }
        }
        Matcher mo = ONION.matcher(s);
        if (mo.find()) inv.onion = mo.group(1).toLowerCase(Locale.ROOT);
        Matcher mi = I2P.matcher(s);
        if (mi.find()) inv.i2p = I2pSam.sanitizeDestination(mi.group(1));
        // Do not let the 56-character onion body or the long I2P destination
        // be mistaken for a fingerprint.
        String withoutOnion = ONION.matcher(s).replaceAll(" ");
        withoutOnion = I2P.matcher(withoutOnion).replaceAll(" ");
        Matcher mf = FPR.matcher(withoutOnion);
        if (mf.find()) {
            String cand = normalizeFpr(mf.group(1));
            inv.fpr = cand == null ? "" : cand;
        }
        for (String line : s.split("\\R")) {
            String t = line.trim();
            String low = t.toLowerCase(Locale.ROOT);
            if (low.startsWith("name=") || low.startsWith("nick=") || low.startsWith("nickname=")) {
                inv.name = sanitizeName(t.substring(t.indexOf('=') + 1), "");
            }
        }
        return inv;
    }

    public static String card(String onion, String fpr) {
        return card(onion, fpr, "");
    }

    public static String card(String onion, String fpr, String i2p) {
        return "burrowin 名片\n"
                + "onion=" + (onion == null ? "" : onion) + "\n"
                + (i2p == null || i2p.isEmpty() ? "" : "i2p=" + i2p + "\n")
                + "fpr=" + (fpr == null ? "" : fpr) + "\n"
                + "用 burrowin 桌面版或 Burrow Android 添加我，可以一对一私聊。";
    }

    public static String groupInvite(String onion, String fpr, String hostName) {
        return groupInvite(onion, fpr, "", hostName);
    }

    public static String groupInvite(String onion, String fpr, String i2p, String hostName) {
        return "burrowin 群组邀请\n"
                + "onion=" + (onion == null ? "" : onion) + "\n"
                + (i2p == null || i2p.isEmpty() ? "" : "i2p=" + i2p + "\n")
                + "fpr=" + (fpr == null ? "" : fpr) + "\n"
                + "host=" + (hostName == null ? "" : hostName) + "\n"
                + "在 burrowin 桌面版「加入群组」或 Burrow Android 里粘贴本邀请即可。";
    }
}
