package org.securechat.mobile;

import android.content.Context;
import android.graphics.Color;

/** 深浅色主题配色。所有自绘颜色都从这里读取，切换后重建界面即可立即生效。 */
public final class Theme {
    public static final class Palette {
        public final boolean dark;
        public final int bg;
        public final int card;
        public final int text;
        public final int muted;
        public final int dim;
        public final int err;
        public final int accent;
        public final int onAccent;
        public final int border;
        public final int field;
        public final int topBar;
        public final int navBar;
        public final int divider;
        public final int inBubble;
        public final int outBubble;
        public final int inText;
        public final int outText;
        public final int badge;
        public final int badgeText;
        public final int pillOk;
        public final int pillWarn;
        public final int pillErr;
        public final int pillIdle;
        public final int accentSoft;
        public final int danger;

        Palette(boolean dark, int bg, int card, int text, int muted, int dim, int err,
                int accent, int onAccent, int border, int field, int topBar, int navBar,
                int divider, int inBubble, int outBubble, int inText, int outText,
                int badge, int badgeText, int pillOk, int pillWarn, int pillErr,
                int pillIdle, int accentSoft, int danger) {
            this.dark = dark;
            this.bg = bg;
            this.card = card;
            this.text = text;
            this.muted = muted;
            this.dim = dim;
            this.err = err;
            this.accent = accent;
            this.onAccent = onAccent;
            this.border = border;
            this.field = field;
            this.topBar = topBar;
            this.navBar = navBar;
            this.divider = divider;
            this.inBubble = inBubble;
            this.outBubble = outBubble;
            this.inText = inText;
            this.outText = outText;
            this.badge = badge;
            this.badgeText = badgeText;
            this.pillOk = pillOk;
            this.pillWarn = pillWarn;
            this.pillErr = pillErr;
            this.pillIdle = pillIdle;
            this.accentSoft = accentSoft;
            this.danger = danger;
        }
    }

    private static final Palette DARK = new Palette(
            true,
            Color.parseColor("#0B1220"),   // bg
            Color.parseColor("#131C2B"),   // card
            Color.parseColor("#E8F0F7"),   // text
            Color.parseColor("#93A7BB"),   // muted
            Color.parseColor("#6F8499"),   // dim
            Color.parseColor("#FF6B6B"),   // err
            Color.parseColor("#2DD4BF"),   // accent
            Color.parseColor("#06201D"),   // onAccent
            Color.parseColor("#263447"),   // border
            Color.parseColor("#0D1624"),   // field
            Color.parseColor("#0F1929"),   // topBar
            Color.parseColor("#0D1624"),   // navBar
            Color.parseColor("#1F2C3D"),   // divider
            Color.parseColor("#1E2A3B"),   // inBubble
            Color.parseColor("#0F766E"),   // outBubble
            Color.parseColor("#E8F0F7"),   // inText
            Color.parseColor("#EAFDF9"),   // outText
            Color.parseColor("#FF5A5F"),   // badge
            Color.parseColor("#FFFFFF"),   // badgeText
            Color.parseColor("#0F4C44"),   // pillOk
            Color.parseColor("#4A3618"),   // pillWarn
            Color.parseColor("#5A1D24"),   // pillErr
            Color.parseColor("#1B2738"),   // pillIdle
            Color.parseColor("#16332F"),   // accentSoft
            Color.parseColor("#EF4444")    // danger
    );

    private static final Palette LIGHT = new Palette(
            false,
            Color.parseColor("#F2F4F7"),   // bg
            Color.parseColor("#FFFFFF"),   // card
            Color.parseColor("#111827"),   // text
            Color.parseColor("#4B5563"),   // muted
            Color.parseColor("#6B7280"),   // dim
            Color.parseColor("#DC2626"),   // err
            Color.parseColor("#0F766E"),   // accent
            Color.parseColor("#FFFFFF"),   // onAccent
            Color.parseColor("#E5E7EB"),   // border
            Color.parseColor("#F3F4F6"),   // field
            Color.parseColor("#FFFFFF"),   // topBar
            Color.parseColor("#FFFFFF"),   // navBar
            Color.parseColor("#E5E7EB"),   // divider
            Color.parseColor("#FFFFFF"),   // inBubble
            Color.parseColor("#95EC69"),   // outBubble
            Color.parseColor("#111827"),   // inText
            Color.parseColor("#052E16"),   // outText
            Color.parseColor("#FA5151"),   // badge
            Color.parseColor("#FFFFFF"),   // badgeText
            Color.parseColor("#D1FAE5"),   // pillOk
            Color.parseColor("#FEF3C7"),   // pillWarn
            Color.parseColor("#FEE2E2"),   // pillErr
            Color.parseColor("#E5E7EB"),   // pillIdle
            Color.parseColor("#CCFBF1"),   // accentSoft
            Color.parseColor("#DC2626")    // danger
    );

    private Theme() {}

    public static Palette palette(Context c) {
        return Prefs.isDark(c) ? DARK : LIGHT;
    }
}
