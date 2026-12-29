package org.securechat.mobile;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/** 圆形头像：内置彩色表情/首字头像，或本地图片（圆形裁剪）。 */
public class AvatarView extends View {
    public static final String[] GLYPHS = {"😀", "🐱", "🦊", "🐼", "🌙", "🌟", "🌸", "🍀"};
    public static final int[] COLORS = {
            0xFFF59E0B, 0xFFEC4899, 0xFF8B5CF6, 0xFF10B981,
            0xFF3B82F6, 0xFFEF4444, 0xFF14B8A6, 0xFF6366F1
    };
    private static final int[] SEED_COLORS = {
            0xFF3B82F6, 0xFF0EA5E9, 0xFF10B981, 0xFFF59E0B,
            0xFFEF4444, 0xFF8B5CF6, 0xFFEC4899, 0xFF14B8A6
    };

    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clip = new Path();
    private Bitmap bitmap;
    private String glyph = "?";
    private int color = 0xFF3B82F6;
    private int textColor = 0xFFFFFFFF;
    private boolean emoji;

    public AvatarView(Context c) {
        super(c);
        init();
    }

    public AvatarView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setFakeBoldText(true);
    }

    public void setGlyph(String glyph, int color, int textColor) {
        this.bitmap = null;
        this.glyph = (glyph == null || glyph.isEmpty()) ? "?" : glyph;
        this.color = color;
        this.textColor = textColor;
        this.emoji = false;
        invalidate();
    }

    public void setEmoji(String glyph, int color) {
        this.bitmap = null;
        this.glyph = glyph == null ? "?" : glyph;
        this.color = color;
        this.textColor = 0xFFFFFFFF;
        this.emoji = true;
        invalidate();
    }

    public void setBitmap(Bitmap b) {
        if (b == null) {
            this.bitmap = null;
            invalidate();
            return;
        }
        // 统一成方形位图：非 SQUARE 时居中裁方形，再交给 onDraw 画进圆形目标区域
        try {
            int w = b.getWidth();
            int h = b.getHeight();
            int side = Math.min(w, h);
            if (w != h) {
                this.bitmap = Bitmap.createBitmap(b, (w - side) / 2, (h - side) / 2, side, side);
            } else {
                this.bitmap = b;
            }
        } catch (Throwable e) {
            this.bitmap = b;
        }
        invalidate();
    }

    /** 根据名称/指纹生成稳定的头像（群聊/联系人）。 */
    public void setSeed(String seed, String name, boolean group) {
        this.bitmap = null;
        this.emoji = false;
        String s = seed == null ? "" : seed;
        int hash = s.hashCode();
        if (hash == Integer.MIN_VALUE) hash = 0;
        this.color = group ? 0xFF0F766E : SEED_COLORS[Math.abs(hash) % SEED_COLORS.length];
        String g = (name == null || name.trim().isEmpty()) ? (group ? "群" : "?") : name.trim();
        if (group && g.length() > 1) g = "群";
        int cp = g.codePointAt(0);
        String first = new String(Character.toChars(cp));
        if (!group) {
            first = first.toUpperCase();
        }
        this.glyph = first;
        this.textColor = 0xFFFFFFFF;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;
        float cy = h / 2f;
        float r = Math.min(w, h) / 2f;
        if (bitmap != null) {
            circlePaint.setColor(0xFF9CA3AF);
            canvas.drawCircle(cx, cy, r, circlePaint);
            clip.reset();
            clip.addCircle(cx, cy, r, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clip);
            // 用源矩形 → 目标圆外接正方形的绘制方式，避免缩放/平移叠加或密度缩放造成错位
            Rect src = new Rect(0, 0, bitmap.getWidth(), bitmap.getHeight());
            RectF dst = new RectF(cx - r, cy - r, cx + r, cy + r);
            canvas.drawBitmap(bitmap, src, dst, bitmapPaint);
            canvas.restore();
            return;
        }
        circlePaint.setColor(color);
        canvas.drawCircle(cx, cy, r, circlePaint);
        textPaint.setColor(textColor);
        textPaint.setTextSize(r * (emoji ? 1.05f : 0.92f));
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(glyph, cx, baseline, textPaint);
    }

    /** 按目标像素解码本地图片，失败返回 null。 */
    public static Bitmap decode(String path, int reqPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxSide / sample > Math.max(64, reqPx)) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, opts);
        } catch (Throwable e) {
            return null;
        }
    }
}
