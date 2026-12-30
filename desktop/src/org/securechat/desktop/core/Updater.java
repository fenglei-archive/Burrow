package org.securechat.desktop.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Windows release updater. Finds the newest burrowin-v* release and applies its self-contained zip. */
public final class Updater {
    public static final String API = "https://api.github.com/repos/fenglei-archive/Burrow/releases?per_page=100";
    public enum State { OK, UPDATE, ERROR }

    public interface Callback { void done(State state, Info info, String error); }
    public interface Progress { void onProgress(int percent); }

    public static final class Info {
        public final String version;
        public final String tag;
        public final String zipUrl;
        public final String sumsUrl;
        public final String notes;
        Info(String version, String tag, String zipUrl, String sumsUrl, String notes) {
            this.version = version; this.tag = tag; this.zipUrl = zipUrl;
            this.sumsUrl = sumsUrl; this.notes = notes == null ? "" : notes;
        }
    }

    private static volatile int torSocksPort = -1;

    /** BurrowCore 在 Tor 就绪后写入本地 SOCKS 端口；更新检查与 zip 下载优先走 Tor。 */
    public static void setTorSocksPort(int port) {
        torSocksPort = port > 0 ? port : -1;
    }

    private Updater() {}

    public static boolean newer(String candidate, String current) {
        int[] a = parts(candidate), b = parts(current);
        for (int i = 0; i < 3; i++) if (a[i] != b[i]) return a[i] > b[i];
        return false;
    }

