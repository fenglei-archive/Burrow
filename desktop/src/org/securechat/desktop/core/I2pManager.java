package org.securechat.desktop.core;

import java.io.File;
import java.io.FileOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Starts a bundled or external i2pd router and exposes its local SAM bridge. */
public final class I2pManager {
    private final File dataDir;
    private final File i2pData;
    private final File logFile;
    private volatile Process process;
    private volatile boolean stopping;
    private volatile String detail = "";

    public I2pManager(File dataDir) {
        this.dataDir = dataDir;
        this.i2pData = new File(dataDir, "i2pd");
        this.logFile = new File(i2pData, "i2pd.log");
    }

    public String detail() { return detail == null ? "" : detail; }

    public static boolean samPortOpen(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 800);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Starts i2pd if SAM is not already provided externally. */
    public synchronized void start(String executable, String samHost, int samPort) throws Exception {
        if (samPortOpen(samHost, samPort)) {
            detail = "使用已有 I2P SAM";
            return;
        }
        if (!i2pData.exists() && !i2pData.mkdirs()) {
            throw new Exception("无法创建 I2P 数据目录: " + i2pData);
        }
        File exe = resolveExecutable(executable);
        if (exe == null) {
            throw new Exception("找不到 i2pd 可执行文件；请安装 i2pd 或在设置中填写路径");
        }
        File base = exe.getParentFile();
        copyCerts(base);
        writeConfig(samPort);
        try { Files.deleteIfExists(logFile.toPath()); } catch (Exception ignored) {}

        List<String> args = new ArrayList<>();
        args.add(exe.getAbsolutePath());
        args.add("--datadir=" + i2pData.getAbsolutePath());
        args.add("--conf=" + new File(i2pData, "i2pd.conf").getAbsolutePath());
        args.add("--tunconf=" + new File(i2pData, "tunnels.conf").getAbsolutePath());
        args.add("--certsdir=" + new File(i2pData, "certificates").getAbsolutePath());
        args.add("--sam.enabled=true");
        args.add("--sam.address=" + (samHost == null ? "127.0.0.1" : samHost));
        args.add("--sam.port=" + samPort);
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
        if (base != null && base.isDirectory()) pb.directory(base);
        stopping = false;
        detail = "正在启动 I2P 路由…";
        Process p = pb.start();
        process = p;
        long deadline = System.currentTimeMillis() + 120_000L;
        while (System.currentTimeMillis() < deadline && !stopping) {
            if (samPortOpen(samHost, samPort)) {
                detail = "I2P SAM 已就绪";
                return;
            }
            if (!p.isAlive()) {
                throw new Exception("i2pd 进程已退出（退出码 " + p.exitValue() + "）");
            }
            try { Thread.sleep(400); } catch (InterruptedException e) { break; }
        }
        throw new Exception(stopping ? "I2P 启动已取消" : "等待 I2P SAM 超时");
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
        detail = "";
    }

    private File resolveExecutable(String configured) {
        String c = configured == null ? "" : configured.trim();
        if (!c.isEmpty()) {
            File f = new File(c);
            if (f.isFile()) return f;
        }
        String exeName = isWindows() ? "i2pd.exe" : "i2pd";
        List<File> bases = new ArrayList<>();
        try {
            File loc = new File(I2pManager.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File base = loc.isFile() ? loc.getParentFile() : loc;
            bases.add(base);
            if (base.getParentFile() != null) bases.add(base.getParentFile());
        } catch (Exception ignored) {}
        bases.add(new File(".").getAbsoluteFile());
        for (File base : bases) {
            File f = new File(new File(base, "i2p"), exeName);
            if (f.isFile()) return f;
        }
        return null;
    }

    private void copyCerts(File base) {
        try {
            File certs = new File(base, "certificates");
            if (!certs.isDirectory()) certs = new File(new File(base, "contrib"), "certificates");
            if (!certs.isDirectory()) return;
            File dst = new File(i2pData, "certificates");
            copyTree(certs, dst);
        } catch (Exception ignored) {}
    }

    private static void copyTree(File from, File to) throws Exception {
        if (from.isDirectory()) {
            if (!to.exists() && !to.mkdirs()) return;
            File[] children = from.listFiles();
            if (children == null) return;
            for (File c : children) copyTree(c, new File(to, c.getName()));
        } else if (from.isFile()) {
            File parent = to.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try { Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            catch (Exception ignored) {}
        }
    }

    private void writeConfig(int samPort) throws Exception {
        String cfg = "## Burrow desktop i2pd\n"
                + "loglevel = warn\n"
                + "ipv4 = true\n"
                + "ipv6 = false\n"
                + "ssu = false\n"
                + "bandwidth = L\n"
                + "[ntcp2]\nenabled = true\n"
                + "[ssu2]\nenabled = true\n"
                + "[http]\nenabled = false\n"
                + "[httpproxy]\nenabled = false\n"
                + "[socksproxy]\nenabled = false\n"
                + "[sam]\nenabled = true\naddress = 127.0.0.1\nport = " + samPort + "\n"
                + "[precomputation]\nelgamal = false\n"
                + "[upnp]\nenabled = false\n"
                + "[reseed]\nverify = true\n"
                + "[limits]\ntransittunnels = 50\n"
                + "[persist]\nprofiles = false\n";
        try (FileOutputStream out = new FileOutputStream(new File(i2pData, "i2pd.conf"))) {
            out.write(cfg.getBytes(StandardCharsets.UTF_8));
        }
        File tunnels = new File(i2pData, "tunnels.conf");
        if (!tunnels.exists()) {
            try (FileOutputStream out = new FileOutputStream(tunnels)) {
                out.write("# no client tunnels; SAM streams are used directly\n".getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
