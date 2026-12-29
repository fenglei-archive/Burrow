package org.securechat.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;

import org.purplei2p.i2pd.nativelib.I2pdNative;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * v11 alpha：在独立 :i2p 进程里承载官方 libi2pd.so。
 *
 * 主进程只通过本机内部 SAM 桥（127.0.0.1:17656）连接；路由器崩溃不会拖垮聊天进程。
 * 原生 i2pd 的全局状态在一个进程内只能初始化一次，所以停止后直接结束这个独立进程。
 */
public class I2pRouterService extends Service {
    public static final String ACTION_START = "org.securechat.mobile.action.I2P_START";
    public static final String ACTION_STOP = "org.securechat.mobile.action.I2P_STOP";
    private static final String CHANNEL_ID = "burrow_i2p";
    private static final int NOTIF_ID = 0xB0121;
    private static final String STATUS_FILE = "i2p_router_status.txt";

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean startedNative;
    private volatile boolean stopping;

    public static boolean start(Context context) {
        try {
            Intent i = new Intent(context, I2pRouterService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
            else context.startService(i);
            return true;
        } catch (Throwable e) {
            Diag.log(context, "embedded i2p start service failed: " + e);
            setStatus(context, "error:" + simple(e));
            return false;
        }
    }

    public static void stop(Context context) {
        try {
            context.stopService(new Intent(context, I2pRouterService.class));
        } catch (Throwable ignored) {}
    }

    public static String readStatus(Context context) {
        try (FileInputStream in = new FileInputStream(new File(context.getFilesDir(), STATUS_FILE))) {
            byte[] b = new byte[4096];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, StandardCharsets.UTF_8).trim();
        } catch (Throwable e) {
            return "";
        }
    }

    public static void clearStatus(Context context) {
        setStatus(context, "");
    }

