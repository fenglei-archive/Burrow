package org.securechat.desktop.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs an external tor process with a generated torrc.  The desktop app never
 * embeds Tor: on Windows the user points us at tor.exe (Tor Browser / Expert
 * Bundle), on Linux "tor" from PATH is enough.
 */
public final class TorManager {
    public enum State { STOPPED, STARTING, BOOTSTRAPPING, READY, ERROR }

    public interface Listener {
        void onTorState(State state, int percent, String onion, String detail);
    }

    private static final Pattern BOOTSTRAP = Pattern.compile("Bootstrapped (\\d+)%");

    private final File torDir;
    private final File dataDir;
    private final File logFile;
    private final File stdoutFile;
    private final Listener listener;

    private volatile State state = State.STOPPED;
    private volatile int percent;
    private volatile String onion = "";
    private volatile String detail = "";
    private volatile int socksPort;
    private volatile Process process;
    private volatile boolean stopping;
    private Thread watchThread;

    public TorManager(File dataDir, Listener listener) {
        this.dataDir = dataDir;
        this.torDir = new File(dataDir, "tor");
        this.logFile = new File(torDir, "tor.log");
        this.stdoutFile = new File(torDir, "tor-stdout.log");
        this.listener = listener;
    }

    public State state() { return state; }
    public int percent() { return percent; }
    public String onion() { return onion; }
    public String detail() { return detail == null ? "" : detail; }
    public int socksPort() { return socksPort; }
    public File torDir() { return torDir; }
    public File logFile() { return logFile; }

    private void set(State st, int pct, String on, String why) {
        state = st;
        percent = pct;
        if (on != null) onion = on;
        detail = why == null ? "" : why;
        if (listener != null) listener.onTorState(st, pct, onion, detail);
    }

