package org.securechat.desktop.ui;

import org.securechat.desktop.core.BurrowCore;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;

/** Entry point for burrowin desktop. */
public final class BurrowApp {
    private static FileChannel lockChannel;
    private static FileLock instanceLock;

    public static void main(String[] args) {
        if (args != null) {
            for (String a : args) {
                if ("--version".equals(a) || "-version".equals(a)) {
                    System.out.println("burrowin " + BurrowCore.VERSION);
                    return;
                }
                if ("--help".equals(a) || "-h".equals(a)) {
                    System.out.println("burrowin " + BurrowCore.VERSION + " - 端到端加密桌面聊天\n"
                            + "用法: java -jar burrowin.jar\n"
                            + "数据目录可用环境变量 BURROWIN_HOME 或 -Dburrowin.home=路径 覆盖。");
                    return;
                }
            }
        }
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("burrowin 需要带图形界面的桌面环境（Windows 10/11 或带 X11 的 Linux）。");
            System.exit(2);
        }

        File dataDir = resolveDataDir();
        if (!dataDir.exists() && !dataDir.mkdirs()) {
            System.err.println("无法创建 burrowin 数据目录: " + dataDir);
            System.exit(1);
        }

        Theme.install(false);
        // Take the single-instance lock before touching identity/prekeys, otherwise a second
        // copy could race with the running instance while loading/saving prekeys.json.
        if (!acquireSingleInstance(dataDir)) {
            JOptionPane.showMessageDialog(null,
                    "burrowin 已经在一个窗口中运行。\n请从系统托盘或任务栏切换到已打开的窗口。",
                    "burrowin", JOptionPane.INFORMATION_MESSAGE);
            System.exit(0);
            return;
        }

        final BurrowCore core;
        try {
            core = new BurrowCore(dataDir, true, 0, 0, 0, "");
        } catch (Throwable t) {
            Theme.install(false);
            JOptionPane.showMessageDialog(null, "burrowin 无法初始化本机身份:\n" + t.getMessage(),
                    "burrowin", JOptionPane.ERROR_MESSAGE);
            System.exit(1);
            return;
        }
        Theme.install("dark".equals(core.getSettings().theme));

        try {
            SwingUtilities.invokeAndWait(() -> {
                MainFrame mf = new MainFrame(core);
                mf.show();
            });
        } catch (Throwable t) {
            JOptionPane.showMessageDialog(null, "burrowin 界面启动失败:\n" + t, "burrowin", JOptionPane.ERROR_MESSAGE);
            System.exit(1);
        }
        core.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { core.shutdown(); } catch (Throwable ignored) {}
            releaseSingleInstance();
        }, "burrowin-shutdown"));
    }

    private static boolean acquireSingleInstance(File dataDir) {
        try {
            File lockFile = new File(dataDir, ".burrowin.lock");
            lockChannel = new RandomAccessFile(lockFile, "rw").getChannel();
            instanceLock = lockChannel.tryLock();
            return instanceLock != null;
        } catch (Throwable t) {
            // If locking is unavailable (unusual filesystems), let the app start.
            return true;
        }
    }

    private static void releaseSingleInstance() {
        try { if (instanceLock != null) instanceLock.release(); } catch (Throwable ignored) {}
        try { if (lockChannel != null) lockChannel.close(); } catch (Throwable ignored) {}
    }

    /** Per-user writable data directory.  Never stores keys inside the installation folder. */
    public static File resolveDataDir() {
        String override = System.getProperty("burrowin.home");
        if (override == null || override.trim().isEmpty()) override = System.getenv("BURROWIN_HOME");
        if (override != null && !override.trim().isEmpty()) return new File(override.trim());
        String os = System.getProperty("os.name", "").toLowerCase();
        String home = System.getProperty("user.home", ".");
        if (os.contains("win")) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.trim().isEmpty()) {
                return new File(appData, "burrowin");
            }
            return new File(home, "burrowin");
        }
        if (os.contains("mac")) {
            return new File(home, "Library/Application Support/burrowin");
        }
        String xdg = System.getenv("XDG_DATA_HOME");
        if (xdg != null && !xdg.trim().isEmpty()) return new File(xdg, "burrowin");
        return new File(home, ".local/share/burrowin");
    }
}
