package org.securechat.mobile;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/** 方形头像裁剪视图：单指拖动、双指缩放；预览与裁剪输出使用同一套变换。 */
public class AvatarCropView extends View {
    private Bitmap bitmap;
    private float zoom = 1f;
    private float tx = 0f;
    private float ty = 0f;
    private float lastX;
    private float lastY;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mask = new Path();
    private final ScaleGestureDetector scaleDetector;

    public AvatarCropView(Context c) {
        super(c);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(Math.max(2f, 2f * c.getResources().getDisplayMetrics().density));
        border.setColor(0xCCFFFFFF);
        maskPaint.setStyle(Paint.Style.FILL);
        maskPaint.setColor(0x99000000);
        scaleDetector = new ScaleGestureDetector(c,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        zoom = Math.max(1f, Math.min(5f, zoom * detector.getScaleFactor()));
                        clamp();
                        invalidate();
                        return true;
                    }
                });
        setBackgroundColor(Color.parseColor("#0B1220"));
    }

    public void setBitmap(Bitmap b) {
        bitmap = b;
        zoom = 1f;
        tx = 0f;
        ty = 0f;
        invalidate();
    }

    private float side() {
        return Math.min(getWidth(), getHeight());
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        int s = Math.min(w, h);
        if (s <= 0) s = 200;
        setMeasuredDimension(s, s);
    }

    private float currentScale() {
        if (bitmap == null || side() <= 0) return 1f;
        float base = Math.max(side() / (float) bitmap.getWidth(),
                side() / (float) bitmap.getHeight());
        return base * zoom;
    }

    private void clamp() {
        if (bitmap == null || side() <= 0) return;
        float s = currentScale();
        float maxX = Math.max(0f, (bitmap.getWidth() * s - side()) / 2f);
        float maxY = Math.max(0f, (bitmap.getHeight() * s - side()) / 2f);
        tx = Math.max(-maxX, Math.min(maxX, tx));
        ty = Math.max(-maxY, Math.min(maxY, ty));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bitmap == null) return;
        float s = side();
        float left = (getWidth() - s) / 2f;
        float top = (getHeight() - s) / 2f;
        canvas.save();
        // 只画裁剪方形以内的部分，避免图片溢出预览框造成“看到的范围”和实际裁剪不一致
        canvas.clipRect(left, top, left + s, top + s);
        canvas.translate(getWidth() / 2f + tx, getHeight() / 2f + ty);
        float scale = currentScale();
        canvas.scale(scale, scale);
        canvas.drawBitmap(bitmap, -bitmap.getWidth() / 2f, -bitmap.getHeight() / 2f, paint);
        canvas.restore();

        // 圆形以外压暗，直观显示最终圆形头像范围
        float cx = left + s / 2f;
        float cy = top + s / 2f;
        float r = s / 2f;
        mask.reset();
        mask.setFillType(Path.FillType.EVEN_ODD);
        mask.addRect(left, top, left + s, top + s, Path.Direction.CW);
        mask.addCircle(cx, cy, r, Path.Direction.CW);
        canvas.drawPath(mask, maskPaint);
        canvas.drawCircle(cx, cy, r - border.getStrokeWidth(), border);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = e.getX();
                lastY = e.getY();
                getParent().requestDisallowInterceptTouchEvent(true);
                break;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() == 1) {
                    tx += e.getX() - lastX;
                    ty += e.getY() - lastY;
                    lastX = e.getX();
                    lastY = e.getY();
                    clamp();
                    invalidate();
                }
                break;
            case MotionEvent.ACTION_POINTER_UP: {
                int skip = e.getActionIndex();
                int keep = skip == 0 ? 1 : 0;
                if (e.getPointerCount() > keep) {
                    lastX = e.getX(keep);
                    lastY = e.getY(keep);
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                break;
        }
        return true;
    }

    /** 按预览的同一套变换输出 size×size 方形头像。 */
    public Bitmap crop(int size) {
        if (bitmap == null || side() <= 0) return null;
        float k = size / side();
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(Color.parseColor("#0B1220"));
        c.translate(size / 2f + tx * k, size / 2f + ty * k);
        float scale = currentScale() * k;
        c.scale(scale, scale);
        c.drawBitmap(bitmap, -bitmap.getWidth() / 2f, -bitmap.getHeight() / 2f, paint);
        return out;
    }

    public String debugInfo() {
        return "view=" + getWidth() + "x" + getHeight()
                + " side=" + side()
                + " bmp=" + (bitmap == null ? "null" : bitmap.getWidth() + "x" + bitmap.getHeight())
                + " zoom=" + zoom + " tx=" + tx + " ty=" + ty
                + " scale=" + currentScale();
    }
}
