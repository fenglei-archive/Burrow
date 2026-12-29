package org.securechat.mobile;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;

/** 生成可保存分享的 Burrow 私聊名片图片：头像、昵称、二维码、洋葱地址、身份指纹。 */
public final class ShareCardGenerator {
    public static final int STYLE_DARK = 0;
    public static final int STYLE_LIGHT = 1;
    public static final int STYLE_NIGHT = 2;
    public static final int STYLE_WARM = 3;

    // bg, text, accent, sub, footer, avatarBg
    private static final int[][] PALETTES = {
            {0xFF0B1412, 0xFFFFFFFF, 0xFF35B98C, 0xFF8FB7AA, 0xFF6F9185, 0xFF1A2B25},
            {0xFFF6F7F5, 0xFF111827, 0xFF17976F, 0xFF687386, 0xFF7A8697, 0xFFE7ECE8},
            {0xFF0A1326, 0xFFF8FAFC, 0xFF38BDF8, 0xFF94A3B8, 0xFF64748B, 0xFF16243B},
            {0xFFFBF3E6, 0xFF3B2A1A, 0xFFB45309, 0xFF8A6F55, 0xFF9C7B5B, 0xFFF0E2CF},
    };

    private ShareCardGenerator() {}

    public static Bitmap generate(Bitmap avatar, String nickname, String onion, String fpr,
                                  String qrPayload) throws Exception {
        return generate(avatar, nickname, onion, fpr, qrPayload, STYLE_DARK);
    }

    public static Bitmap generate(Bitmap avatar, String nickname, String onion, String fpr,
                                  String qrPayload, int style) throws Exception {
        return generate(avatar, nickname, onion, fpr, qrPayload, style, "");
    }

    public static Bitmap generate(Bitmap avatar, String nickname, String onion, String fpr,
                                  String qrPayload, int style, String i2pB32) throws Exception {
        int idx = Math.max(0, Math.min(PALETTES.length - 1, style));
        int[] pal = PALETTES[idx];
        int cBg = pal[0], cText = pal[1], cAccent = pal[2], cSub = pal[3], cFoot = pal[4], cAvatarBg = pal[5];

        final int W = 1080;
        final int H = 1500;
        Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(cBg);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        // top brand bar
        p.setColor(cAccent);
        c.drawRoundRect(new RectF(84, 84, 100, 180), 8, 8, p);
        p.setColor(cText);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(46);
        c.drawText("Burrow", 124, 136, p);
        p.setTextSize(27);
        p.setColor(cSub);
        String topRight = "端到端加密私聊名片";
        c.drawText(topRight, W - 84 - p.measureText(topRight), 134, p);

        // avatar (circular)
        float ax = 84, ay = 196, as = 190;
        p.setColor(cAvatarBg);
        c.drawCircle(ax + as / 2, ay + as / 2, as / 2, p);
        if (avatar != null) {
            c.save();
            Path clip = new Path();
            clip.addCircle(ax + as / 2, ay + as / 2, as / 2, Path.Direction.CW);
            c.clipPath(clip);
            Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(avatar, null, new RectF(ax, ay, ax + as, ay + as), bp);
            c.restore();
        }
        // nickname
        String nick = (nickname == null || nickname.trim().isEmpty()) ? "Burrow 用户" : nickname.trim();
        p.setColor(cText);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(58);
        float nickX = ax + as + 38;
        c.drawText(nick, nickX, ay + 92, p);
        p.setColor(cSub);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(29);
        c.drawText("扫码添加我为私聊联系人", nickX, ay + 148, p);
        if (i2pB32 != null && !i2pB32.trim().isEmpty()) {
            p.setColor(cSub);
            p.setTypeface(Typeface.MONOSPACE);
            p.setTextSize(23);
            String i2pLine = "I2P · " + i2pB32.trim();
            if (p.measureText(i2pLine) > W - 168) p.setTextSize(20);
            c.drawText(i2pLine, 84, 404, p);
        }

        // QR panel
        Bitmap qr = QrUtils.encode(qrPayload, 560);
        RectF qrPanel = new RectF(230, 430, 850, 1050);
        Paint panel = new Paint(Paint.ANTI_ALIAS_FLAG);
        panel.setColor(Color.WHITE);
        c.drawRoundRect(qrPanel, 28, 28, panel);
        if (idx == STYLE_LIGHT || idx == STYLE_WARM) {
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(3f);
            border.setColor(0xFFE3E8EE);
            c.drawRoundRect(qrPanel, 28, 28, border);
        }
        Paint qp = new Paint(Paint.ANTI_ALIAS_FLAG);
        qp.setFilterBitmap(false);
        c.drawBitmap(qr, null, new Rect(260, 460, 820, 1020), qp);
        qr.recycle();

        // labels and onion/fingerprint
        float left = 84;
        p.setColor(cAccent);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(28);
        c.drawText("洋葱地址 · onion", left, 1122, p);
        p.setColor(cText);
        p.setTypeface(Typeface.MONOSPACE);
        p.setTextSize(30);
        float y = drawWrapped(c, onion == null ? "" : onion, left, 1168, W - 168, p, 42);

        p.setColor(cAccent);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(28);
        c.drawText("身份指纹 · fingerprint", left, y + 26, p);
        p.setColor(cText);
        p.setTypeface(Typeface.MONOSPACE);
        p.setTextSize(40);
        c.drawText(fpr == null ? "" : fpr, left, y + 78, p);

        p.setColor(cFoot);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(25);
        String foot = "打开 Burrow → 扫一扫 · 无账号 · X3DH + Double Ratchet";
        c.drawText(foot, left, H - 54, p);
        return out;
    }

    private static float drawWrapped(Canvas c, String text, float x, float y, float maxWidth,
                                     Paint p, float lineHeight) {
        String rest = text == null ? "" : text;
        int lines = 0;
        while (!rest.isEmpty() && lines < 3) {
            int count = p.breakText(rest, true, maxWidth, null);
            if (count <= 0) break;
            c.drawText(rest.substring(0, count), x, y, p);
            rest = rest.substring(count);
            y += lineHeight;
            lines++;
        }
        return y;
    }
}
