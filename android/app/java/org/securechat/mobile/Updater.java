package org.securechat.mobile;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONObject;
import org.securechat.mobile.crypto.Primitives;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * GitHub Releases 更新器：读取 latest/download/update.json，验证 Ed25519 签名与 SHA-256，
 * 下载后通过系统安装器安装。更新源地址固定为本仓库 Releases。
 */
public final class Updater {
    public static final String MANIFEST_URL =
            "https://github.com/fenglei-archive/Burrow/releases/latest/download/update.json";
    public static final String EXTRA_OPEN_UPDATE = "burrow_open_update";
    private static final String UPDATE_PUBKEY_B64 = "IH7IocFa86qaQbypFUOtyvuM9jNuYiqa0h+w/0McQWA=";
    private static final String CHANNEL_ID = "burrow_updates";
    private static final long CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static Handler scheduler;
    private static boolean scheduled;
    private static volatile Info pendingUpdate;
    private static volatile PromptListener promptListener;
    private static volatile int torSocksPort = -1;

    /** 由 GroupController 在 Tor 就绪/停止时更新；更新器优先走这条同机 SOCKS 通道。 */
    public static void setTorSocksPort(int port) {
        torSocksPort = port > 0 ? port : -1;
    }

    private Updater() {}

    public static final class Info {
        public final int versionCode;
        public final String versionName;
        public final String apkUrl;
        public final String sha256;
        public final String notes;

        Info(int versionCode, String versionName, String apkUrl, String sha256, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.notes = notes == null ? "" : notes;
        }
    }

    public interface CheckCallback {
        void done(Info info, boolean hasUpdate, String error);
    }

    public interface DownloadCallback {
        void done(File file, String error);
    }

    public interface ProgressCallback {
        void onProgress(int percent);
    }

    public interface PromptListener {
        void onUpdateAvailable(Info info);
    }

    public static void setPromptListener(PromptListener l) {
        promptListener = l;
    }

    public static void clearPromptListener(PromptListener l) {
        if (promptListener == l) promptListener = null;
    }

    /** 取走后台检查期间发现的待提示更新；没有或已安装则返回 null。 */
    public static Info takePendingUpdate(Context c) {
        Info info = pendingUpdate;
        if (info == null) return null;
        if (info.versionCode <= installedVersionCode(c)) {
            pendingUpdate = null;
            return null;
        }
        pendingUpdate = null;
        return info;
    }

    public static boolean canRequestPackageInstalls(Context c) {
        try {
            return Build.VERSION.SDK_INT < 26 || c.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable e) {
            return false;
        }
    }

