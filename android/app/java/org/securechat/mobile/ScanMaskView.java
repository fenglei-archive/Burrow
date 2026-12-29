package org.securechat.mobile;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** 扫码页的取景框：四周压暗、四角描边、中间来回移动的扫描线。 */
public class ScanMaskView extends View {
    private final Paint dim = new Paint();
    private final Paint corner = new Paint();
    private final Paint scanGlow = new Paint();
    private final Paint scanLine = new Paint();
    private final RectF frame = new RectF();
    private ValueAnimator animator;
    private float phase = 0.5f;

    public ScanMaskView(Context context) {
        super(context);
        dim.setColor(0xB8000000);
        corner.setColor(0xFF35B98C);
        corner.setStyle(Paint.Style.STROKE);
        corner.setStrokeWidth(dp(3.5f));
        corner.setStrokeCap(Paint.Cap.ROUND);
        scanGlow.setColor(0x5535B98C);
        scanGlow.setStyle(Paint.Style.STROKE);
        scanGlow.setStrokeWidth(dp(12));
        scanLine.setColor(0xFF5FE0B4);
        scanLine.setStyle(Paint.Style.STROKE);
        scanLine.setStrokeWidth(dp(2));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float side = Math.min(w, h) * 0.68f;
        float left = (w - side) / 2f;
        float top = (h - side) / 2f - h * 0.04f;
        top = Math.max(dp(72), Math.min(top, h - side - dp(150)));
        frame.set(left, top, left + side, top + side);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || frame.isEmpty()) return;
        // 压暗取景框外部
        canvas.drawRect(0, 0, w, frame.top, dim);
        canvas.drawRect(0, frame.bottom, w, h, dim);
        canvas.drawRect(0, frame.top, frame.left, frame.bottom, dim);
        canvas.drawRect(frame.right, frame.top, w, frame.bottom, dim);

        // 四角
        float len = dp(30);
        canvas.drawLine(frame.left, frame.top + len, frame.left, frame.top, corner);
        canvas.drawLine(frame.left, frame.top, frame.left + len, frame.top, corner);
        canvas.drawLine(frame.right, frame.top + len, frame.right, frame.top, corner);
        canvas.drawLine(frame.right, frame.top, frame.right - len, frame.top, corner);
        canvas.drawLine(frame.left, frame.bottom - len, frame.left, frame.bottom, corner);
        canvas.drawLine(frame.left, frame.bottom, frame.left + len, frame.bottom, corner);
        canvas.drawLine(frame.right, frame.bottom - len, frame.right, frame.bottom, corner);
        canvas.drawLine(frame.right, frame.bottom, frame.right - len, frame.bottom, corner);

        // 扫描线
        float margin = dp(14);
        float y = frame.top + margin + phase * (frame.height() - margin * 2);
        canvas.drawLine(frame.left + dp(12), y, frame.right - dp(12), y, scanGlow);
        canvas.drawLine(frame.left + dp(12), y, frame.right - dp(12), y, scanLine);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (animator == null) {
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(1800);
            animator.setRepeatMode(ValueAnimator.REVERSE);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(a -> {
                phase = (float) a.getAnimatedValue();
                invalidate();
            });
        }
        if (!animator.isStarted()) animator.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) animator.cancel();
        super.onDetachedFromWindow();
    }
}