    public static int freePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    public synchronized void stop() {
        stopping = true;
        Process p = process;
        process = null;
        if (p != null) {
            try { p.destroy(); } catch (Exception ignored) {}
            try {
                if (!p.waitFor(3, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    p.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }
        if (watchThread != null) watchThread.interrupt();
        watchThread = null;
        set(State.STOPPED, 0, "", "");
        stopping = false;
    }

    /** Starts tor in the background.  groupLocalPort <= 0 disables the 9000 hidden service port. */
    public synchronized void start(final String executable, final int groupLocalPort,
                                   final int inboxLocalPort, final String extraTorrc) {
        stop();
        try {
            if (!torDir.exists() && !torDir.mkdirs()) throw new Exception("无法创建 Tor 目录: " + torDir);
            File hsDir = new File(torDir, "hs");
            if (!hsDir.exists() && !hsDir.mkdirs()) throw new Exception("无法创建隐藏服务目录: " + hsDir);
            chmod700(hsDir);
            chmod700(torDir);
            // A stale log would immediately look like "Bootstrapped 100%" from a previous run.
            try { Files.deleteIfExists(logFile.toPath()); } catch (Exception ignored) {}
            try { Files.deleteIfExists(stdoutFile.toPath()); } catch (Exception ignored) {}

            socksPort = freePort();
            // Tor's "Log notice file" treats the rest of the line as a path and does not
            // strip quotes.  Windows profile paths often contain spaces, so use relative
            // paths and run tor with torDir as its working directory.  This also keeps
            // the generated torrc free of platform-specific path escaping.
            String exeForGeo = executable == null ? "" : executable.trim();
            boolean geoOk = false;
            try {
                File geoip = findGeoip(exeForGeo, false);
                File geoip6 = findGeoip(exeForGeo, true);
                if (geoip != null && geoip6 != null) {
                    File dst4 = new File(torDir, "geoip");
                    File dst6 = new File(torDir, "geoip6");
                    if (!(dst4.getCanonicalFile().equals(geoip.getCanonicalFile()))) {
                        Files.copy(geoip.toPath(), dst4.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (!(dst6.getCanonicalFile().equals(geoip6.getCanonicalFile()))) {
                        Files.copy(geoip6.toPath(), dst6.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    geoOk = true;
                }
            } catch (Exception ignored) {}

            StringBuilder sb = new StringBuilder();
            sb.append("Log notice file tor.log\n");
            sb.append("SocksPort 127.0.0.1:").append(socksPort).append('\n');
            sb.append("DataDirectory data\n");
            sb.append("HiddenServiceDir hs\n");
            if (groupLocalPort > 0) {
                sb.append("HiddenServicePort 9000 127.0.0.1:").append(groupLocalPort).append('\n');
            }
            sb.append("HiddenServicePort 9001 127.0.0.1:").append(inboxLocalPort).append('\n');
            sb.append("ClientOnly 0\n");
            if (geoOk) {
                sb.append("GeoIPFile geoip\n");
                sb.append("GeoIPv6File geoip6\n");
            }
            if (extraTorrc != null && !extraTorrc.trim().isEmpty()) {
                sb.append('\n').append(extraTorrc.trim()).append('\n');
            }
            File torrc = new File(torDir, "torrc");
            try (FileOutputStream out = new FileOutputStream(torrc)) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }

            String exe = executable == null ? "" : executable.trim();
            if (exe.isEmpty()) exe = isWindows() ? "tor.exe" : "tor";
            ProcessBuilder pb = new ProcessBuilder(exe, "-f", torrc.getAbsolutePath());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(stdoutFile));
            // tor.log, data/, hs/ and geoip are all relative to this directory.
            pb.directory(torDir);
            stopping = false;
            set(State.STARTING, 0, "", "正在启动 Tor…");
            final Process p;
            try {
                p = pb.start();
            } catch (Exception e) {
                set(State.ERROR, 0, "", "找不到或无法启动 Tor 可执行文件: " + exe
                        + "。请在设置里填写 tor 或 tor.exe 的完整路径。");
                return;
            }
            process = p;
            watchThread = new Thread(() -> watch(p, hsDir), "burrow-tor-watch");
            watchThread.setDaemon(true);
            watchThread.start();
        } catch (Exception e) {
            set(State.ERROR, 0, "", "Tor 启动失败: " + safe(e));
        }
    }

    private void watch(Process p, File hsDir) {
        long started = System.currentTimeMillis();
        int lastPct = -1;
        try {
            while (!stopping && p.isAlive()) {
                int pct = readBootstrapPercent();
                if (pct >= 0) lastPct = pct;
                File hf = new File(hsDir, "hostname");
                String on = "";
                if (hf.exists()) {
                    try {
                        String s = new String(Files.readAllBytes(hf.toPath()), StandardCharsets.UTF_8).trim();
                        if (Invites.validOnion(s)) on = s;
                    } catch (Exception ignored) {}
                }
                if (on.isEmpty() && hf.exists()) on = onion; // Tor is rewriting the file
                if (pct >= 100 && !on.isEmpty()) {
                    set(State.READY, 100, on, "");
                    // Keep watching until the process exits so we can report failures.
                    while (!stopping && p.isAlive()) Thread.sleep(1000);
                    break;
                } else if (pct >= 0) {
                    set(State.BOOTSTRAPPING, Math.max(0, pct), on.isEmpty() ? null : on,
                            pct == 0 ? "正在连接 Tor 网络…" : "正在建立 Tor 电路 " + pct + "%");
                } else {
                    set(State.STARTING, 0, onion.isEmpty() ? null : on, "正在启动 Tor…");
                }
                if (System.currentTimeMillis() - started > 10 * 60_000L) {
                    set(State.ERROR, Math.max(lastPct, 0), null, "Tor 引导超时，请检查网络或在设置中配置桥接。");
                    stop();
                    return;
                }
                Thread.sleep(350);
            }
            if (!stopping && !p.isAlive()) {
                String tail = tail(stdoutFile, 500);
                if (tail.isEmpty()) tail = tail(logFile, 500);
                set(State.ERROR, Math.max(lastPct, 0), null,
                        "Tor 进程已退出（退出码 " + p.exitValue() + "）" + (tail.isEmpty() ? "" : "：" + tail));
            }
        } catch (InterruptedException e) {
            // stop() requested
        } catch (Exception e) {
            if (!stopping) set(State.ERROR, Math.max(lastPct, 0), null, "读取 Tor 状态失败: " + safe(e));
        }
    }

    private int readBootstrapPercent() {
        int best = -1;
        for (File f : new File[]{logFile, stdoutFile}) {
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Matcher m = BOOTSTRAP.matcher(line);
                    if (m.find()) {
                        int v = Integer.parseInt(m.group(1));
                        if (v > best) best = v;
                    }
                }
            } catch (Exception ignored) {}
        }
        return best;
    }

    public String tail(int bytes) {
        String a = tail(stdoutFile, bytes);
        if (!a.isEmpty()) return a;
        return tail(logFile, bytes);
    }

    public static String tail(File f, int bytes) {
        if (f == null || !f.exists()) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - bytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8).replace('\r', ' ').replace('\n', ' ').trim();
            while (s.contains("  ")) s = s.replace("  ", " ");
            return s.length() > bytes ? s.substring(s.length() - bytes) : s;
        } catch (Exception e) {
            return "";
        }
    }

    private static void chmod700(File dir) {
        try {
            Files.setPosixFilePermissions(dir.toPath(),
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignored) {
            // Windows and non-POSIX filesystems: nothing to do.
        }
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static File findGeoip(String exe, boolean v6) {
        String name = v6 ? "geoip6" : "geoip";
        List<File> candidates = new ArrayList<>();
        if (exe != null && !exe.trim().isEmpty()) {
            try {
                File exeFile = new File(exe.trim());
                if (exeFile.isFile()) {
                    File base = exeFile.getAbsoluteFile().getParentFile();
                    candidates.add(new File(base, "data/" + name));
                    candidates.add(new File(base, name));
                    if (base.getParentFile() != null) candidates.add(new File(base.getParentFile(), "data/" + name));
                }
            } catch (Exception ignored) {}
        }
        if (!isWindows()) {
            candidates.add(new File("/usr/share/tor/" + name));
            candidates.add(new File("/usr/share/tor/" + (v6 ? "geoip6" : "geoip")));
        }
        for (File f : candidates) if (f != null && f.isFile()) return f;
        return null;
    }

    private static File firstExisting(File... files) {
        for (File f : files) if (f != null && f.isFile()) return f;
        return null;
    }

    public static String safe(Throwable t) {
        String m = t.getMessage();
        return m == null || m.trim().isEmpty() ? t.getClass().getSimpleName() : m;
    }
}