    private static void setStatus(Context context, String s) {
        try (FileOutputStream out = new FileOutputStream(new File(context.getFilesDir(), STATUS_FILE), false)) {
            String clean = s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').trim();
            out.write(clean.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private static String simple(Throwable e) {
        String m = e == null ? "" : e.getMessage();
        return (m == null || m.isEmpty()) ? String.valueOf(e) : m;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        thread = new HandlerThread("burrow-i2p-router");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            startForeground(NOTIF_ID, notification("正在停止 I2P 路由…"));
            stopRouter();
            return START_NOT_STICKY;
        }
        // startForegroundService 要求尽快切到前台；原生初始化放在后台线程。
        startForeground(NOTIF_ID, notification("I2P 路由正在启动…"));
        if (handler != null) handler.post(this::ensureStarted);
        return START_STICKY;
    }

    private void ensureStarted() {
        if (startedNative || stopping) return;
        stage("assets");
        File dataDir = new File(getFilesDir(), "i2pd");
        try {
            if (!dataDir.exists() && !dataDir.mkdirs()) throw new Exception("无法创建 i2pd 数据目录");
            copyAssets("i2p", dataDir);
            // 配置由 Burrow 管理，每次启动覆盖，保证 SAM 配置正确。
            copyAssetFile("i2p/i2pd.conf", new File(dataDir, "i2pd.conf"));
            copyAssetFile("i2p/tunnels.conf", new File(dataDir, "tunnels.conf"));
            List<String> args = new ArrayList<>();
            args.add("--datadir=" + dataDir.getAbsolutePath());
            args.add("--conf=" + new File(dataDir, "i2pd.conf").getAbsolutePath());
            args.add("--tunconf=" + new File(dataDir, "tunnels.conf").getAbsolutePath());
            args.add("--certsdir=" + new File(dataDir, "certificates").getAbsolutePath());
            // 配置文件和命令行都明确打开 SAM，避免配置路径解析不一致。
            args.add("--sam.enabled=true");
            args.add("--sam.address=127.0.0.1");
            args.add("--sam.port=17656");
            I2pdNative.setFatalHandler(msg -> {
                Diag.log(this, "i2pd fatal: " + msg);
                setStatus(this, "error:" + msg);
            });
            stage("load");
            I2pdNative.version();
            stage("init");
            String err = I2pdNative.init(dataDir.getAbsolutePath(), args.toArray(new String[0]), "english");
            if (err != null) {
                fail("i2pd init 失败: " + err + nativeLogTail());
                return;
            }
            stage("start");
            err = I2pdNative.start();
            if (err != null) {
                fail("i2pd 启动失败: " + err + nativeLogTail());
                return;
            }
            startedNative = true;
            setStatus(this, "running");
            updateNotification("I2P 路由运行中 · 内部 SAM 127.0.0.1:17656");
            Diag.log(this, "embedded i2pd " + I2pdNative.version() + " started");
        } catch (Throwable e) {
            fail("I2P 异常: " + simple(e));
        }
    }

    private String nativeLogTail() {
        try {
            long[] first = new long[1];
            String[] lines = I2pdNative.readLog(0, 5000, first);
            if (lines == null || lines.length == 0) return "";
            int start = Math.max(0, lines.length - 8);
            StringBuilder sb = new StringBuilder(" [");
            for (int i = start; i < lines.length; i++) {
                if (sb.length() > 1) sb.append(" | ");
                String line = lines[i] == null ? "" : lines[i].replace('\n', ' ').replace('\r', ' ');
                sb.append(line);
            }
            return sb.append(']').toString();
        } catch (Throwable e) {
            return "";
        }
    }

    private void stage(String name) {
        setStatus(this, "stage:" + name);
        String label = name;
        if ("assets".equals(name)) label = "准备资源";
        else if ("load".equals(name)) label = "加载原生库";
        else if ("init".equals(name)) label = "初始化 i2pd";
        else if ("start".equals(name)) label = "启动 i2pd";
        updateNotification("I2P 路由：" + label + "…");
    }

    private void fail(String message) {
        Diag.log(this, message);
        setStatus(this, "error:" + message);
        updateNotification(message);
        try {
            if (startedNative) I2pdNative.stop();
        } catch (Throwable ignored) {}
        stopSelf();
        Process.killProcess(Process.myPid());
    }

    private void stopRouter() {
        stopping = true;
        if (handler == null) {
            stopSelf();
            return;
        }
        handler.post(() -> {
            try {
                if (startedNative) I2pdNative.stop();
            } catch (Throwable ignored) {}
            setStatus(this, "stopped");
            stopSelf();
            if (thread != null) thread.quitSafely();
            Process.killProcess(Process.myPid());
        });
    }

    @Override
    public void onDestroy() {
        stopping = true;
        if (handler != null && thread != null && thread.isAlive()) {
            handler.post(() -> {
                try {
                    if (startedNative) I2pdNative.stop();
                } catch (Throwable ignored) {}
                setStatus(this, "stopped");
                thread.quitSafely();
                Process.killProcess(Process.myPid());
            });
        } else {
            try {
                if (startedNative) I2pdNative.stop();
            } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    private void copyAssets(String assetPath, File target) throws Exception {
        String[] children = getAssets().list(assetPath);
        if (children == null || children.length == 0) {
            if (!target.exists()) copyAssetFile(assetPath, target);
            return;
        }
        if (!target.exists() && !target.mkdirs()) throw new Exception("无法创建 " + target);
        for (String child : children) {
            copyAssets(assetPath + "/" + child, new File(target, child));
        }
    }

    private void copyAssetFile(String assetPath, File target) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (InputStream in = getAssets().open(assetPath);
             OutputStream out = new FileOutputStream(target, false)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                "Burrow I2P 路由", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Burrow 内置的 I2P 路由");
        nm.createNotificationChannel(ch);
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0xB0121, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Burrow I2P 路由")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, notification(text));
        } catch (Throwable ignored) {}
    }
}
