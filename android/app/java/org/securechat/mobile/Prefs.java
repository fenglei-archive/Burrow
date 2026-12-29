package org.securechat.mobile;

import android.content.Context;
import android.content.SharedPreferences;

/** 本地偏好：昵称、头像、主题等，全部保存在 SharedPreferences。 */
public final class Prefs {
    private static final String NAME = "securechat_prefs";

    private Prefs() {}

    public static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static String nickname(Context c) {
        return sp(c).getString("nickname", "");
    }

    public static void setNickname(Context c, String v) {
        sp(c).edit().putString("nickname", v == null ? "" : v.trim()).apply();
    }

    public static boolean isDark(Context c) {
        return sp(c).getBoolean("dark", true);
    }

    public static void setDark(Context c, boolean dark) {
        sp(c).edit().putBoolean("dark", dark).apply();
    }

    public static boolean useBridge(Context c) {
        return sp(c).getBoolean("use_bridge", true);
    }

    public static void setUseBridge(Context c, boolean use) {
        sp(c).edit().putBoolean("use_bridge", use).apply();
    }

    public static boolean i2pEnabled(Context c) {
        return sp(c).getBoolean("i2p_enabled", false);
    }

    public static void setI2pEnabled(Context c, boolean enabled) {
        sp(c).edit().putBoolean("i2p_enabled", enabled).apply();
    }

    public static boolean onboardingSeen(Context c) {
        return sp(c).getBoolean("onboarding_seen_v1", false);
    }

    public static void setOnboardingSeen(Context c) {
        sp(c).edit().putBoolean("onboarding_seen_v1", true).apply();
    }

    public static String i2pSamHost(Context c) {
        return sp(c).getString("i2p_sam_host", "127.0.0.1");
    }

    public static int i2pSamPort(Context c) {
        return sp(c).getInt("i2p_sam_port", 17656);
    }

    /** 头像类型：builtin / image；默认 builtin 且未选择内置序号时用昵称首字。 */
    public static String avatarKind(Context c) {
        return sp(c).getString("avatar_kind", "builtin");
    }

    public static int avatarBuiltin(Context c) {
        return sp(c).getInt("avatar_builtin", -1);
    }

    public static void setAvatarBuiltin(Context c, int idx) {
        sp(c).edit().putString("avatar_kind", "builtin").putInt("avatar_builtin", idx).apply();
    }

    public static String avatarPath(Context c) {
        return sp(c).getString("avatar_path", "");
    }

    public static void setAvatarPath(Context c, String path) {
        sp(c).edit().putString("avatar_kind", "image").putString("avatar_path", path).apply();
    }

    public static boolean hideContent(Context c) {
        return sp(c).getBoolean("hide_content", false);
    }

    public static void setHideContent(Context c, boolean hide) {
        sp(c).edit().putBoolean("hide_content", hide).apply();
    }

    public static boolean notifAsked(Context c) {
        return sp(c).getBoolean("notif_asked", false);
    }

    public static void setNotifAsked(Context c) {
        sp(c).edit().putBoolean("notif_asked", true).apply();
    }

    public static boolean bgGuideShown(Context c) {
        return sp(c).getBoolean("bg_guide_shown", false);
    }

    public static void setBgGuideShown(Context c) {
        sp(c).edit().putBoolean("bg_guide_shown", true).apply();
    }

    public static long updateLastCheck(Context c) {
        return sp(c).getLong("update_last_check", 0L);
    }

    public static void setUpdateLastCheck(Context c, long ts) {
        sp(c).edit().putLong("update_last_check", ts).apply();
    }

    public static int updateNotifiedCode(Context c) {
        return sp(c).getInt("update_notified_code", 0);
    }

    public static void setUpdateNotifiedCode(Context c, int code) {
        sp(c).edit().putInt("update_notified_code", code).apply();
    }

    public static int updatePromptedCode(Context c) {
        return sp(c).getInt("update_prompted_code", 0);
    }

    public static void setUpdatePromptedCode(Context c, int code) {
        sp(c).edit().putInt("update_prompted_code", code).apply();
    }

    public static boolean isMuted(Context c, String key) {
        return key != null && !key.isEmpty() && sp(c).getBoolean("mute:" + key, false);
    }

    public static void setMuted(Context c, String key, boolean muted) {
        if (key == null || key.isEmpty()) return;
        sp(c).edit().putBoolean("mute:" + key, muted).apply();
    }
}
