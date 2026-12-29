package org.securechat.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 相机扫一扫：后台线程打开 Camera1 + ZXing 解帧；也支持从相册选二维码图片。 */
public class ScanActivity extends Activity implements SurfaceHolder.Callback {
    public static final String EXTRA_QR = "qr_text";
    private static final int REQ_CAMERA = 401;
    private static final int REQ_PICK = 402;
    private static final int COLOR_BG = 0xFF0A0F0E;
    private static final int COLOR_ACCENT = 0xFF35B98C;
    private static final int COLOR_ON_ACCENT = 0xFF07120E;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFF9FB2AA;

    private FrameLayout root;
    private SurfaceView surfaceView;
    private SurfaceHolder holder;
    private TextView statusText;
    private TextView retryBtn;
    private TextView galleryBtn;
    private TextView torchBtn;
    private ProgressBar loader;

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private Camera camera;
    private int previewW;
    private int previewH;
    private volatile boolean resumed;
    private volatile boolean surfaceReady;
    private volatile boolean destroyed;
    private volatile boolean previewStarted;
    private volatile boolean torchAvailable;
    private volatile boolean torchOn;
    private boolean openingCamera;
    private boolean permissionDeniedOnce;
    private volatile boolean finished;
    private long lastPreviewSubmit;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final AtomicBoolean decoding = new AtomicBoolean(false);