    private static int[] parts(String v) {
        int[] out = new int[3];
        if (v == null) return out;
        String s = v.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("v")) s = s.substring(1);
        String[] p = s.split("[^0-9]+");
        for (int i = 0; i < out.length && i < p.length; i++) {
            try { out[i] = Integer.parseInt(p[i]); } catch (Exception ignored) {}
        }
        return out;
    }

    public static void checkAsync(Callback cb) {
        new Thread(() -> {
            try {
                Info info = findLatest();
                if (info == null) cb.done(State.ERROR, null, "没有找到 Windows 发行包");
                else if (newer(info.version, BurrowCore.VERSION)) cb.done(State.UPDATE, info, null);
                else cb.done(State.OK, info, null);
            } catch (Throwable e) {
                cb.done(State.ERROR, null, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }, "burrowin-update-check").start();
    }

    public static Info findLatest() throws Exception {
        JSONArray arr = new JSONArray(new String(fetch(API, 2 * 1024 * 1024), StandardCharsets.UTF_8));
        Info best = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject rel = arr.optJSONObject(i);
            if (rel == null || rel.optBoolean("prerelease", false)) continue;
            String tag = rel.optString("tag_name", "");
            if (!tag.startsWith("burrowin-v")) continue;
            String version = tag.substring("burrowin-v".length());
            JSONObject zip = null, sums = null;
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) {
                for (int j = 0; j < assets.length(); j++) {
                    JSONObject a = assets.optJSONObject(j);
                    if (a == null) continue;
                    String n = a.optString("name", "");
                    if (n.equals("burrowin-v" + version + "-win64.zip")) zip = a;
                    if (n.startsWith("SHA256SUMS-") && n.endsWith(".txt")) sums = a;
                }
            }
            if (zip == null) continue;
            if (best == null || newer(version, best.version)) {
                best = new Info(version, tag, zip.optString("browser_download_url", ""),
                        sums == null ? "" : sums.optString("browser_download_url", ""),
                        rel.optString("body", ""));
            }
        }
        return best;
    }

    /** Downloads, verifies and extracts the zip; returns the extracted top-level app directory. */
    public static File downloadAndExtract(Info info, File dataDir, Progress progress) throws Exception {
        File base = new File(dataDir, "updates/" + info.version);
        File zip = new File(base, "burrowin-v" + info.version + "-win64.zip");
        File sums = new File(base, "SHA256SUMS-" + info.version + ".txt");
        if (!base.exists() && !base.mkdirs()) throw new Exception("无法创建更新目录");
        if (!sums.isFile()) {
            if (info.sumsUrl == null || info.sumsUrl.isEmpty()) throw new Exception("发行包缺少校验文件");
            Files.write(sums.toPath(), fetch(info.sumsUrl, 256 * 1024));
        }
        if (!zip.isFile()) {
            byte[] data = fetch(info.zipUrl, 140 * 1024 * 1024, progress);
            Files.write(zip.toPath(), data);
        }
        String want = checksumFor(sums, zip.getName());
        String got = sha256(zip);
        if (want.isEmpty() || !want.equalsIgnoreCase(got)) {
            throw new Exception("更新包 SHA-256 校验失败");
        }
        File extract = new File(base, "extract");
        deleteTree(extract);
        if (!extract.mkdirs()) throw new Exception("无法创建解压目录");
        unzip(zip, extract);
        File[] children = extract.listFiles();
        if (children == null) throw new Exception("更新包为空");
        for (File c : children) if (c.isDirectory()) return c;
        return extract;
    }

    /** Starts a detached batch script that replaces the current install after this process exits. */
    public static void launchApply(File newRoot, File dataDir) throws Exception {
        File jar = new File(BurrowCore.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        File install = jar.isFile() ? jar.getParentFile() : jar;
        File script = new File(dataDir, "updates/apply-" + System.currentTimeMillis() + ".cmd");
        if (script.getParentFile() != null) script.getParentFile().mkdirs();
        String nl = "\r\n";
        File exe = new File(install, "burrowin.exe");
        String launch = exe.isFile() ? exe.getAbsolutePath()
                : new File(install, "burrowin.bat").getAbsolutePath();
        String cmd = "@echo off" + nl
                + "ping 127.0.0.1 -n 3 >nul" + nl
                + "xcopy /E /I /Y \"" + newRoot.getAbsolutePath() + "\\*\" \""
                + install.getAbsolutePath() + "\\\" >nul" + nl
                + "start \"\" \"" + launch + "\"" + nl;
        Files.write(script.toPath(), cmd.getBytes(StandardCharsets.UTF_8));
        final Process[] proc = new Process[1];
        new Thread(() -> {
            try { proc[0] = new ProcessBuilder("cmd", "/c", script.getAbsolutePath()).start(); }
            catch (Exception ignored) {}
        }, "burrowin-update-apply").start();
        Thread.sleep(800L);
        System.exit(0);
    }

    private static byte[] fetch(String url, int maxBytes) throws Exception {
        return fetch(url, maxBytes, null);
    }

    private static byte[] fetch(String url, int maxBytes, Progress progress) throws Exception {
        int port = torSocksPort;
        if (port > 0) {
            try {
                return fetchWithProxy(url, maxBytes, progress, port);
            } catch (Throwable torErr) {
                try {
                    return fetchWithProxy(url, maxBytes, progress, -1);
                } catch (Throwable directErr) {
                    throw new Exception("更新源连接失败：Tor " + errText(torErr)
                            + "；直连 " + errText(directErr));
                }
            }
        }
        return fetchWithProxy(url, maxBytes, progress, -1);
    }

    private static String errText(Throwable e) {
        String m = e == null ? "" : e.getMessage();
        return m == null || m.isEmpty() ? String.valueOf(e) : m;
    }

    private static byte[] fetchWithProxy(String url, int maxBytes, Progress progress,
                                         int socksPort) throws Exception {
        URL current = new URL(url);
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c;
            if (socksPort > 0) {
                Proxy proxy = new Proxy(Proxy.Type.SOCKS,
                        new InetSocketAddress("127.0.0.1", socksPort));
                c = (HttpURLConnection) current.openConnection(proxy);
            } else {
                c = (HttpURLConnection) current.openConnection();
            }
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", "burrowin-updater");
            c.setRequestProperty("Accept", "application/vnd.github+json");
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
            if (len > maxBytes) { c.disconnect(); throw new Exception("文件过大"); }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = new BufferedInputStream(c.getInputStream())) {
                byte[] buf = new byte[16384];
                int n, total = 0, last = -100;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > maxBytes) throw new Exception("文件过大");
                    out.write(buf, 0, n);
                    if (progress != null) {
                        int pct = len > 0 ? Math.min(100, (int) (total * 100L / len)) : -1;
                        if (pct != last) { last = pct; progress.onProgress(pct); }
                    }
                }
            } finally { c.disconnect(); }
            return out.toByteArray();
        }
        throw new Exception("重定向过多");
    }

    private static String checksumFor(File sums, String name) throws Exception {
        for (String line : Files.readAllLines(sums.toPath(), StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (t.endsWith(" " + name) || t.endsWith("*" + name)) {
                String h = t.substring(0, Math.min(64, t.length())).trim();
                if (h.matches("[0-9a-fA-F]{64}")) return h;
            }
        }
        return "";
    }

    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    private static void unzip(File zip, File dest) throws Exception {
        String root = dest.getCanonicalPath() + File.separator;
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            byte[] buf = new byte[16384];
            while ((e = in.getNextEntry()) != null) {
                File out = new File(dest, e.getName());
                String p = out.getCanonicalPath();
                if (!p.equals(dest.getCanonicalPath()) && !p.startsWith(root)) {
                    throw new Exception("更新包含非法路径");
                }
                if (e.isDirectory()) {
                    if (!out.exists() && !out.mkdirs()) throw new Exception("无法创建解压目录");
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) throw new Exception("无法创建解压目录");
                    try (OutputStream os = new FileOutputStream(out)) {
                        int n;
                        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    }
                }
                in.closeEntry();
            }
        }
    }

    public static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        try { f.delete(); } catch (Exception ignored) {}
    }
}