    public static int installedVersionCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return (int) (Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode);
        } catch (Throwable e) {
            return 0;
        }
    }

    public static Info parseAndVerify(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        int code = o.getInt("versionCode");
        String name = o.getString("versionName");
        String apk = o.getString("apk");
        String sha = o.getString("sha256").toLowerCase(Locale.ROOT);
        String notes = o.optString("notes", "");
        String sig = o.getString("sig");
        if (!apk.startsWith("https://github.com/fenglei-archive/Burrow/")) {
            throw new Exception("更新地址不在允许的仓库范围");
        }
        if (sha.length() != 64) throw new Exception("更新哈希格式错误");
        String canonical = "burrow-update-v1\n" + code + "\n" + name + "\n" + apk + "\n"
                + sha + "\n" + notes;
        byte[] pub = Primitives.b64d(UPDATE_PUBKEY_B64);
        byte[] sigBytes = Primitives.b64d(sig);
        if (pub.length != 32 || !Primitives.ed25519Verify(pub,
                canonical.getBytes(StandardCharsets.UTF_8), sigBytes)) {
            throw new Exception("更新清单签名校验失败");
        }
        return new Info(code, name, apk, sha, notes);
    }

    private static byte[] fetch(String url, int maxBytes, ProgressCallback progress) throws Exception {
        int proxyPort = torSocksPort;
        if (proxyPort > 0) {
            try {
                return fetchWithProxy(url, maxBytes, progress, proxyPort);
            } catch (Throwable torError) {
                try {
                    return fetchWithProxy(url, maxBytes, progress, -1);
                } catch (Throwable directError) {
                    throw new Exception("更新源连接失败：Tor " + safeError(torError)
                            + "；直连 " + safeError(directError));
                }
            }
        }
        return fetchWithProxy(url, maxBytes, progress, -1);
    }

    private static String safeError(Throwable e) {
        if (e == null) return "未知错误";
        String s = e.getMessage();
        return s == null || s.isEmpty() ? e.toString() : s;
    }

    private static byte[] fetchWithProxy(String url, int maxBytes, ProgressCallback progress,
                                         int proxyPort) throws Exception {
        URL current = new URL(url);
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection c;
            if (proxyPort > 0) {
                Proxy proxy = new Proxy(Proxy.Type.SOCKS,
                        new InetSocketAddress("127.0.0.1", proxyPort));
                c = (HttpURLConnection) current.openConnection(proxy);
            } else {
                c = (HttpURLConnection) current.openConnection();
            }
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "Burrow-Updater");
            int status = c.getResponseCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("重定向缺少地址");
                current = new URL(current, loc);
                continue;
            }
            if (status < 200 || status >= 300) {
                c.disconnect();
                throw new Exception("HTTP " + status);
            }
            int len = c.getContentLength();
            if (len > maxBytes) {
                c.disconnect();
                throw new Exception("文件过大");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[16384];
                int n;
                int total = 0;
                int lastPct = -100;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > maxBytes) throw new Exception("文件过大");
                    out.write(buf, 0, n);
                    if (progress != null) {
                        int pct = len > 0 ? Math.min(100, (int) (total * 100L / len)) : -1;
                        if (pct != lastPct) {
                            lastPct = pct;
                            progress.onProgress(pct);
                        }
                    }
                }
            } finally {
                c.disconnect();
            }
            return out.toByteArray();
        }
        throw new Exception("重定向过多");
    }

    public static void check(Context context, CheckCallback cb) {
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            Info info = null;
            String error = null;
            boolean hasUpdate = false;
            try {
                String json = new String(fetch(MANIFEST_URL, 256 * 1024, null), StandardCharsets.UTF_8);
                info = parseAndVerify(json);
                hasUpdate = info.versionCode > installedVersionCode(app);
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final Info fi = info;
            final boolean fh = hasUpdate;
            final String fe = error;
            new Handler(Looper.getMainLooper()).post(() -> cb.done(fi, fh, fe));
        }, "burrow-update-check").start();
    }

    /** 下载 APK、校验 SHA-256，然后调起系统安装器。回调在主线程。 */
    public static void downloadAndInstall(Activity activity, Info info,
                                          ProgressCallback progress, DownloadCallback cb) {
        final Context app = activity.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            File file = null;
            String error = null;
            try {
                final int[] lastPct = {-100};
                byte[] data = fetch(info.apkUrl, 100 * 1024 * 1024, new ProgressCallback() {
                    @Override
                    public void onProgress(int percent) {
                        if (progress == null || percent == lastPct[0]) return;
                        lastPct[0] = percent;
                        main.post(() -> progress.onProgress(percent));
                    }
                });
                if (!sha256Hex(data).equalsIgnoreCase(info.sha256)) {
                    throw new Exception("APK 哈希校验失败");
                }
                File dir = new File(app.getFilesDir(), "update");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建更新目录");
                File dst = new File(dir, "Burrow-" + info.versionName + ".apk");
                try (FileOutputStream out = new FileOutputStream(dst)) {
                    out.write(data);
                }
                file = dst;
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final File ff = file;
            final String fe = error;
            main.post(() -> {
                String finalError = fe;
                if (ff != null && finalError == null) finalError = install(activity, ff);
                cb.done(ff, finalError);
            });
        }, "burrow-update-download").start();
    }

    private static String install(Activity activity, File apk) {
        try {
            if (Build.VERSION.SDK_INT >= 26
                    && !activity.getPackageManager().canRequestPackageInstalls()) {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                i.setData(Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(i);
                return "请先允许 Burrow 安装未知应用，返回后再点“下载并安装”";
            }
            Uri uri = ApkProvider.uriFor(activity, apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            return null;
        } catch (Throwable e) {
            return "无法打开安装器: " + e.getMessage();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    /** 应用进程存活期间每 6 小时检查一次更新，发现新版本发系统通知。 */
    public static synchronized void startPeriodic(Context context) {
        final Context app = context.getApplicationContext();
        if (scheduled) return;
        scheduled = true;
        scheduler = new Handler(Looper.getMainLooper());
        scheduler.postDelayed(new Runnable() {
            @Override
            public void run() {
                autoCheck(app);
                scheduler.postDelayed(this, CHECK_INTERVAL_MS);
            }
        }, 45_000L);
    }

    private static void autoCheck(Context app) {
        long now = System.currentTimeMillis();
        if (now - Prefs.updateLastCheck(app) < CHECK_INTERVAL_MS) return;
        Prefs.setUpdateLastCheck(app, now);
        check(app, (info, hasUpdate, error) -> {
            if (!hasUpdate || info == null) return;
            pendingUpdate = info;
            if (info.versionCode > Prefs.updateNotifiedCode(app)) {
                notifyUpdate(app, info);
            }
            PromptListener l = promptListener;
            if (l != null) {
                l.onUpdateAvailable(info);
            }
        });
    }

    private static void notifyUpdate(Context app, Info info) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && app.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) return;
            NotificationManager nm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.areNotificationsEnabled()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Burrow 更新", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("新版本更新通知");
                nm.createNotificationChannel(ch);
            }
            Intent intent = new Intent(app, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra(EXTRA_OPEN_UPDATE, true);
            PendingIntent pi = PendingIntent.getActivity(app, 0xB0110, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = new Notification.Builder(app, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Burrow " + info.versionName + " 可用")
                    .setContentText("点击查看并更新")
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(0xB0110, b.build());
            Prefs.setUpdateNotifiedCode(app, info.versionCode);
        } catch (Throwable ignored) {}
    }
}