    private final Runnable openTimeout = new Runnable() {
        @Override
        public void run() {
            if (!finished && !previewStarted && !isFinishing()) {
                showRetry("重试相机", "相机启动较慢，可继续等待，或重试 / 从相册选择");
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(COLOR_BG);
        getWindow().setNavigationBarColor(COLOR_BG);
        cameraThread = new HandlerThread("burrow-scan-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        buildUi();
        if (!hasCameraPermission()) {
            statusText.setText("需要相机权限才能扫码");
            loader.setVisibility(View.GONE);
            requestCameraPermission();
        } else if (!surfaceReady) {
            statusText.setText("正在启动相机…");
        }
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(COLOR_BG);
        surfaceView = new SurfaceView(this);
        holder = surfaceView.getHolder();
        holder.addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        root.addView(new ScanMaskView(this), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 顶部：返回 / 标题 / 手电筒
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(16), dp(14), dp(16), 0);
        TextView back = pill("‹", COLOR_TEXT, 0x99000000, 0, 30, v -> finish());
        back.setIncludeFontPadding(false);
        back.setPadding(0, 0, 0, dp(4));
        top.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView title = new TextView(this);
        title.setText("扫一扫");
        title.setTextColor(COLOR_TEXT);
        title.setTextSize(19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        torchBtn = pill("手电筒", COLOR_TEXT, 0x99000000, 0, 13, v -> toggleTorch());
        torchBtn.setVisibility(View.INVISIBLE);
        top.addView(torchBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(top, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        // 底部：提示 / 状态 / 重试 + 相册
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        bottom.setPadding(dp(20), dp(14), dp(20), dp(14));
        bottom.setBackground(rounded(0xB3000000, 22, 0));

        TextView hint = new TextView(this);
        hint.setText("将二维码放入框内，自动识别");
        hint.setTextColor(COLOR_TEXT);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        bottom.addView(hint);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER);
        loader = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        loader.setIndeterminateTintList(ColorStateList.valueOf(COLOR_ACCENT));
        statusRow.addView(loader, new LinearLayout.LayoutParams(dp(18), dp(18)));
        statusText = new TextView(this);
        statusText.setText("正在准备相机…");
        statusText.setTextColor(COLOR_MUTED);
        statusText.setTextSize(13);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.leftMargin = dp(8);
        statusRow.addView(statusText, stlp);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.topMargin = dp(8);
        bottom.addView(statusRow, srlp);

        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        retryBtn = pill("重试相机", COLOR_ACCENT, 0x00000000, COLOR_ACCENT, 14, v -> onRetry());
        retryBtn.setVisibility(View.GONE);
        galleryBtn = pill("从相册选择", COLOR_ON_ACCENT, COLOR_ACCENT, 0, 14, v -> pickImage());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        buttonRow.addView(retryBtn, rlp);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        glp.leftMargin = dp(8);
        buttonRow.addView(galleryBtn, glp);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brlp.topMargin = dp(12);
        bottom.addView(buttonRow, brlp);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        blp.setMargins(dp(18), 0, dp(18), dp(24));
        root.addView(bottom, blp);

        setContentView(root);
    }

    private TextView pill(String text, int textColor, int fillColor, int strokeColor, int textSize,
                          View.OnClickListener click) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(textColor);
        v.setTextSize(textSize);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setGravity(Gravity.CENTER);
        v.setPadding(dp(16), dp(10), dp(16), dp(10));
        v.setBackground(rounded(fillColor, 22, strokeColor));
        v.setClickable(true);
        v.setFocusable(true);
        v.setOnClickListener(click);
        return v;
    }

    private GradientDrawable rounded(int fill, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(1)), strokeColor);
        return g;
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCameraPermission() {
        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable e) {
            toast("请在系统设置中允许 Burrow 使用相机");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (hasCameraPermission() && surfaceReady && !previewStarted) {
            showLoading("正在启动相机…");
            postOpenCamera();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(openTimeout);
        if (cameraHandler != null) cameraHandler.post(this::releaseCameraNow);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        main.removeCallbacks(openTimeout);
        if (cameraHandler != null) cameraHandler.post(this::releaseCameraNow);
        if (cameraThread != null) cameraThread.quitSafely();
        decoder.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        if (hasCameraPermission()) {
            permissionDeniedOnce = false;
            if (surfaceReady && resumed) {
                showLoading("正在启动相机…");
                postOpenCamera();
            }
        } else {
            permissionDeniedOnce = true;
            showRetry("授权相机", "未授予相机权限，可授权或改用相册");
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        surfaceReady = true;
        if (resumed && hasCameraPermission()) {
            showLoading("正在启动相机…");
            postOpenCamera();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        if (cameraHandler != null) cameraHandler.post(this::releaseCameraNow);
    }

    private void postOpenCamera() {
        if (cameraHandler == null) return;
        cameraHandler.post(this::openCameraNow);
    }

    private void showLoading(String message) {
        if (destroyed) return;
        statusText.setText(message);
        loader.setVisibility(View.VISIBLE);
        retryBtn.setVisibility(View.GONE);
    }

    private void showRetry(String label, String message) {
        if (destroyed) return;
        statusText.setText(message);
        loader.setVisibility(View.GONE);
        retryBtn.setText(label);
        retryBtn.setVisibility(View.VISIBLE);
        torchBtn.setVisibility(View.INVISIBLE);
    }

    private void onRetry() {
        if (hasCameraPermission()) {
            if (!previewStarted) {
                showLoading("正在启动相机…");
                postOpenCamera();
            }
        } else if (permissionDeniedOnce
                && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            openAppSettings();
        } else {
            requestCameraPermission();
        }
    }

    @SuppressWarnings("deprecation")
    private void openCameraNow() {
        if (destroyed || !resumed || !surfaceReady || camera != null || openingCamera
                || !hasCameraPermission()) return;
        openingCamera = true;
        long t0 = SystemClock.elapsedRealtime();
        runOnUiThread(() -> showLoading("正在启动相机…"));
        main.removeCallbacks(openTimeout);
        main.postDelayed(openTimeout, 6000L);
        Camera cam = null;
        try {
            int camId = chooseBackCameraId();
            try {
                cam = Camera.open(camId);
            } catch (Throwable first) {
                if (camId != 0) cam = Camera.open(0);
                else throw first;
            }
            if (cam == null) throw new Exception("无法打开相机");
            if (destroyed || !resumed || !surfaceReady) throw new Exception("扫描页已关闭");

            Camera.Parameters params = cam.getParameters();
            List<Camera.Size> sizes = params.getSupportedPreviewSizes();
            Camera.Size size = choosePreviewSize(sizes);
            if (size != null) {
                params.setPreviewSize(size.width, size.height);
                previewW = size.width;
                previewH = size.height;
            }
            try {
                params.setPreviewFormat(android.graphics.ImageFormat.NV21);
            } catch (Throwable ignored) {}
            try {
                List<String> focusModes = params.getSupportedFocusModes();
                if (focusModes != null) {
                    if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                        params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                    } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                        params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                    }
                }
            } catch (Throwable ignored) {}
            try {
                List<String> flashModes = params.getSupportedFlashModes();
                torchAvailable = flashModes != null
                        && flashModes.contains(Camera.Parameters.FLASH_MODE_TORCH);
                if (torchAvailable) params.setFlashMode(Camera.Parameters.FLASH_MODE_OFF);
            } catch (Throwable ignored) {
                torchAvailable = false;
            }
            cam.setParameters(params);
            cam.setDisplayOrientation(90);
            cam.setPreviewDisplay(holder);
            cam.setPreviewCallback((data, c) -> onPreviewFrame(data, c));
            cam.startPreview();
            if (destroyed || !resumed || !surfaceReady) throw new Exception("扫描页已关闭");
            camera = cam;
            previewStarted = true;
            torchOn = false;
            openingCamera = false;
            long ms = SystemClock.elapsedRealtime() - t0;
            Diag.log(this, "scanner camera ready " + previewW + "x" + previewH + " in " + ms + "ms");
            runOnUiThread(this::onCameraReady);
        } catch (Throwable e) {
            openingCamera = false;
            previewStarted = false;
            if (cam != null) {
                try { cam.setPreviewCallback(null); } catch (Throwable ignored) {}
                try { cam.stopPreview(); } catch (Throwable ignored) {}
                try { cam.release(); } catch (Throwable ignored) {}
            }
            final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            Diag.log(this, "scanner camera error: " + msg);
            main.post(() -> onCameraError(msg));
        }
    }

    private int chooseBackCameraId() {
        int count = 0;
        try { count = Camera.getNumberOfCameras(); } catch (Throwable ignored) {}
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < count; i++) {
            try {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return i;
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    private Camera.Size choosePreviewSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        int[][] prefer = {{1280, 720}, {960, 540}, {960, 720}, {800, 600}, {640, 480}, {1280, 960}};
        for (int[] want : prefer) {
            for (Camera.Size s : sizes) {
                if (s.width == want[0] && s.height == want[1]) return s;
            }
        }
        Camera.Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Camera.Size s : sizes) {
            if (s.width > 1920) continue;
            double ratio = (double) s.width / s.height;
            double score = Math.abs(ratio - 16.0 / 9.0) * 1000
                    + Math.abs((double) s.width * s.height - 1280.0 * 720.0) / 1000000.0;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best != null ? best : sizes.get(0);
    }

    private void onCameraReady() {
        if (destroyed) return;
        main.removeCallbacks(openTimeout);
        previewStarted = true;
        statusText.setText("将二维码放入框内，自动识别");
        loader.setVisibility(View.GONE);
        retryBtn.setVisibility(View.GONE);
        updateTorchUi();
        adjustSurfaceSize();
    }

    private void adjustSurfaceSize() {
        if (root == null || surfaceView == null || previewW <= 0 || previewH <= 0) return;
        int sw = root.getWidth();
        int sh = root.getHeight();
        if (sw <= 0 || sh <= 0) return;
        // 竖屏显示时，预览的高宽比 = 传感器预览的宽高比
        float aspect = previewW / (float) previewH;
        int w = sw;
        int h = Math.round(sw * aspect);
        if (h > sh) {
            h = sh;
            w = Math.round(sh / aspect);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
    }

    private void onCameraError(String message) {
        main.removeCallbacks(openTimeout);
        previewStarted = false;
        torchAvailable = false;
        torchOn = false;
        torchBtn.setVisibility(View.INVISIBLE);
        statusText.setText("相机不可用，请重试或从相册选择"
                + (message == null || message.isEmpty() ? "" : "（" + message + "）"));
        loader.setVisibility(View.GONE);
        retryBtn.setText("重试相机");
        retryBtn.setVisibility(View.VISIBLE);
    }

    private void toggleTorch() {
        if (!torchAvailable || finished) return;
        if (cameraHandler == null) return;
        cameraHandler.post(() -> {
            if (camera == null || !torchAvailable) return;
            try {
                Camera.Parameters p = camera.getParameters();
                List<String> modes = p.getSupportedFlashModes();
                if (modes == null || !modes.contains(Camera.Parameters.FLASH_MODE_TORCH)) return;
                boolean next = !torchOn;
                p.setFlashMode(next ? Camera.Parameters.FLASH_MODE_TORCH
                        : Camera.Parameters.FLASH_MODE_OFF);
                camera.setParameters(p);
                torchOn = next;
                runOnUiThread(this::updateTorchUi);
            } catch (Throwable ignored) {}
        });
    }

    private void updateTorchUi() {
        if (destroyed || torchBtn == null) return;
        if (!torchAvailable) {
            torchBtn.setVisibility(View.INVISIBLE);
            return;
        }
        torchBtn.setText(torchOn ? "手电筒 开" : "手电筒");
        torchBtn.setTextColor(torchOn ? COLOR_ON_ACCENT : COLOR_TEXT);
        torchBtn.setBackground(rounded(torchOn ? COLOR_ACCENT : 0x99000000, 22, 0));
        torchBtn.setVisibility(View.VISIBLE);
    }

    @SuppressWarnings("deprecation")
    private void onPreviewFrame(byte[] data, Camera cam) {
        if (finished || !resumed || data == null || previewW <= 0 || previewH <= 0) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastPreviewSubmit < 120L) return;
        lastPreviewSubmit = now;
        if (!decoding.compareAndSet(false, true)) return;
        final int w = previewW;
        final int h = previewH;
        final byte[] yPlane;
        try {
            yPlane = Arrays.copyOf(data, w * h);
        } catch (Throwable e) {
            decoding.set(false);
            return;
        }
        decoder.execute(() -> {
            String text = QrUtils.decodeYuv(yPlane, w, h);
            decoding.set(false);
            if (text != null && !text.isEmpty()) {
                main.post(() -> finishWithResult(text));
            }
        });
    }

    private void releaseCameraNow() {
        if (camera != null) {
            try { camera.setPreviewCallback(null); } catch (Throwable ignored) {}
            try { camera.stopPreview(); } catch (Throwable ignored) {}
            try { camera.release(); } catch (Throwable ignored) {}
            camera = null;
        }
        previewStarted = false;
        torchAvailable = false;
        torchOn = false;
        if (!destroyed) main.post(this::updateTorchUi);
    }

    private void pickImage() {
        try {
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.setType("image/*");
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(pick, "选择二维码图片"), REQ_PICK);
        } catch (Throwable e) {
            toast("没有可用的图片选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (bmp == null) {
                toast("图片无法读取");
                return;
            }
            String text = QrUtils.decodeBitmap(bmp);
            bmp.recycle();
            if (text == null || text.isEmpty()) {
                toast("图片里没有识别到二维码");
                return;
            }
            finishWithResult(text);
        } catch (Throwable e) {
            toast("读取图片失败");
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }

    private void finishWithResult(String text) {
        if (finished) return;
        finished = true;
        main.removeCallbacks(openTimeout);
        if (cameraHandler != null) cameraHandler.post(this::releaseCameraNow);
        Intent out = new Intent();
        out.putExtra(EXTRA_QR, text);
        setResult(RESULT_OK, out);
        finish();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
