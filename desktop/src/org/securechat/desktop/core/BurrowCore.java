package org.securechat.desktop.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.securechat.desktop.core.Models.Contact;
import org.securechat.desktop.core.Models.Conversation;
import org.securechat.desktop.core.Models.GroupMember;
import org.securechat.desktop.core.Models.GroupState;
import org.securechat.desktop.core.Models.Message;
import org.securechat.desktop.core.Models.OutboxEntry;
import org.securechat.desktop.core.Models.Settings;
import org.securechat.desktop.crypto.DuplicateMessageException;
import org.securechat.desktop.crypto.Identity;
import org.securechat.desktop.crypto.PreKeyStore;
import org.securechat.desktop.crypto.Primitives;
import org.securechat.desktop.crypto.ProfileStore;
import org.securechat.desktop.crypto.Session;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Desktop Burrow node.  Wire-compatible with Burrow Android 11.2.0's
 * GroupController: 9000 group service, 9001 private inbox, Tor/I2P dual
 * transport, same crypto kernel and inner JSON schema.
 */
public final class BurrowCore {
    public static final String VERSION = "0.2.4";
    public static final String ROLE_JOIN = "join";
    public static final String ROLE_HOST = "host";
    public static final int GROUP_PORT = 9000;
    public static final int INBOX_PORT = 9001;
    private static final int MAX_DM = 1000;
    private static final int MAX_GROUP = 600;
    private static final int DM_CONNECT_TIMEOUT_MS = 15000;
    private static final int DM_LINK_IDLE_SECONDS = 300;

    public interface Listener { void onChanged(); }

    private final File dir;
    private final boolean useTor;
    private final int socksPortOverride;
    private final String onionOverride;
    private final TorManager tor;
    private final I2pManager i2pManager;
    private volatile Listener listener;

    private final Object lock = new Object();
    private Identity identity;
    private String myFpr = "";
    private PreKeyStore store;
    private Settings settings = new Settings();
    private volatile String selfOnion = "";
    private volatile String nodeError = "";
    private volatile boolean nodeStarted;
    private volatile boolean stopRequested;
    private volatile boolean torReady;
    private volatile boolean i2pReady;
    private volatile I2pSam i2pSam;
    private volatile String selfI2p = "";
    private volatile String i2pDetail = "";
    private Thread i2pAcceptThread;
    private volatile TorManager.State torState = TorManager.State.STOPPED;
    private volatile int torPercent;
    private volatile String torDetail = "";
    private volatile int socksPortRuntime;

    private ServerSocket inboxServer;
    private ServerSocket groupServer;
    private int localInboxPort;
    private int localGroupPort;
    private Thread inboxThread;
    private Thread groupThread;
    private Thread outboxThread;

    private final LinkedHashMap<String, Contact> contacts = new LinkedHashMap<>();
    private final LinkedHashMap<String, List<Message>> dmMessages = new LinkedHashMap<>();
    private final LinkedHashSet<String> seenDmIds = new LinkedHashSet<>();
    private final List<OutboxEntry> outbox = new ArrayList<>();
    private final Set<String> inFlight = new HashSet<>();
    private final Map<String, DmLink> dmLinks = new LinkedHashMap<>();
    private final Set<String> outboxWorkers = new HashSet<>();
    private final Set<Socket> liveInboxSockets = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object outboxWake = new Object();
    private volatile String lastDmError = "";
    private volatile String activeKey = "";

    private final GroupState group = new GroupState();
    private long joinGen;
    private volatile Thread joinThread;
    private volatile Socket joinSocket;
    private volatile Session joinSession;
    private volatile BufferedWriter joinWriter;
    private volatile boolean joinConnected;
    private volatile String groupStatus = "idle"; // idle / connecting / connected / reconnecting
    private volatile String groupError = "";
    private final Object joinCryptoLock = new Object();
    private final Object joinWriteLock = new Object();
    private final LinkedHashMap<String, HostPeer> hostPeers = new LinkedHashMap<>();
    private final LinkedHashMap<String, Boolean> seenGroupIds = new LinkedHashMap<>();

    public BurrowCore(File dataDir, boolean useTor, int socksPort, int inboxPort, int groupPort,
                      String testOnion) {
        this.dir = dataDir;
        this.useTor = useTor;
        this.socksPortOverride = socksPort;
        this.onionOverride = testOnion == null ? "" : testOnion;
        this.localInboxPort = inboxPort;
        this.localGroupPort = groupPort;
        if (!dir.exists()) dir.mkdirs();
        try {
            Files.setPosixFilePermissions(dir.toPath(),
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignored) {}
        this.tor = useTor ? new TorManager(dir, this::onTorState) : null;
        this.i2pManager = new I2pManager(dir);
        this.settings = loadSettings();
        try {
            this.identity = ProfileStore.loadOrCreateIdentity(dir);
            this.myFpr = Primitives.fingerprint(identity.edPub);
            this.store = ProfileStore.loadOrCreatePreKeys(dir, identity);
        } catch (Exception e) {
            throw new IllegalStateException("无法加载或创建本机身份: " + TorManager.safe(e), e);
        }
        loadContactsLocked();
        loadDmStateLocked();
        // dm_local.json written by Android may mention peers that are not in private_contacts.json.
        for (Map.Entry<String, List<Message>> e : dmMessages.entrySet()) {
            if (!contacts.containsKey(e.getKey())) {
                Contact c = new Contact();
                c.id = e.getKey();
                c.name = "联系人-" + Invites.shortId(e.getKey());
                for (Message m : e.getValue()) {
                    if (!"sys".equals(m.dir) && m.from != null && !m.from.isEmpty()) { c.name = m.from; break; }
                }
                contacts.put(c.id, c);
            }
        }
        loadGroupStateLocked();
    }

    public void setListener(Listener l) { this.listener = l; }

    private void changed() {
        Listener l = listener;
        if (l != null) {
            try { l.onChanged(); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------ lifecycle

    public void start() {
        synchronized (lock) {
            if (nodeStarted) return;
            nodeStarted = true;
            stopRequested = false;
            nodeError = "";
        }
        try {
            inboxServer = new ServerSocket();
            inboxServer.setReuseAddress(true);
            try {
                inboxServer.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),
                        localInboxPort > 0 ? localInboxPort : 0));
            } catch (Exception be) {
                throw new Exception("收件箱端口 " + localInboxPort + " 被占用: " + TorManager.safe(be), be);
            }
            localInboxPort = inboxServer.getLocalPort();

            groupServer = new ServerSocket();
            groupServer.setReuseAddress(true);
            try {
                groupServer.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),
                        localGroupPort > 0 ? localGroupPort : 0));
            } catch (Exception be) {
                throw new Exception("群组端口 " + localGroupPort + " 被占用: " + TorManager.safe(be), be);
            }
            localGroupPort = groupServer.getLocalPort();

            startInboxAcceptor();
            startGroupAcceptor();
            startOutboxLoop();

            if (useTor) {
                tor.start(settings.torExecutable, localGroupPort, localInboxPort, settings.extraTorrc);
                if (settings.i2pEnabled) startI2p();
            } else {
                selfOnion = onionOverride;
                torReady = true;
                socksPortRuntime = socksPortOverride;
                maybeLaunchJoinAfterReady();
            }
        } catch (Exception e) {
            nodeError = "本机节点启动失败 (群组端口 " + localGroupPort + " / 收件箱端口 "
                    + localInboxPort + "): " + TorManager.safe(e);
        }
        changed();
    }

    /** Stops listeners, joins, Tor and background retry work.  The object is not reused afterwards. */
    public void shutdown() {
        synchronized (lock) { stopRequested = true; }
        closeQuietly(joinSocket);
        synchronized (outboxWake) { outboxWake.notifyAll(); }
        List<HostPeer> peers;
        synchronized (lock) {
            peers = new ArrayList<>(hostPeers.values());
            hostPeers.clear();
        }
        for (HostPeer p : peers) p.close();
        List<DmLink> links;
        synchronized (lock) {
            links = new ArrayList<>(dmLinks.values());
            dmLinks.clear();
        }
        for (DmLink link : links) closeQuietly(link.sock);
        // Stop accepting first, then close every accepted socket.  Otherwise an
        // accept racing with clear() could keep the inbox port bound.
        closeQuietly(inboxServer);
        closeQuietly(groupServer);
        for (Socket s : new ArrayList<>(liveInboxSockets)) closeQuietly(s);
        liveInboxSockets.clear();
        if (tor != null) tor.stop();
        Updater.setTorSocksPort(-1);
        stopI2p();
        joinConnected = false;
        synchronized (outboxWake) { outboxWake.notifyAll(); }
        if (joinThread != null) joinThread.interrupt();
        if (outboxThread != null) outboxThread.interrupt();
        changed();
    }

    private void startInboxAcceptor() {
        inboxThread = new Thread(() -> {
            while (!stopRequested) {
                try {
                    Socket s = inboxServer.accept();
                    liveInboxSockets.add(s);
                    Thread t = new Thread(() -> handleInboxConnection(s), "burrow-inbox-peer");
                    t.setDaemon(true);
                    t.start();
                } catch (SocketException se) {
                    if (!stopRequested) { /* server closed during shutdown */ }
                    if (stopRequested || inboxServer.isClosed()) break;
                } catch (Exception e) {
                    if (!stopRequested) {
                        try { Thread.sleep(200); } catch (InterruptedException ie) { break; }
                    }
                }
            }
        }, "burrow-inbox");
        inboxThread.setDaemon(true);
        inboxThread.start();
    }

    private void startGroupAcceptor() {
        groupThread = new Thread(() -> {
            while (!stopRequested) {
                try {
                    Socket s = groupServer.accept();
                    String role;
                    synchronized (lock) { role = group.role; }
                    if (!ROLE_HOST.equals(role)) { closeQuietly(s); continue; }
                    Thread t = new Thread(() -> handleHostPeer(s), "burrow-host-peer");
                    t.setDaemon(true);
                    t.start();
                } catch (SocketException se) {
                    if (stopRequested || groupServer.isClosed()) break;
                } catch (Exception e) {
                    if (!stopRequested) {
                        try { Thread.sleep(200); } catch (InterruptedException ie) { break; }
                    }
                }
            }
        }, "burrow-group");
        groupThread.setDaemon(true);
        groupThread.start();
    }

    private void startOutboxLoop() {
        outboxThread = new Thread(() -> {
            while (!stopRequested) {
                Set<String> peers = new HashSet<>();
                synchronized (lock) {
                    for (OutboxEntry e : outbox) peers.add(e.peer);
                    for (String peer : peers) {
                        if (outboxWorkers.contains(peer)) continue;
                        outboxWorkers.add(peer);
                        Thread w = new Thread(() -> drainPeerOutbox(peer),
                                "burrow-dm-" + Invites.shortId(peer));
                        w.setDaemon(true);
                        w.start();
                    }
                }
                synchronized (outboxWake) {
                    if (!stopRequested) {
                        try { outboxWake.wait(1000); } catch (InterruptedException ie) { break; }
                    }
                }
            }
        }, "burrow-outbox");
        outboxThread.setDaemon(true);
        outboxThread.start();
    }

    private void drainPeerOutbox(String peer) {
        try {
            while (!stopRequested) {
                OutboxEntry entry = null;
                synchronized (lock) {
                    for (OutboxEntry e : outbox) {
                        if (peer.equals(e.peer)) { entry = e; break; }
                    }
                }
                if (entry == null) break;
                deliverEntry(entry);
                synchronized (lock) {
                    if (!outboxContainsLocked(entry.id)) continue;
                }
                try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
            }
        } finally {
            synchronized (lock) { outboxWorkers.remove(peer); }
            synchronized (outboxWake) { outboxWake.notifyAll(); }
        }
    }

    // ------------------------------------------------------------------ Tor callbacks

    private void onTorState(TorManager.State st, int percent, String onion, String detail) {
        torState = st;
        torPercent = percent;
        torDetail = detail == null ? "" : detail;
        boolean launch = false;
        if (st == TorManager.State.READY && onion != null && !onion.isEmpty()) {
            synchronized (lock) {
                selfOnion = onion;
                torReady = true;
                Updater.setTorSocksPort(tor.socksPort());
                if (ROLE_HOST.equals(group.role)) {
                    updateHostMemberLocked();
                    saveGroupStateLocked();
                }
                if (ROLE_JOIN.equals(group.role) && joinThread == null) launch = true;
            }
            if (launch) launchJoin();
        }
        changed();
    }

    /** Restarts the external tor process (for example after changing the executable in settings). */
    public void restartTor() {
        if (tor == null) return;
        torReady = false;
        Updater.setTorSocksPort(-1);
        tor.start(settings.torExecutable, localGroupPort, localInboxPort, settings.extraTorrc);
        changed();
    }

    private void maybeLaunchJoinAfterReady() {
        boolean launch = false;
        synchronized (lock) {
            if (ROLE_HOST.equals(group.role)) {
                updateHostMemberLocked();
                saveGroupStateLocked();
            }
            if (ROLE_JOIN.equals(group.role) && joinThread == null) launch = true;
        }
        if (launch) launchJoin();
    }

    // ------------------------------------------------------------------ I2P

    private void startI2p() {
        Thread t = new Thread(() -> {
            while (!stopRequested) {
                I2pSam sam = null;
                try {
                    i2pDetail = "正在启动 I2P 路由…";
                    changed();
                    i2pManager.start(settings.i2pExecutable, settings.i2pSamHost, settings.i2pSamPort);
                    sam = new I2pSam(settings.i2pSamHost, settings.i2pSamPort,
                            new File(dir, "i2p_destination.txt"));
                    sam.start();
                    i2pSam = sam;
                    selfI2p = sam.destination();
                    i2pReady = true;
                    i2pDetail = "I2P 已连接";
                    boolean hostGroup = false;
                    synchronized (lock) {
                        if (ROLE_HOST.equals(group.role)) {
                            updateHostMemberLocked();
                            saveGroupStateLocked();
                            hostGroup = true;
                        }
                    }
                    if (hostGroup) broadcastHost(buildRosterLocked().toString(), null);
                    changed();
                    while (!stopRequested && i2pSam == sam) {
                        Socket s = sam.accept();
                        Thread h = new Thread(() -> handleI2pConnection(s), "burrow-i2p-peer");
                        h.setDaemon(true);
                        h.start();
                    }
                } catch (Exception e) {
                    if (stopRequested) break;
                    i2pDetail = TorManager.safe(e);
                    i2pReady = false;
                    changed();
                } finally {
                    if (i2pSam == sam) {
                        i2pSam = null;
                        i2pReady = false;
                        selfI2p = "";
                    }
                    if (sam != null) sam.close();
                }
                if (!stopRequested) {
                    try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
                }
            }
        }, "burrow-i2p");
        t.setDaemon(true);
        i2pAcceptThread = t;
        t.start();
    }

    private void stopI2p() {
        i2pReady = false;
        I2pSam sam = i2pSam;
        i2pSam = null;
        if (sam != null) sam.close();
        if (i2pManager != null) i2pManager.stop();
        if (i2pAcceptThread != null) i2pAcceptThread.interrupt();
        i2pAcceptThread = null;
    }

    /** 重启 I2P 路由和 SAM 会话；不影响当前位置的 Tor 连接。 */
    public void restartI2p() {
        stopI2p();
        if (settings.i2pEnabled && useTor && !stopRequested) startI2p();
        changed();
    }

    public String getSelfI2p() { return selfI2p == null ? "" : selfI2p; }
    public boolean isI2pReady() { return i2pReady; }
    public String getI2pStatus() { return i2pDetail == null ? "" : i2pDetail; }
    public I2pManager getI2pManager() { return i2pManager; }

    public int socksPort() {
        return useTor ? tor.socksPort() : socksPortOverride;
    }

    // ------------------------------------------------------------------ settings

    private Settings loadSettings() {
        Settings s = new Settings();
        JSONObject o = readJsonFile(new File(dir, "desktop.json"));
        if (o != null) {
            s.nickname = Invites.sanitizeName(o.optString("nickname", s.nickname), s.nickname);
            s.torExecutable = o.optString("torExecutable", "");
            s.theme = "dark".equals(o.optString("theme", "light")) ? "dark" : "light";
            String u = o.optString("updateUrl", s.updateUrl);
            s.updateUrl = u == null || u.trim().isEmpty() ? s.updateUrl : u.trim();
            s.extraTorrc = o.optString("extraTorrc", "");
            s.i2pEnabled = o.optBoolean("i2pEnabled", true);
            s.i2pExecutable = o.optString("i2pExecutable", "");
            s.i2pSamHost = o.optString("i2pSamHost", "127.0.0.1");
            s.i2pSamPort = Math.max(1, o.optInt("i2pSamPort", 17656));
            s.closeToTray = o.optBoolean("closeToTray", true);
            s.autoStartNode = o.optBoolean("autoStartNode", true);
        }
        if (s.torExecutable == null || s.torExecutable.trim().isEmpty()) {
            File bt = findBundledTor();
            if (bt != null) s.torExecutable = bt.getAbsolutePath();
        }
        return s;
    }

    /**
     * Finds a bundled Tor executable.  Lookup order: explicit -Dburrowin.bundledTor,
     * a tor/ directory next to the application jar (zip and jpackage app-image layout),
     * then a tor/ directory in the current working directory.
     */
    private static File findBundledTor() {
        String exeName = TorManager.isWindows() ? "tor.exe" : "tor";
        String bundled = System.getProperty("burrowin.bundledTor", "");
        if (!bundled.trim().isEmpty()) {
            File bt = new File(bundled.trim());
            if (bt.isFile()) return bt;
        }
        List<File> bases = new ArrayList<>();
        try {
            File loc = new File(BurrowCore.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File base = loc.isFile() ? loc.getParentFile() : loc;
            bases.add(base);
            if (base.getParentFile() != null) bases.add(base.getParentFile());
        } catch (Exception ignored) {}
        bases.add(new File(".").getAbsoluteFile());
        for (File base : bases) {
            File bt = new File(new File(base, "tor"), exeName);
            if (bt.isFile()) return bt;
        }
        return null;
    }

    public Settings getSettings() {
        synchronized (lock) { return copySettings(settings); }
    }

    private static Settings copySettings(Settings a) {
        Settings b = new Settings();
        b.nickname = a.nickname; b.torExecutable = a.torExecutable; b.theme = a.theme;
        b.updateUrl = a.updateUrl; b.extraTorrc = a.extraTorrc;
        b.i2pEnabled = a.i2pEnabled; b.i2pExecutable = a.i2pExecutable;
        b.i2pSamHost = a.i2pSamHost; b.i2pSamPort = a.i2pSamPort;
        b.closeToTray = a.closeToTray; b.autoStartNode = a.autoStartNode;
        return b;
    }

    /** Applies and persists settings.  A changed Tor executable is used on the next Tor (re)start. */
    public String updateSettings(Settings s) {
        if (s == null) return "设置为空";
        Settings copy = copySettings(s);
        copy.nickname = Invites.sanitizeName(copy.nickname, "桌面用户");
        copy.torExecutable = copy.torExecutable == null ? "" : copy.torExecutable.trim();
        copy.theme = "dark".equals(copy.theme) ? "dark" : "light";
        copy.updateUrl = copy.updateUrl == null ? "" : copy.updateUrl.trim();
        copy.extraTorrc = copy.extraTorrc == null ? "" : copy.extraTorrc;
        copy.i2pExecutable = copy.i2pExecutable == null ? "" : copy.i2pExecutable.trim();
        copy.i2pSamHost = copy.i2pSamHost == null || copy.i2pSamHost.trim().isEmpty()
                ? "127.0.0.1" : copy.i2pSamHost.trim();
        if (copy.i2pSamPort < 1 || copy.i2pSamPort > 65535) copy.i2pSamPort = 17656;
        synchronized (lock) {
            settings = copy;
            saveSettingsLocked();
        }
        changed();
        return null;
    }

    private void saveSettingsLocked() {
        try {
            JSONObject o = new JSONObject();
            o.put("nickname", settings.nickname);
            o.put("torExecutable", settings.torExecutable);
            o.put("theme", settings.theme);
            o.put("updateUrl", settings.updateUrl);
            o.put("extraTorrc", settings.extraTorrc);
            o.put("i2pEnabled", settings.i2pEnabled);
            o.put("i2pExecutable", settings.i2pExecutable == null ? "" : settings.i2pExecutable);
            o.put("i2pSamHost", settings.i2pSamHost);
            o.put("i2pSamPort", settings.i2pSamPort);
            o.put("closeToTray", settings.closeToTray);
            o.put("autoStartNode", settings.autoStartNode);
            writeJsonAtomic(new File(dir, "desktop.json"), o);
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ simple getters

    public String getMyFpr() { return myFpr; }
    public String getSelfOnion() { return selfOnion == null ? "" : selfOnion; }
    public String getMyNickname() { synchronized (lock) { return settings.nickname; } }
    public boolean isTorReady() { return torReady; }
    public String getLastDmError() { return lastDmError == null ? "" : lastDmError; }
    public TorManager getTorManager() { return tor; }
    public String getGroupStatus() { return groupStatus; }
    public String getGroupError() { return groupError == null ? "" : groupError; }
    public String getGroupRole() { synchronized (lock) { return group.role; } }
    public String getGroupHostOnion() { synchronized (lock) { return group.hostOnion; } }
    public String getGroupHostFpr() { synchronized (lock) { return group.hostFpr; } }
    public String getMyGroupName() { synchronized (lock) { return group.myGroupName; } }

    public String getNodeStatus() {
        if (nodeError != null && !nodeError.isEmpty()) return nodeError;
        if (!nodeStarted) return "节点尚未启动";
        if (!useTor) return "私聊节点在线（本地回环测试）";
        TorManager.State st = tor.state();
        if (st == TorManager.State.READY) {
            String i2p = i2pReady ? "I2P 已连接"
                    : (!settings.i2pEnabled ? "I2P 已关闭"
                    : (i2pDetail.isEmpty() ? "I2P 启动中" : i2pDetail));
            return "私聊节点在线 · Tor 已连接 · " + i2p;
        }
        if (st == TorManager.State.BOOTSTRAPPING)
            return "正在加入 Tor 网络 " + tor.percent() + "%";
        if (st == TorManager.State.STARTING)
            return "正在启动 Tor…";
        if (st == TorManager.State.ERROR)
            return tor.detail().isEmpty() ? "Tor 启动失败" : tor.detail();
        return "节点已停止";
    }

    public boolean isGroupConnected() {
        String role = getGroupRole();
        if (ROLE_HOST.equals(role)) return nodeStarted && (useTor ? (torReady || i2pReady) : true);
        return ROLE_JOIN.equals(role) && joinConnected;
    }

    public String getGroupTitle() {
        synchronized (lock) { return groupTitleLocked(); }
    }

    private String groupTitleLocked() {
        if (ROLE_HOST.equals(group.role)) return "我的群聊";
        if (ROLE_JOIN.equals(group.role)) {
            String hn = group.hostName;
            if ((hn == null || hn.isEmpty()) && group.hostFpr != null) {
                GroupMember hm = findMemberLocked(group.hostFpr);
                if (hm != null) hn = hm.name;
            }
            return (hn == null || hn.isEmpty()) ? "加密群聊" : hn + " 的群聊";
        }
        return "";
    }

    public String getMyCardText() {
        return Invites.card(getSelfOnion(), myFpr, getSelfI2p());
    }

    public String getGroupInviteText() {
        synchronized (lock) {
            if (!ROLE_HOST.equals(group.role)) return "";
            return Invites.groupInvite(getSelfOnion(), myFpr, getSelfI2p(), group.myGroupName);
        }
    }

    public Identity getIdentity() { return identity; }
    public File getDataDir() { return dir; }

    // ------------------------------------------------------------------ contacts and DM list

    public String addContact(String name, String onion, String fpr) {
        return addContact(name, onion, fpr, "");
    }

    public String addContact(String name, String onion, String fpr, String i2p) {
        String on = Invites.normalizeOnion(onion);
        String i2 = I2pSam.sanitizeDestination(i2p);
        if (!Invites.validOnion(on) && i2.isEmpty()) {
            return "请填写 v3 .onion 地址或 I2P 地址";
        }
        String id = Invites.normalizeFpr(fpr);
        if (id == null) return "身份指纹格式：xxxx-xxxx-xxxx-xxxx";
        if (id.equals(myFpr)) return "这是你自己的名片";
        String nm = Invites.sanitizeName(name, "成员-" + Invites.shortId(id));
        synchronized (lock) {
            Contact c = contacts.get(id);
            boolean isNew = c == null;
            if (isNew) { c = new Contact(); c.id = id; contacts.put(id, c); }
            c.name = nm;
            c.onion = Invites.validOnion(on) ? on : "";
            if (!i2.isEmpty()) c.i2p = i2;
            if (!dmMessages.containsKey(id)) dmMessages.put(id, new ArrayList<>());
            saveContactsLocked();
        }
        changed();
        return null;
    }

    /** Creates/updates a private chat contact from a group member roster entry. */
    public String ensureContact(String id) {
        synchronized (lock) {
            GroupMember m = findMemberLocked(id);
            if (m == null) return "成员不存在";
            if (id.equals(myFpr)) return "这是你自己";
            if ((m.onion == null || m.onion.isEmpty())
                    && (m.i2p == null || m.i2p.isEmpty())) return "对方未公开私聊地址";
            Contact c = contacts.get(id);
            boolean isNew = c == null;
            if (isNew) { c = new Contact(); c.id = id; contacts.put(id, c); }
            c.name = Invites.sanitizeName(m.name, "成员-" + Invites.shortId(id));
            c.onion = Invites.validOnion(Invites.normalizeOnion(m.onion))
                    ? Invites.normalizeOnion(m.onion) : "";
            if (m.i2p != null && !m.i2p.isEmpty()) c.i2p = m.i2p;
            if (!dmMessages.containsKey(id)) dmMessages.put(id, new ArrayList<>());
            saveContactsLocked();
        }
        changed();
        return null;
    }

    public List<Contact> getContacts() {
        synchronized (lock) {
            List<Contact> out = new ArrayList<>();
            for (Contact c : contacts.values()) out.add(c.copy());
            return out;
        }
    }

    public List<GroupMember> getGroupMembers() {
        synchronized (lock) {
            List<GroupMember> out = new ArrayList<>();
            for (GroupMember m : group.members) out.add(m.copy());
            return out;
        }
    }

    public String getRoomKeyForMember(String id) { return "dm:" + id; }

    public List<Conversation> getConversations() {
        synchronized (lock) {
            List<Conversation> out = new ArrayList<>();
            if (!group.role.isEmpty()) {
                Message last = group.messages.isEmpty() ? null : group.messages.get(group.messages.size() - 1);
                Conversation cv = new Conversation();
                cv.key = Models.GROUP_KEY;
                cv.group = true;
                cv.name = groupTitleLocked();
                cv.preview = last == null ? "还没有消息" : previewLocked(last, true);
                cv.lastTime = last == null ? 0 : last.ts;
                cv.unread = group.unread;
                cv.subtitle = group.role.equals(ROLE_HOST) ? "群主 · " + group.members.size() + " 人"
                        : "群聊 · " + group.members.size() + " 人";
                out.add(cv);
            }
            for (Contact c : contacts.values()) {
                List<Message> list = dmMessages.get(c.id);
                Message last = list == null || list.isEmpty() ? null : list.get(list.size() - 1);
                Conversation cv = new Conversation();
                cv.key = "dm:" + c.id;
                cv.group = false;
                cv.peerId = c.id;
                cv.name = c.name;
                cv.preview = last == null ? "还没有消息" : previewLocked(last, false);
                cv.lastTime = last == null ? 0 : last.ts;
                cv.unread = c.unread;
                cv.subtitle = c.onion == null || c.onion.isEmpty()
                        ? ("I2P " + Invites.shortId(c.i2p)) : c.onion;
                out.add(cv);
            }
            Collections.sort(out, (a, b) -> {
                int t = Long.compare(b.lastTime, a.lastTime);
                return t != 0 ? t : a.name.compareToIgnoreCase(b.name);
            });
            return out;
        }
    }

    private String previewLocked(Message m, boolean inGroup) {
        if (m.text != null && (m.text.contains(ImageCodec.CHUNK_PREFIX)
                || m.text.contains(ImageCodec.PREFIX)
                || m.text.contains(ImageCodec.PENDING_PREFIX))) {
            return ImageCodec.displayText(m.text);
        }
        String t = m.text == null ? "" : m.text.replace('\n', ' ');
        if ("sys".equals(m.dir)) return t;
        if (m.dir == null) return t;
        if ("out".equals(m.dir) && m.pending) return "发送中 · " + t;
        if (inGroup && m.dir.equals("in") && m.from != null && !m.from.isEmpty()) return m.from + ": " + t;
        return t;
    }

    public List<Message> getMessages(String key) {
        synchronized (lock) {
            List<Message> out = new ArrayList<>();
            if (Models.GROUP_KEY.equals(key)) {
                for (Message m : group.messages) out.add(m.copy());
            } else if (key != null && key.startsWith("dm:")) {
                String peer = key.substring(3);
                List<Message> list = dmMessages.get(peer);
                if (list != null) {
                    Set<String> pendingIds = new HashSet<>();
                    for (OutboxEntry e : outbox) pendingIds.add(e.id);
                    for (Message m : list) {
                        Message c = m.copy();
                        c.pending = "out".equals(c.dir) && pendingIds.contains(c.id);
                        out.add(c);
                    }
                }
            }
            return out;
        }
    }

    public void setActiveConversation(String key) {
        activeKey = key == null ? "" : key;
    }

    public void markRead(String key) {
        if (key == null) return;
        boolean dirty = false;
        synchronized (lock) {
            if (Models.GROUP_KEY.equals(key)) {
                for (Message m : group.messages) if (!m.read) { m.read = true; dirty = true; }
                if (group.unread != 0) { group.unread = 0; dirty = true; }
                if (dirty) saveGroupStateLocked();
            } else if (key.startsWith("dm:")) {
                String peer = key.substring(3);
                Contact c = contacts.get(peer);
                if (c != null && c.unread != 0) { c.unread = 0; dirty = true; }
                List<Message> list = dmMessages.get(peer);
                if (list != null) {
                    for (Message m : list) if ("in".equals(m.dir) && !m.read) { m.read = true; dirty = true; }
                }
                if (dirty) { saveDmStateLocked(); saveContactsLocked(); }
            }
        }
        if (dirty) changed();
    }

    // ------------------------------------------------------------------ direct messages

    public String sendDirect(String peerId, String text) {
        String err = validateText(text);
        if (err != null) return err;
        OutboxEntry entry;
        synchronized (lock) {
            Contact c = contacts.get(peerId);
            if (c == null) return "联系人不存在";
            if ((c.onion == null || c.onion.isEmpty())
                    && (c.i2p == null || c.i2p.isEmpty())) return "该联系人没有私聊地址";
            Message m = new Message();
            m.id = newId();
            m.peer = peerId;
            m.dir = "out";
            m.from = settings.nickname;
            m.fromId = myFpr;
            m.text = text;
            m.ts = System.currentTimeMillis();
            m.pending = true;
            m.read = true;
            List<Message> list = dmMessages.computeIfAbsent(peerId, k -> new ArrayList<>());
            list.add(m);
            trimList(list, MAX_DM);
            seenDmIds.add(m.id);
            entry = new OutboxEntry();
            entry.peer = peerId; entry.text = text; entry.ts = m.ts; entry.id = m.id;
            outbox.add(entry);
            saveDmStateLocked();
        }
        changed();
        synchronized (outboxWake) { outboxWake.notifyAll(); }
        return null;
    }

    public String retryOutbox() {
        synchronized (outboxWake) { outboxWake.notifyAll(); }
        return null;
    }

    /** 主动断开所有已复用的私聊长连接；下一条消息会重新建立会话。 */
    public void disconnectDirectLinks() {
        List<DmLink> links;
        synchronized (lock) {
            links = new ArrayList<>(dmLinks.values());
            dmLinks.clear();
        }
        for (DmLink link : links) closeQuietly(link.sock);
        changed();
    }

    private void deliverEntry(OutboxEntry entry) {
        synchronized (lock) {
            if (!outboxContainsLocked(entry.id)) return;
            if (!inFlight.add(entry.id)) return;
        }
        Socket s = null;
        boolean keepSocket = false;
        try {
            String onion;
            String i2p;
            String text;
            long ts;
            String id;
            synchronized (lock) {
                Contact c = contacts.get(entry.peer);
                if (c == null || ((c.onion == null || c.onion.isEmpty())
                        && (c.i2p == null || c.i2p.isEmpty()))) {
                    lastDmError = "联系人没有私聊地址";
                    return;
                }
                onion = c.onion;
                i2p = c.i2p;
                text = entry.text;
                ts = entry.ts;
                id = entry.id;
            }

            // 同一联系人已建立长连接时，直接在原 Double Ratchet 会话上继续发送。
            DmLink link;
            synchronized (lock) { link = dmLinks.get(entry.peer); }
            if (link != null) {
                try {
                    sendDirectOnLink(link, entry.peer, text, ts, id);
                    return;
                } catch (Exception e) {
                    synchronized (lock) {
                        if (dmLinks.get(entry.peer) == link) dmLinks.remove(entry.peer);
                    }
                    closeQuietly(link.sock);
                    lastDmError = TorManager.safe(e);
                }
            }

            s = connectInboxSocket(onion, i2p);
            s.setSoTimeout(DM_CONNECT_TIMEOUT_MS);
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = s.getOutputStream();
            String line = r.readLine();
            if (line == null) throw new Exception("对方没有发来预密钥包");
            JSONObject hello = new JSONObject(line);
            if (!"bundle".equals(hello.optString("type"))) throw new Exception("对方没有发来预密钥包");
            JSONObject bundle = hello.getJSONObject("bundle");
            PreKeyStore.ParsedBundle parsed = PreKeyStore.verifyBundle(bundle);
            String gotFpr = Primitives.fingerprint(parsed.ikEd);
            if (!entry.peer.equals(gotFpr)) throw new Exception("对方身份指纹不匹配");
            JSONObject js = dmJson(entry.peer, text, ts, id);
            Session.InitResult ir = Session.buildInit(identity, bundle,
                    js.toString().getBytes(StandardCharsets.UTF_8));
            sendLine(out, ir.initMessage.toString());
            String ack = r.readLine();
            if (ack == null) throw new Exception("对方没有确认接收");
            JSONObject a = new JSONObject(ack);
            if (!"dm-ack".equals(a.optString("type"))) throw new Exception("对方没有确认接收");
            DmLink created = new DmLink(entry.peer, s, r, out, ir.session);
            synchronized (lock) {
                DmLink old = dmLinks.put(entry.peer, created);
                if (old != null && old != created) closeQuietly(old.sock);
                boolean removed = outboxRemoveLocked(entry.id);
                if (removed) saveDmStateLocked();
                lastDmError = "";
            }
            keepSocket = true;
            changed();
        } catch (Exception e) {
            lastDmError = TorManager.safe(e);
        } finally {
            if (!keepSocket) closeQuietly(s);
            synchronized (lock) { inFlight.remove(entry.id); }
        }
    }

    private Socket connectInboxSocket(String onion, String i2p) throws Exception {
        return connectDual(onion, i2p, INBOX_PORT);
    }

    /** Tor 和 I2P 是平级通道，谁先完成连接就用谁；不再固定先尝试 Tor。 */
    private Socket connectDual(String onion, String i2p, int port) throws Exception {
        final String on = onion == null ? "" : onion.trim();
        final String d = i2p == null ? "" : i2p.trim();
        final I2pSam sam = i2pSam;
        final boolean hasTor = !on.isEmpty();
        final boolean hasI2p = sam != null && i2pReady && !d.isEmpty();
        if (hasTor && hasI2p) {
            final java.util.concurrent.BlockingQueue<Object[]> results =
                    new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.atomic.AtomicBoolean claimed =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Thread tTor = new Thread(() -> {
                Socket s = null;
                try {
                    s = Socks5.connect("127.0.0.1", socksPort(), on, port);
                    if (claimed.compareAndSet(false, true)) results.offer(new Object[]{s, null});
                    else closeQuietly(s);
                } catch (Throwable e) {
                    results.offer(new Object[]{null, e});
                }
            }, "burrowin-dial-tor");
            Thread tI2p = new Thread(() -> {
                Socket s = null;
                try {
                    s = sam.connect(d, DM_CONNECT_TIMEOUT_MS);
                    if (claimed.compareAndSet(false, true)) results.offer(new Object[]{s, null});
                    else closeQuietly(s);
                } catch (Throwable e) {
                    results.offer(new Object[]{null, e});
                }
            }, "burrowin-dial-i2p");
            tTor.setDaemon(true); tI2p.setDaemon(true);
            tTor.start(); tI2p.start();
            Throwable last = null;
            try {
                for (int i = 0; i < 2; i++) {
                    Object[] r = results.poll(DM_CONNECT_TIMEOUT_MS + 2000L,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (r == null) break;
                    if (r[0] != null) return (Socket) r[0];
                    last = (Throwable) r[1];
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                claimed.set(true);
                throw new Exception("连接被取消");
            }
            claimed.set(true);
            if (last != null) throw last instanceof Exception ? (Exception) last : new Exception(TorManager.safe(last));
            throw new Exception("Tor / I2P 连接超时");
        }
        Exception last = null;
        if (hasTor) {
            try { return Socks5.connect("127.0.0.1", socksPort(), on, port); }
            catch (Exception e) { last = e; }
        }
        if (hasI2p) {
            try { return sam.connect(d, DM_CONNECT_TIMEOUT_MS); }
            catch (Exception e) { if (last != null) e.addSuppressed(last); last = e; }
        }
        throw last == null ? new Exception("联系人没有可用收件地址") : last;
    }

    private JSONObject dmJson(String peerId, String text, long ts, String id) throws Exception {
        JSONObject js = new JSONObject();
        js.put("sc", 1);
        js.put("kind", "dm");
        js.put("from", getMyNickname());
        js.put("fromId", myFpr);
        js.put("fromOnion", getSelfOnion());
        js.put("fromI2p", getSelfI2p());
        js.put("to", peerId);
        js.put("text", text);
        js.put("ts", ts);
        js.put("id", id);
        return js;
    }

    private void sendDirectOnLink(DmLink link, String peerId, String text, long ts, String id)
            throws Exception {
        link.sock.setSoTimeout(DM_CONNECT_TIMEOUT_MS);
        JSONObject js = dmJson(peerId, text, ts, id);
        JSONObject env;
        synchronized (link) { env = link.session.encryptText(js.toString()); }
        sendLine(link.out, env.toString());
        String ack = link.reader.readLine();
        if (ack == null) throw new Exception("对方没有确认接收");
        JSONObject a = new JSONObject(ack);
        if (!"dm-ack".equals(a.optString("type"))) throw new Exception("对方没有确认接收");
        link.lastUsed = System.currentTimeMillis();
        synchronized (lock) {
            boolean removed = outboxRemoveLocked(id);
            if (removed) saveDmStateLocked();
            lastDmError = "";
        }
        changed();
    }

    private boolean outboxContainsLocked(String id) {
        for (OutboxEntry e : outbox) if (e.id.equals(id)) return true;
        return false;
    }

    private boolean outboxRemoveLocked(String id) {
        for (int i = 0; i < outbox.size(); i++) {
            if (outbox.get(i).id.equals(id)) { outbox.remove(i); return true; }
        }
        return false;
    }

    // ------------------------------------------------------------------ inbox (9001)

    private void handleInboxConnection(Socket s) {
        try {
            Established e = establishIncoming(s);
            BufferedReader r = e.reader;
            OutputStream out = e.out;
            JSONObject js = parseInner(e.plain);
            if (js != null && "dm".equals(js.optString("kind"))) {
                handleIncomingDm(e.senderId, js);
                sendLine(out, "{\"type\":\"dm-ack\"}");
                s.setSoTimeout(DM_LINK_IDLE_SECONDS * 1000);
                while (!stopRequested) {
                    String nextLine;
                    try {
                        nextLine = r.readLine();
                    } catch (SocketTimeoutException te) {
                        break;
                    }
                    if (nextLine == null) break;
                    JSONObject env;
                    try { env = new JSONObject(nextLine); } catch (Exception bad) { continue; }
                    if (!"msg".equals(env.optString("type"))) continue;
                    String nextPlain;
                    try {
                        synchronized (e.session) { nextPlain = e.session.decryptText(env); }
                    } catch (Exception bad) { continue; }
                    JSONObject next = parseInner(nextPlain);
                    if (next == null || !"dm".equals(next.optString("kind"))) continue;
                    handleIncomingDm(e.senderId, next);
                    sendLine(out, "{\"type\":\"dm-ack\"}");
                }
            } else {
                sendLine(out, "{\"type\":\"dm-ack\"}");
            }
        } catch (Exception e) {
            // Sender will keep the message in its outbox and retry.
        } finally {
            liveInboxSockets.remove(s);
            closeQuietly(s);
        }
    }

    /** I2P 目的地址同时承载私聊与群组；按首条 JSON 的 kind 分流。 */
    private void handleI2pConnection(Socket s) {
        try {
            Established e = establishIncoming(s);
            JSONObject js = parseInner(e.plain);
            // Windows/Android 群加入使用空首条密文，随后单独发送 join；
            // 私聊则首条密文就是 dm。这里补读一条后再分流。
            if ((e.plain == null || e.plain.isEmpty()) || js == null) {
                String nextLine = e.reader.readLine();
                if (nextLine == null) throw new Exception("empty inner message");
                JSONObject firstEnv = new JSONObject(nextLine);
                String firstPlain;
                synchronized (e.session) { firstPlain = e.session.decryptText(firstEnv); }
                e.plain = firstPlain;
                js = parseInner(e.plain);
            }
            String kind = js == null ? "" : js.optString("kind", "");
            if (ROLE_HOST.equals(getGroupRole()) && "join".equals(kind)) {
                HostPeer p = new HostPeer();
                p.sock = s;
                p.reader = e.reader;
                p.writer = new BufferedWriter(new OutputStreamWriter(e.out, StandardCharsets.UTF_8));
                p.session = e.session;
                p.id = e.senderId;
                try {
                    hostServePeer(p, e.plain);
                } finally {
                    p.close();
                    synchronized (lock) { hostPeers.remove(p.id, p); }
                    changed();
                }
                return;
            }
            if (js != null && "dm".equals(kind)) {
                handleIncomingDm(e.senderId, js);
                sendLine(e.out, "{\"type\":\"dm-ack\"}");
                s.setSoTimeout(DM_LINK_IDLE_SECONDS * 1000);
                while (!stopRequested) {
                    String nextLine;
                    try {
                        nextLine = e.reader.readLine();
                    } catch (SocketTimeoutException te) {
                        break;
                    }
                    if (nextLine == null) break;
                    JSONObject env;
                    try { env = new JSONObject(nextLine); } catch (Exception bad) { continue; }
                    if (!"msg".equals(env.optString("type"))) continue;
                    String nextPlain;
                    try {
                        synchronized (e.session) { nextPlain = e.session.decryptText(env); }
                    } catch (Exception bad) { continue; }
                    JSONObject next = parseInner(nextPlain);
                    if (next == null || !"dm".equals(next.optString("kind"))) continue;
                    handleIncomingDm(e.senderId, next);
                    sendLine(e.out, "{\"type\":\"dm-ack\"}");
                }
            } else {
                sendLine(e.out, "{\"type\":\"dm-ack\"}");
            }
        } catch (Exception ignored) {
        } finally {
            closeQuietly(s);
        }
    }

    private void handleIncomingDm(String senderId, JSONObject js) {
        String fromId = js.optString("fromId", "");
        if (!fromId.isEmpty() && !fromId.equals(senderId)) return;
        String from = js.optString("from", "");
        String fromOnion = Invites.normalizeOnion(js.optString("fromOnion", ""));
        String fromI2p = I2pSam.sanitizeDestination(js.optString("fromI2p", ""));
        String text = js.optString("text", "");
        long ts = js.optLong("ts", System.currentTimeMillis());
        String id = js.optString("id", "");
        if (id.isEmpty()) id = newId();
        if (text.isEmpty()) return;
        boolean added = false;
        synchronized (lock) {
            Contact c = contacts.get(senderId);
            if (c == null) {
                c = new Contact();
                c.id = senderId;
                c.name = Invites.sanitizeName(from, "成员-" + Invites.shortId(senderId));
                contacts.put(senderId, c);
                dmMessages.computeIfAbsent(senderId, k -> new ArrayList<>());
                addSystemDmLocked(senderId, c.name + " 通过私聊联系了你");
            } else if (c.name == null || c.name.isEmpty()) {
                c.name = Invites.sanitizeName(from, "成员-" + Invites.shortId(senderId));
            }
            if (Invites.validOnion(fromOnion)) c.onion = fromOnion;
            if (!fromI2p.isEmpty()) c.i2p = fromI2p;
            GroupMember gm = findMemberLocked(senderId);
            if (gm != null && Invites.validOnion(fromOnion)) gm.onion = fromOnion;
            if (gm != null && !fromI2p.isEmpty()) gm.i2p = fromI2p;
            if (seenDmIds.add(id)) {
                Message m = new Message();
                m.id = id; m.peer = senderId; m.dir = "in";
                m.from = c.name; m.fromId = senderId; m.text = text; m.ts = ts;
                boolean active = ("dm:" + senderId).equals(activeKey);
                m.read = active;
                if (!active) c.unread++;
                List<Message> list = dmMessages.computeIfAbsent(senderId, k -> new ArrayList<>());
                list.add(m);
                trimList(list, MAX_DM);
                saveContactsLocked();
                saveDmStateLocked();
                added = true;
            }
        }
        if (added) changed();
    }

    private void addSystemDmLocked(String peerId, String text) {
        Message m = new Message();
        m.id = newId(); m.peer = peerId; m.dir = "sys"; m.from = ""; m.fromId = "";
        m.text = text; m.ts = System.currentTimeMillis(); m.read = true;
        dmMessages.computeIfAbsent(peerId, k -> new ArrayList<>()).add(m);
    }

    // ------------------------------------------------------------------ group join

    /** Joins (or replaces) the active group as a member.  Returns an error or null. */
    public String startJoinGroup(String hostOnion, String hostFpr, String nickname) {
        return startJoinGroup(hostOnion, "", hostFpr, nickname);
    }

    public String startJoinGroup(String hostOnion, String hostI2p, String hostFpr, String nickname) {
        String on = Invites.normalizeOnion(hostOnion);
        String hi = I2pSam.sanitizeDestination(hostI2p);
        if (!Invites.validOnion(on) && hi.isEmpty()) {
            return "请填写群主的 v3 .onion 地址或 I2P 地址";
        }
        if (!Invites.validOnion(on)) on = "";
        String fpr = Invites.normalizeFpr(hostFpr);
        if (fpr == null) return "请填写群主邀请里的身份指纹";
        if (!torReady && !isI2pReady()) return "私聊节点尚未就绪，请等待 Tor 或 I2P 连接完成";
        if (fpr.equals(myFpr)) return "不能加入自己作为群主的群组，请使用“创建群组”";
        String nm = Invites.sanitizeName(nickname, "成员-" + Invites.shortId(myFpr));
        synchronized (lock) {
            closeJoinSocketLocked();
            group.role = ROLE_JOIN;
            group.hostOnion = on;
            group.hostI2p = hi;
            group.hostFpr = fpr;
            group.myGroupName = nm;
            group.hostName = "";
            group.members.clear();
            group.messages.clear();
            group.unread = 0;
            seenGroupIds.clear();
            groupStatus = "connecting";
            groupError = "";
            saveGroupRoleLocked();
            saveGroupStateLocked();
        }
        launchJoin();
        changed();
        return null;
    }

    private void launchJoin() {
        long gen;
        synchronized (lock) {
            if (!ROLE_JOIN.equals(group.role)) return;
            closeJoinSocketLocked();
            gen = ++joinGen;
        }
        Thread t = new Thread(() -> runJoinLoop(gen), "burrow-join");
        t.setDaemon(true);
        synchronized (lock) { joinThread = t; }
        t.start();
    }

    private void closeJoinSocketLocked() {
        joinGen++;
        Socket s = joinSocket;
        joinSocket = null;
        joinWriter = null;
        joinSession = null;
        joinConnected = false;
        if (s != null) closeQuietly(s);
    }

    private boolean joinIsActive(long gen) {
        synchronized (lock) {
            return !stopRequested && ROLE_JOIN.equals(group.role) && joinGen == gen;
        }
    }

    private void runJoinLoop(long gen) {
        boolean ever = false;
        try {
            while (joinIsActive(gen)) {
                Socket s = null;
                BufferedReader r;
                BufferedWriter w;
                Session session;
                String hostOnion;
                String hostI2p;
                String hostFpr;
                String nm;
                String myOnion;
                synchronized (lock) {
                    hostOnion = group.hostOnion;
                    hostI2p = group.hostI2p;
                    hostFpr = group.hostFpr;
                    nm = group.myGroupName;
                    myOnion = selfOnion;
                    groupStatus = ever ? "reconnecting" : "connecting";
                    groupError = "";
                }
                changed();
                try {
                    s = connectGroupHost(hostOnion, hostI2p);
                    s.setSoTimeout(DM_CONNECT_TIMEOUT_MS);
                    r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
                    String line = r.readLine();
                    if (line == null) throw new Exception("群主没有发来预密钥包");
                    JSONObject hello = new JSONObject(line);
                    if (!"bundle".equals(hello.optString("type"))) throw new Exception("群主没有发来预密钥包");
                    JSONObject bundle = hello.getJSONObject("bundle");
                    PreKeyStore.ParsedBundle parsed = PreKeyStore.verifyBundle(bundle);
                    String gotFpr = Primitives.fingerprint(parsed.ikEd);
                    if (!hostFpr.isEmpty() && !hostFpr.equals(gotFpr)) {
                        throw new Exception("群主身份指纹不匹配：期望 " + hostFpr + "，实际 " + gotFpr);
                    }
                    Session.InitResult ir = Session.buildInit(identity, bundle, new byte[0]);
                    session = ir.session;
                    sendLine(w, ir.initMessage.toString());
                    JSONObject join = new JSONObject();
                    join.put("sc", 1);
                    join.put("kind", "join");
                    join.put("name", nm);
                    join.put("onion", myOnion == null ? "" : myOnion);
                    join.put("i2p", getSelfI2p());
                    synchronized (joinCryptoLock) {
                        sendLine(w, session.encryptText(join.toString()).toString());
                    }
                    synchronized (lock) {
                        if (joinGen != gen || !ROLE_JOIN.equals(group.role)) { closeQuietly(s); return; }
                        joinSocket = s;
                        joinWriter = w;
                        joinSession = session;
                        joinConnected = true;
                        groupStatus = "connected";
                        groupError = "";
                        ever = true;
                    }
                    changed();
                    s.setSoTimeout(0);
                    while (joinIsActive(gen)) {
                        String envLine = r.readLine();
                        if (envLine == null) break;
                        JSONObject env;
                        try { env = new JSONObject(envLine); } catch (Exception bad) { continue; }
                        if (!"msg".equals(env.optString("type"))) continue;
                        String plain;
                        try {
                            synchronized (joinCryptoLock) { plain = session.decryptText(env); }
                        } catch (Exception bad) { continue; }
                        if (!joinIsActive(gen)) break;
                        handleGroupPlain(plain);
                    }
                } catch (Exception e) {
                    if (joinIsActive(gen)) {
                        String msg = TorManager.safe(e);
                        if (msg.contains("错误码 4") || msg.contains("错误码 3")) {
                            msg = "连不上群主（对方不在线，或群聊尚未就绪）";
                        }
                        groupError = msg;
                        groupStatus = ever ? "reconnecting" : "connecting";
                    }
                } finally {
                    if (s != null) closeQuietly(s);
                    synchronized (lock) {
                        if (joinGen == gen) {
                            joinConnected = false;
                            joinSocket = null;
                            joinWriter = null;
                            joinSession = null;
                            if (group.role.equals(ROLE_JOIN)) {
                                groupStatus = ever ? "reconnecting" : "connecting";
                            }
                        }
                    }
                }
                changed();
                if (!joinIsActive(gen)) break;
                try { Thread.sleep(4000); } catch (InterruptedException e) { break; }
            }
        } finally {
            synchronized (lock) {
                if (joinGen == gen) joinThread = null;
            }
            changed();
        }
    }

    private Socket connectGroupHost(String onion, String i2p) throws Exception {
        return connectDual(onion, i2p, GROUP_PORT);
    }

    private void handleGroupPlain(String plain) {
        if (plain == null || plain.isEmpty()) return;
        JSONObject js = parseInner(plain);
        if (js == null) {
            // Android's host sends a plain chat line only if the JSON was unparseable; accept it defensively.
            if (!plain.startsWith("{")) addGroupIncomingLocked("", "群主", getGroupHostFpr(), plain, null, true);
            return;
        }
        String kind = js.optString("kind");
        boolean dirty = false;
        switch (kind) {
            case "welcome": {
                synchronized (lock) {
                    if (!ROLE_JOIN.equals(group.role)) return;
                    String you = js.optString("you", myFpr);
                    String hostI2p = I2pSam.sanitizeDestination(js.optString("hostI2p", ""));
                    if (!hostI2p.isEmpty()) group.hostI2p = hostI2p;
                    group.members.clear();
                    parseMembersLocked(js.optJSONArray("members"));
                    ensureSelfMemberLocked();
                    group.messages.clear();
                    seenGroupIds.clear();
                    JSONArray hs = js.optJSONArray("history");
                    if (hs != null) {
                        for (int i = 0; i < hs.length(); i++) {
                            JSONObject h = hs.optJSONObject(i);
                            if (h == null) continue;
                            Message m = messageFromHistoryLocked(h, true);
                            addGroupMessageLocked(m, true);
                        }
                    }
                    group.unread = 0;
                    groupStatus = "connected";
                    groupError = "";
                    if (you != null && !you.isEmpty() && !you.equals(myFpr)) {
                        // Should never happen for a well-formed host; keep our own cryptographic identity authoritative.
                    }
                    saveGroupStateLocked();
                    dirty = true;
                }
                break;
            }
            case "roster": {
                synchronized (lock) {
                    if (!ROLE_JOIN.equals(group.role)) return;
                    group.members.clear();
                    parseMembersLocked(js.optJSONArray("members"));
                    ensureSelfMemberLocked();
                    saveGroupStateLocked();
                    dirty = true;
                }
                break;
            }
            case "chat": {
                String from = js.optString("from", "");
                String fromId = js.optString("fromId", "");
                String text = js.optString("text", "");
                if (text.isEmpty()) return;
                long ts = js.optLong("ts", System.currentTimeMillis());
                String id = js.optString("id", "");
                addGroupIncomingLocked(from, from, fromId, text, new MsgMeta(id, ts), true);
                dirty = true;
                break;
            }
            case "dm": {
                String from = js.optString("from", "");
                String fromId = js.optString("fromId", "");
                String toId = js.optString("to", "");
                String text = js.optString("text", "");
                if (text.isEmpty()) return;
                String peer = myFpr.equals(fromId) ? toId : (myFpr.equals(toId) ? fromId : "");
                if (peer.isEmpty()) return;
                boolean out = myFpr.equals(fromId);
                addRelayedDm(peer, out ? "out" : "in", from, fromId, text,
                        js.optLong("ts", System.currentTimeMillis()), js.optString("id", ""));
                break;
            }
            case "system": {
                String text = js.optString("text", "");
                if (text.isEmpty()) return;
                addGroupIncomingLocked("", "", "", text, new MsgMeta(js.optString("id", ""), System.currentTimeMillis()), false);
                dirty = true;
                break;
            }
            default:
                break;
        }
        if (dirty) changed();
    }

    /** Adds a live group message and dedupes by its wire id. */
    private void addGroupIncomingLocked(String from, String fallbackFrom, String fromId,
                                        String text, MsgMeta meta, boolean chat) {
        synchronized (lock) {
            long ts = meta != null && meta.ts > 0 ? meta.ts : System.currentTimeMillis();
            String id = meta == null || meta.id == null || meta.id.isEmpty() ? newId() : meta.id;
            if (seenGroupIds.containsKey(id)) return;
            Message m = new Message();
            m.id = id;
            m.dir = chat ? (myFpr.equals(fromId) ? "out" : "in") : "sys";
            m.from = chat ? (from == null || from.isEmpty() ? fallbackFrom : from) : "";
            m.fromId = fromId == null ? "" : fromId;
            m.text = text;
            m.ts = ts;
            boolean read = !chat || "out".equals(m.dir) || Models.GROUP_KEY.equals(activeKey);
            m.read = read;
            if (!read) group.unread++;
            group.messages.add(m);
            seenGroupIds.put(id, Boolean.TRUE);
            trimList(group.messages, MAX_GROUP);
            saveGroupStateLocked();
        }
    }

    private void addGroupMessageLocked(Message m, boolean forceRead) {
        if (m.id == null || m.id.isEmpty()) m.id = newId();
        if (seenGroupIds.containsKey(m.id)) return;
        if (forceRead) m.read = true;
        group.messages.add(m);
        seenGroupIds.put(m.id, Boolean.TRUE);
        trimList(group.messages, MAX_GROUP);
    }

    private Message messageFromHistoryLocked(JSONObject h, boolean forceRead) {
        Message m = new Message();
        String kind = h.optString("kind", "chat");
        String fromId = h.optString("fromId", "");
        m.id = h.optString("id", "");
        if (m.id.isEmpty()) m.id = newId();
        m.dir = "sys".equals(kind) ? "sys" : (myFpr.equals(fromId) ? "out" : "in");
        m.from = h.optString("from", "");
        m.fromId = fromId;
        m.text = h.optString("text", "");
        m.ts = h.optLong("ts", 0);
        m.read = forceRead || h.optBoolean("read", true);
        return m;
    }

    private void parseMembersLocked(JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String id = o.optString("id", "");
            if (id.isEmpty()) continue;
            GroupMember m = new GroupMember();
            m.id = id;
            m.name = Invites.sanitizeName(o.optString("name", ""), "成员-" + Invites.shortId(id));
            String on = Invites.normalizeOnion(o.optString("onion", ""));
            m.onion = Invites.validOnion(on) ? on : "";
            m.i2p = I2pSam.sanitizeDestination(o.optString("i2p", ""));
            group.members.add(m);
            Contact c = contacts.get(id);
            if (c != null && !m.onion.isEmpty()) c.onion = m.onion;
            if (c != null && m.i2p != null && !m.i2p.isEmpty()) c.i2p = m.i2p;
        }
    }

    private void ensureSelfMemberLocked() {
        if (myFpr.isEmpty()) return;
        GroupMember me = findMemberLocked(myFpr);
        String on = getSelfOnion();
        if (me == null) {
            me = new GroupMember();
            me.id = myFpr;
            me.name = Invites.sanitizeName(group.myGroupName, "我");
            me.onion = on;
            group.members.add(me);
        } else {
            if (me.onion == null || me.onion.isEmpty()) me.onion = on;
            if (me.name == null || me.name.isEmpty()) me.name = Invites.sanitizeName(group.myGroupName, "我");
        }
    }

    private GroupMember findMemberLocked(String id) {
        for (GroupMember m : group.members) if (m.id.equals(id)) return m;
        return null;
    }

    private static class MsgMeta {
        final String id; final long ts;
        MsgMeta(String id, long ts) { this.id = id; this.ts = ts; }
    }

    private void addRelayedDm(String peerId, String dir, String from, String fromId, String text,
                              long ts, String id) {
        boolean dirty = false;
        synchronized (lock) {
            GroupMember gm = findMemberLocked(peerId);
            String onion = "";
            if (gm != null) onion = gm.onion == null ? "" : gm.onion;
            Contact c = contacts.get(peerId);
            if (c == null) {
                c = new Contact();
                c.id = peerId;
                c.name = Invites.sanitizeName(gm != null ? gm.name : from, "成员-" + Invites.shortId(peerId));
                contacts.put(peerId, c);
                dmMessages.computeIfAbsent(peerId, k -> new ArrayList<>());
            }
            if ((c.onion == null || c.onion.isEmpty()) && !onion.isEmpty()) c.onion = onion;
            String mid = id == null || id.isEmpty() ? newId() : id;
            if (seenDmIds.add(mid)) {
                Message m = new Message();
                m.id = mid; m.peer = peerId; m.dir = dir; m.from = from; m.fromId = fromId;
                m.text = text; m.ts = ts;
                boolean active = ("dm:" + peerId).equals(activeKey);
                m.read = "out".equals(dir) || active;
                if ("in".equals(dir) && !active) c.unread++;
                dmMessages.computeIfAbsent(peerId, k -> new ArrayList<>()).add(m);
                trimList(dmMessages.get(peerId), MAX_DM);
                saveContactsLocked();
                saveDmStateLocked();
                dirty = true;
            }
        }
        if (dirty) changed();
    }

    /** Sends a chat message to the active group.  Returns an error or null. */
    public String sendGroup(String text) {
        String err = validateText(text);
        if (err != null) return err;
        String role = getGroupRole();
        if (role.isEmpty()) return "请先创建或加入一个群组";
        long ts = System.currentTimeMillis();
        String id = newId();
        if (ROLE_HOST.equals(role)) {
            if (!nodeStarted || (useTor && !torReady && !i2pReady)) return "群主节点尚未就绪";
            JSONObject out = new JSONObject();
            String fromName;
            synchronized (lock) {
                fromName = group.myGroupName;
                try {
                    out.put("sc", 1);
                    out.put("kind", "chat");
                    out.put("from", fromName);
                    out.put("fromId", myFpr);
                    out.put("text", text);
                    out.put("ts", ts);
                    out.put("id", id);
                } catch (Exception ignored) {}
                Message m = new Message();
                m.id = id; m.dir = "out"; m.from = fromName; m.fromId = myFpr;
                m.text = text; m.ts = ts; m.read = true;
                group.messages.add(m);
                seenGroupIds.put(id, Boolean.TRUE);
                trimGroupLocked();
                saveGroupMachineStateLocked();
            }
            String payload = out.toString();
            Thread t = new Thread(() -> broadcastHost(payload, null), "burrow-host-send");
            t.setDaemon(true);
            t.start();
            changed();
            return null;
        }
        // join member
        Session session;
        BufferedWriter w;
        synchronized (lock) {
            if (!joinConnected || joinSession == null || joinWriter == null) return "尚未连接到群组";
            session = joinSession;
            w = joinWriter;
        }
        JSONObject live = new JSONObject();
        try {
            live.put("sc", 1);
            live.put("kind", "chat");
            live.put("text", text);
        } catch (Exception ignored) {}
        try {
            JSONObject env;
            synchronized (joinCryptoLock) { env = session.encryptText(live.toString()); }
            synchronized (joinWriteLock) { sendLine(w, env.toString()); }
        } catch (Exception e) {
            return "发送失败，正在重连: " + TorManager.safe(e);
        }
        synchronized (lock) {
            Message m = new Message();
            m.id = id; m.dir = "out"; m.from = group.myGroupName; m.fromId = myFpr;
            m.text = text; m.ts = ts; m.read = true;
            group.messages.add(m);
            seenGroupIds.put(id, Boolean.TRUE);
            trimGroupLocked();
            saveGroupStateLocked();
        }
        changed();
        return null;
    }

    private void trimGroupLocked() {
        if (group.messages.size() > MAX_GROUP) {
            List<Message> drop = new ArrayList<>(group.messages.subList(0, group.messages.size() - MAX_GROUP));
            group.messages.subList(0, group.messages.size() - MAX_GROUP).clear();
            for (Message m : drop) seenGroupIds.remove(m.id);
        }
    }

    // ------------------------------------------------------------------ group host

    /** Creates (or replaces) the active group with this desktop node as host. */
    public String startHostGroup(String nickname) {
        if ((getSelfOnion().isEmpty() && getSelfI2p().isEmpty())
                || (!torReady && !isI2pReady())) {
            return "私聊节点尚未就绪，请等待 Tor 或 I2P 连接完成";
        }
        String nm = Invites.sanitizeName(nickname, "群主");
        synchronized (lock) {
            closeJoinSocketLocked();
            List<HostPeer> old = new ArrayList<>(hostPeers.values());
            hostPeers.clear();
            for (HostPeer p : old) p.close();
            group.role = ROLE_HOST;
            group.hostOnion = Invites.validOnion(selfOnion) ? selfOnion : "";
            group.hostI2p = getSelfI2p();
            group.hostFpr = myFpr;
            group.hostName = nm;
            group.myGroupName = nm;
            group.members.clear();
            group.messages.clear();
            group.unread = 0;
            seenGroupIds.clear();
            GroupMember me = new GroupMember();
            me.id = myFpr; me.name = nm; me.onion = selfOnion; me.i2p = getSelfI2p();
            group.members.add(me);
            Message sys = new Message();
            sys.id = newId(); sys.dir = "sys"; sys.text = nm + " 创建了群聊";
            sys.ts = System.currentTimeMillis(); sys.read = true;
            group.messages.add(sys);
            seenGroupIds.put(sys.id, Boolean.TRUE);
            groupStatus = "hosting";
            groupError = "";
            saveGroupRoleLocked();
            saveGroupMachineStateLocked();
        }
        changed();
        return null;
    }

    /** Leaves the current group.  Direct chats and the private inbox keep running. */
    public void leaveGroup() {
        synchronized (lock) {
            closeJoinSocketLocked();
            joinThread = null;
            List<HostPeer> old = new ArrayList<>(hostPeers.values());
            hostPeers.clear();
            for (HostPeer p : old) p.close();
            group.role = "";
            group.hostOnion = "";
            group.hostFpr = "";
            group.hostName = "";
            group.myGroupName = "";
            group.members.clear();
            group.messages.clear();
            group.unread = 0;
            seenGroupIds.clear();
            groupStatus = "idle";
            groupError = "";
            try { Files.deleteIfExists(new File(dir, "group_state.json").toPath()); } catch (Exception ignored) {}
            try { Files.deleteIfExists(new File(dir, "group_role.json").toPath()); } catch (Exception ignored) {}
            try { Files.deleteIfExists(new File(dir, "group_host.json").toPath()); } catch (Exception ignored) {}
        }
        changed();
    }

    private static class HostPeer {
        Socket sock;
        BufferedReader reader;
        BufferedWriter writer;
        Session session;
        String id = "";
        String name;
        String onion = "";
        volatile boolean open = true;
        final Object cryptoLock = new Object();
        final Object writeLock = new Object();

        void sendRaw(String line) throws IOException {
            synchronized (writeLock) { sendLine(writer, line); }
        }

        void sendText(String plain) throws Exception {
            JSONObject env;
            synchronized (cryptoLock) { env = session.encryptText(plain); }
            sendRaw(env.toString());
        }

        void close() {
            open = false;
            closeQuietly(sock);
        }
    }

    /** 已建立的双向私聊连接；首条消息用 X3DH 建立，后续直接复用 Double Ratchet 会话。 */
    private static class DmLink {
        final String peer;
        final Socket sock;
        final BufferedReader reader;
        final OutputStream out;
        final Session session;
        volatile long lastUsed;

        DmLink(String peer, Socket sock, BufferedReader reader, OutputStream out, Session session) {
            this.peer = peer;
            this.sock = sock;
            this.reader = reader;
            this.out = out;
            this.session = session;
            this.lastUsed = System.currentTimeMillis();
        }
    }

    private static class Established {
        Socket sock;
        BufferedReader reader;
        OutputStream out;
        Session session;
        String senderId;
        String plain;
    }

    /** 收件端统一握手：发送 bundle、接受 init、解出首条 JSON；调用者负责 socket 生命周期。 */
    private Established establishIncoming(Socket s) throws Exception {
        Established e = new Established();
        e.sock = s;
        s.setSoTimeout(DM_CONNECT_TIMEOUT_MS);
        e.reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        e.out = s.getOutputStream();
        JSONObject bundle;
        synchronized (lock) { bundle = store.bundle(); }
        JSONObject hello = new JSONObject();
        hello.put("type", "bundle");
        hello.put("bundle", bundle);
        sendLine(e.out, hello.toString());

        String line = e.reader.readLine();
        if (line == null) throw new Exception("empty init");
        JSONObject initMsg = new JSONObject(line);
        if (!"init".equals(initMsg.optString("type"))) throw new Exception("not an init message");
        byte[][] ik = Identity.parsePublic(initMsg.getJSONObject("identity"));
        e.senderId = Primitives.fingerprint(ik[1]);
        Session.AcceptResult ar;
        synchronized (lock) {
            ar = Session.acceptInit(store, initMsg);
            while (store.opks.size() < PreKeyStore.OPK_POOL) store.newOpk();
            ProfileStore.savePreKeys(dir, store);
        }
        e.session = ar.session;
        e.plain = new String(ar.firstPlaintext, StandardCharsets.UTF_8);
        return e;
    }

    private void handleHostPeer(Socket s) {
        HostPeer p = new HostPeer();
        p.sock = s;
        try {
            Established e = establishIncoming(s);
            p.reader = e.reader;
            p.writer = new BufferedWriter(new OutputStreamWriter(e.out, StandardCharsets.UTF_8));
            p.session = e.session;
            p.id = e.senderId;
            hostServePeer(p, e.plain);
        } catch (Exception ignored) {
        } finally {
            p.close();
            synchronized (lock) { hostPeers.remove(p.id, p); }
            changed();
        }
    }

    private void hostServePeer(HostPeer p, String firstPlain) {
        try { p.sock.setSoTimeout(0); } catch (Exception e) { return; }
        if (firstPlain != null && !firstPlain.isEmpty()) handleHostPlain(p, firstPlain);
        while (p.open && !stopRequested && ROLE_HOST.equals(getGroupRole())) {
            String msgLine;
            try {
                msgLine = p.reader.readLine();
            } catch (Exception e) {
                break;
            }
            if (msgLine == null) break;
            JSONObject env;
            try { env = new JSONObject(msgLine); } catch (Exception bad) { continue; }
            if (!"msg".equals(env.optString("type"))) continue;
            String plain;
            try {
                synchronized (p.cryptoLock) { plain = p.session.decryptText(env); }
            } catch (Exception bad) { continue; }
            handleHostPlain(p, plain);
        }
    }

    private void handleHostPlain(HostPeer p, String plain) {
        JSONObject js = parseInner(plain);
        if (js == null) {
            if (p.name != null && plain != null && !plain.isEmpty()) hostAcceptChat(p, plain);
            return;
        }
        String kind = js.optString("kind");
        if ("join".equals(kind)) {
            String nm = Invites.sanitizeName(js.optString("name", ""), "成员-" + Invites.shortId(p.id));
            String on = Invites.normalizeOnion(js.optString("onion", ""));
            if (!Invites.validOnion(on)) on = "";
            String i2p = I2pSam.sanitizeDestination(js.optString("i2p", ""));
            boolean isNew;
            String oldName;
            JSONObject welcome = null;
            boolean isHost;
            synchronized (lock) {
                if (!ROLE_HOST.equals(group.role)) return;
                isHost = p.id.equals(myFpr);
                isNew = findMemberLocked(p.id) == null;
                GroupMember old = findMemberLocked(p.id);
                oldName = old == null ? null : old.name;
                if (!isHost) {
                    GroupMember m = old == null ? new GroupMember() : old;
                    m.id = p.id;
                    m.name = nm;
                    if (!on.isEmpty()) m.onion = on;
                    if (!i2p.isEmpty()) m.i2p = i2p;
                    if (old == null) group.members.add(m);
                    p.name = nm;
                    p.onion = on;
                    HostPeer prev = hostPeers.get(p.id);
                    if (prev != null && prev != p) prev.close();
                    hostPeers.put(p.id, p);
                    if (isNew) {
                        addGroupSystemLocked(nm + " 加入群组");
                    } else if (oldName != null && !oldName.equals(nm)) {
                        addGroupSystemLocked(oldName + " 改名为 " + nm);
                    }
                    saveGroupMachineStateLocked();
                }
                welcome = buildWelcomeLocked(p.id);
            }
            if (!isHost) {
                try { p.sendText(welcome.toString()); } catch (Exception e) { p.close(); return; }
                broadcastHost(buildRosterLocked().toString(), null);
                changed();
            }
        } else if ("chat".equals(kind)) {
            if (p.name == null) return;
            String text = js.optString("text", "");
            if (!text.isEmpty()) hostAcceptChat(p, text);
        } else if ("dm".equals(kind)) {
            if (p.name == null) return;
            hostRelayDm(p, js);
        }
    }

    private void hostAcceptChat(HostPeer p, String text) {
        if (text.length() > 60000) return;
        long ts = System.currentTimeMillis();
        String id = newId();
        JSONObject out = new JSONObject();
        String senderName = p.name == null ? "成员" : p.name;
        synchronized (lock) {
            if (!ROLE_HOST.equals(group.role)) return;
            try {
                out.put("sc", 1);
                out.put("kind", "chat");
                out.put("from", senderName);
                out.put("fromId", p.id);
                out.put("text", text);
                out.put("ts", ts);
                out.put("id", id);
            } catch (Exception ignored) {}
            Message m = new Message();
            m.id = id; m.dir = "in"; m.from = senderName; m.fromId = p.id; m.text = text;
            m.ts = ts;
            boolean active = Models.GROUP_KEY.equals(activeKey);
            m.read = active;
            if (!active) group.unread++;
            group.messages.add(m);
            seenGroupIds.put(id, Boolean.TRUE);
            trimGroupLocked();
            saveGroupMachineStateLocked();
        }
        final String payload = out.toString();
        Thread t = new Thread(() -> broadcastHost(payload, p), "burrow-host-broadcast");
        t.setDaemon(true);
        t.start();
        changed();
    }

    private void hostRelayDm(HostPeer p, JSONObject js) {
        String target = js.optString("to", "");
        String text = js.optString("text", "");
        if (target.isEmpty() || text.isEmpty() || target.equals(p.id)) return;
        long ts = System.currentTimeMillis();
        boolean toMe;
        String targetOnion = "";
        synchronized (lock) {
            GroupMember tm = findMemberLocked(target);
            if (tm == null) return;
            toMe = target.equals(myFpr);
            targetOnion = tm.onion == null ? "" : tm.onion;
        }
        if (toMe) {
            addRelayedDm(p.id, "in", p.name, p.id, text, ts, "");
            return;
        }
        HostPeer targetPeer;
        synchronized (lock) { targetPeer = hostPeers.get(target); }
        if (targetPeer == null) return;
        try {
            JSONObject out = new JSONObject();
            out.put("sc", 1);
            out.put("kind", "dm");
            out.put("from", p.name);
            out.put("fromId", p.id);
            out.put("to", target);
            out.put("text", text);
            out.put("ts", ts);
            out.put("id", newId());
            targetPeer.sendText(out.toString());
        } catch (Exception e) {
            targetPeer.close();
        }
    }

    private void addGroupSystemLocked(String text) {
        Message m = new Message();
        m.id = newId(); m.dir = "sys"; m.text = text; m.ts = System.currentTimeMillis(); m.read = true;
        group.messages.add(m);
        seenGroupIds.put(m.id, Boolean.TRUE);
        trimGroupLocked();
    }

    private JSONArray membersArrayLocked() {
        JSONArray arr = new JSONArray();
        for (GroupMember m : group.members) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", m.id); o.put("name", m.name);
                o.put("onion", m.onion == null ? "" : m.onion);
                o.put("i2p", m.i2p == null ? "" : m.i2p);
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONArray historyArrayLocked() {
        JSONArray arr = new JSONArray();
        for (Message m : group.messages) {
            try {
                JSONObject h = new JSONObject();
                h.put("kind", "sys".equals(m.dir) ? "sys" : "chat");
                h.put("from", m.from == null ? "" : m.from);
                h.put("fromId", m.fromId == null ? "" : m.fromId);
                h.put("text", m.text == null ? "" : m.text);
                h.put("ts", m.ts);
                h.put("id", m.id);
                h.put("read", m.read);
                arr.put(h);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONObject buildWelcomeLocked(String forId) {
        JSONObject o = new JSONObject();
        try {
            o.put("sc", 1);
            o.put("kind", "welcome");
            o.put("you", forId);
            o.put("members", membersArrayLocked());
            o.put("history", historyArrayLocked());
            o.put("dms", new JSONArray());
            String hi = getSelfI2p();
            if (!hi.isEmpty()) o.put("hostI2p", hi);
        } catch (Exception ignored) {}
        return o;
    }

    private JSONObject buildRosterLocked() {
        JSONObject o = new JSONObject();
        try {
            o.put("sc", 1);
            o.put("kind", "roster");
            o.put("members", membersArrayLocked());
        } catch (Exception ignored) {}
        return o;
    }

    private void broadcastHost(String payload, HostPeer except) {
        List<HostPeer> peers;
        synchronized (lock) { peers = new ArrayList<>(hostPeers.values()); }
        for (HostPeer peer : peers) {
            if (peer == except || !peer.open || peer.name == null) continue;
            try { peer.sendText(payload); } catch (Exception e) { peer.close(); }
        }
        changed();
    }

    private void updateHostMemberLocked() {
        GroupMember me = findMemberLocked(myFpr);
        if (me != null && Invites.validOnion(selfOnion)) me.onion = selfOnion;
        if (me != null && getSelfI2p() != null && !getSelfI2p().isEmpty()) me.i2p = getSelfI2p();
        if (Invites.validOnion(selfOnion)) group.hostOnion = selfOnion;
    }

    // ------------------------------------------------------------------ persistence

    private void loadContactsLocked() {
        JSONObject o = readJsonFile(new File(dir, "private_contacts.json"));
        if (o == null) return;
        JSONArray arr = o.optJSONArray("contacts");
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject j = arr.optJSONObject(i);
            if (j == null) continue;
            String id = Invites.normalizeFpr(j.optString("id", ""));
            if (id == null) continue;
            Contact c = new Contact();
            c.id = id;
            c.name = Invites.sanitizeName(j.optString("name", ""), "联系人");
            String on = Invites.normalizeOnion(j.optString("onion", ""));
            c.onion = Invites.validOnion(on) ? on : "";
            c.i2p = I2pSam.sanitizeDestination(j.optString("i2p", ""));
            contacts.put(id, c);
        }
    }

    private void saveContactsLocked() {
        try {
            JSONObject o = new JSONObject();
            JSONArray arr = new JSONArray();
            for (Contact c : contacts.values()) {
                JSONObject j = new JSONObject();
                j.put("id", c.id); j.put("name", c.name);
                j.put("onion", c.onion == null ? "" : c.onion);
                j.put("i2p", c.i2p == null ? "" : c.i2p);
                arr.put(j);
            }
            o.put("contacts", arr);
            writeJsonAtomic(new File(dir, "private_contacts.json"), o);
        } catch (Exception ignored) {}
    }

    private void loadDmStateLocked() {
        JSONObject o = readJsonFile(new File(dir, "dm_local.json"));
        if (o == null) return;
        JSONArray msgs = o.optJSONArray("msgs");
        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject j = msgs.optJSONObject(i);
                if (j == null) continue;
                String peer = Invites.normalizeFpr(j.optString("peer", ""));
                if (peer == null) continue;
                Message m = new Message();
                m.peer = peer;
                m.dir = j.optString("dir", "in");
                m.from = j.optString("from", "");
                m.fromId = j.optString("fromId", "");
                m.text = j.optString("text", "");
                m.ts = j.optLong("ts", 0);
                m.id = j.optString("id", "");
                if (m.id.isEmpty()) m.id = newId();
                m.read = j.optBoolean("read", true);
                dmMessages.computeIfAbsent(peer, k -> new ArrayList<>()).add(m);
                if (!"sys".equals(m.dir)) seenDmIds.add(m.id);
                Contact c = contacts.get(peer);
                if ("in".equals(m.dir) && !m.read && c != null) c.unread++;
            }
        }
        JSONArray ob = o.optJSONArray("outbox");
        if (ob != null) {
            for (int i = 0; i < ob.length(); i++) {
                JSONObject j = ob.optJSONObject(i);
                if (j == null) continue;
                OutboxEntry e = new OutboxEntry();
                e.peer = Invites.normalizeFpr(j.optString("peer", ""));
                if (e.peer == null) continue;
                e.text = j.optString("text", "");
                e.ts = j.optLong("ts", 0);
                e.id = j.optString("id", "");
                if (e.id.isEmpty()) e.id = e.peer + ":" + e.ts;
                outbox.add(e);
            }
        }
    }

    private void saveDmStateLocked() {
        try {
            JSONObject o = new JSONObject();
            JSONArray msgs = new JSONArray();
            for (Map.Entry<String, List<Message>> e : dmMessages.entrySet()) {
                for (Message m : e.getValue()) {
                    JSONObject mj = new JSONObject();
                    mj.put("peer", e.getKey());
                    mj.put("dir", m.dir);
                    mj.put("from", m.from == null ? "" : m.from);
                    mj.put("fromId", m.fromId == null ? "" : m.fromId);
                    mj.put("text", m.text == null ? "" : m.text);
                    mj.put("ts", m.ts);
                    mj.put("id", m.id);
                    mj.put("read", m.read);
                    msgs.put(mj);
                }
            }
            o.put("msgs", msgs);
            JSONArray ob = new JSONArray();
            for (OutboxEntry x : outbox) {
                JSONObject j = new JSONObject();
                j.put("peer", x.peer); j.put("text", x.text); j.put("ts", x.ts); j.put("id", x.id);
                ob.put(j);
            }
            o.put("outbox", ob);
            writeJsonAtomic(new File(dir, "dm_local.json"), o);
        } catch (Exception ignored) {}
    }

    private void saveGroupRoleLocked() {
        try {
            JSONObject o = new JSONObject();
            o.put("role", group.role);
            o.put("name", group.myGroupName);
            o.put("useBridge", false);
            if (ROLE_JOIN.equals(group.role)) {
                o.put("onion", group.hostOnion);
                o.put("i2p", group.hostI2p == null ? "" : group.hostI2p);
                o.put("fpr", group.hostFpr);
            }
            writeJsonAtomic(new File(dir, "group_role.json"), o);
        } catch (Exception ignored) {}
    }

    private void loadGroupStateLocked() {
        JSONObject o = readJsonFile(new File(dir, "group_state.json"));
        if (o == null) {
            // Best effort import of an Android group_role.json (role + invite only).
            JSONObject role = readJsonFile(new File(dir, "group_role.json"));
            if (role != null) {
                String r = role.optString("role", "");
                if (ROLE_JOIN.equals(r) || ROLE_HOST.equals(r)) {
                    group.role = r;
                    group.myGroupName = Invites.sanitizeName(role.optString("name", ""), "成员");
                    group.hostName = group.myGroupName;
                    if (ROLE_JOIN.equals(r)) {
                        String on = Invites.normalizeOnion(role.optString("onion", ""));
                        group.hostOnion = Invites.validOnion(on) ? on : "";
                        group.hostI2p = I2pSam.sanitizeDestination(role.optString("i2p", ""));
                        String f = Invites.normalizeFpr(role.optString("fpr", ""));
                        group.hostFpr = f == null ? "" : f;
                        group.members.addAll(loadJsonMembers(role.optJSONArray("members")));
                    } else {
                        GroupMember me = new GroupMember();
                        me.id = myFpr; me.name = group.myGroupName; me.onion = "";
                        group.members.add(me);
                    }
                }
            }
            return;
        }
        String role = o.optString("role", "");
        if (!ROLE_JOIN.equals(role) && !ROLE_HOST.equals(role)) return;
        group.role = role;
        group.hostOnion = Invites.normalizeOnion(o.optString("hostOnion", ""));
        group.hostI2p = I2pSam.sanitizeDestination(o.optString("hostI2p", ""));
        String hf = Invites.normalizeFpr(o.optString("hostFpr", ""));
        group.hostFpr = hf == null ? "" : hf;
        group.myGroupName = Invites.sanitizeName(o.optString("myGroupName", ""), "成员");
        group.hostName = o.optString("hostName", "");
        group.members.clear();
        group.members.addAll(loadJsonMembers(o.optJSONArray("members")));
        group.messages.clear();
        JSONArray ma = o.optJSONArray("messages");
        if (ma != null) {
            for (int i = 0; i < ma.length(); i++) {
                JSONObject m = ma.optJSONObject(i);
                if (m == null) continue;
                Message msg = new Message();
                msg.id = m.optString("id", "");
                if (msg.id.isEmpty()) msg.id = newId();
                msg.dir = m.optString("dir", "in");
                msg.from = m.optString("from", "");
                msg.fromId = m.optString("fromId", "");
                msg.text = m.optString("text", "");
                msg.ts = m.optLong("ts", 0);
                msg.read = m.optBoolean("read", true);
                group.messages.add(msg);
                if (!"sys".equals(msg.dir)) seenGroupIds.put(msg.id, Boolean.TRUE);
            }
        }
        group.unread = o.optInt("unread", 0);
        groupStatus = ROLE_HOST.equals(role) ? "hosting" : "connecting";
        if (ROLE_HOST.equals(role)) updateHostMemberLockedIfOnion();
    }

    private void updateHostMemberLockedIfOnion() {
        if (!selfOnion.isEmpty()) updateHostMemberLocked();
    }

    private List<GroupMember> loadJsonMembers(JSONArray arr) {
        List<GroupMember> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject j = arr.optJSONObject(i);
            if (j == null) continue;
            GroupMember m = new GroupMember();
            m.id = j.optString("id", "");
            m.name = Invites.sanitizeName(j.optString("name", ""), "成员");
            String on = Invites.normalizeOnion(j.optString("onion", ""));
            m.onion = Invites.validOnion(on) ? on : "";
            m.i2p = I2pSam.sanitizeDestination(j.optString("i2p", ""));
            if (!m.id.isEmpty()) out.add(m);
        }
        return out;
    }

    private void saveGroupStateLocked() {
        try {
            JSONObject o = new JSONObject();
            o.put("role", group.role);
            o.put("hostOnion", group.hostOnion == null ? "" : group.hostOnion);
            o.put("hostI2p", group.hostI2p == null ? "" : group.hostI2p);
            o.put("hostFpr", group.hostFpr == null ? "" : group.hostFpr);
            o.put("myGroupName", group.myGroupName == null ? "" : group.myGroupName);
            o.put("hostName", group.hostName == null ? "" : group.hostName);
            o.put("unread", group.unread);
            JSONArray ms = new JSONArray();
            for (GroupMember m : group.members) {
                JSONObject j = new JSONObject();
                j.put("id", m.id); j.put("name", m.name);
                j.put("onion", m.onion == null ? "" : m.onion);
                j.put("i2p", m.i2p == null ? "" : m.i2p);
                ms.put(j);
            }
            o.put("members", ms);
            JSONArray ma = new JSONArray();
            for (Message m : group.messages) {
                JSONObject j = new JSONObject();
                j.put("id", m.id); j.put("dir", m.dir); j.put("from", m.from == null ? "" : m.from);
                j.put("fromId", m.fromId == null ? "" : m.fromId); j.put("text", m.text == null ? "" : m.text);
                j.put("ts", m.ts); j.put("read", m.read);
                ma.put(j);
            }
            o.put("messages", ma);
            writeJsonAtomic(new File(dir, "group_state.json"), o);
        } catch (Exception ignored) {}
    }

    /** Persists host state and also writes Android-shaped group_host.json for inspection/interop. */
    private void saveGroupMachineStateLocked() {
        saveGroupStateLocked();
        if (!ROLE_HOST.equals(group.role)) return;
        try {
            JSONObject o = new JSONObject();
            o.put("members", membersArrayLocked());
            JSONArray hs = new JSONArray();
            for (Message m : group.messages) {
                JSONObject h = new JSONObject();
                h.put("kind", "sys".equals(m.dir) ? "sys" : "chat");
                h.put("from", m.from == null ? "" : m.from);
                h.put("fromId", m.fromId == null ? "" : m.fromId);
                h.put("text", m.text == null ? "" : m.text);
                h.put("ts", m.ts);
                h.put("id", m.id);
                h.put("read", m.read);
                hs.put(h);
            }
            o.put("history", hs);
            o.put("dms", new JSONArray());
            writeJsonAtomic(new File(dir, "group_host.json"), o);
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ helpers

    private String validateText(String text) {
        if (text == null || text.trim().isEmpty()) return "消息为空";
        int n = text.getBytes(StandardCharsets.UTF_8).length;
        if (n > 60000) return "消息过长（最多约 6 万字节）";
        return null;
    }

    private static void trimList(List<Message> list, int max) {
        if (list.size() > max) list.subList(0, list.size() - max).clear();
    }

    private static String newId() { return UUID.randomUUID().toString(); }

    private static JSONObject parseInner(String plain) {
        if (plain == null || !plain.startsWith("{")) return null;
        try {
            JSONObject o = new JSONObject(plain);
            return o.optInt("sc", 0) == 1 ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void sendLine(OutputStream out, String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void sendLine(BufferedWriter w, String line) throws IOException {
        w.write(line);
        w.write('\n');
        w.flush();
    }

    private static void closeQuietly(Socket s) {
        if (s != null) try { s.close(); } catch (Exception ignored) {}
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) try { s.close(); } catch (Exception ignored) {}
    }

    private static JSONObject readJsonFile(File f) {
        if (f == null || !f.exists()) return null;
        try {
            byte[] b = Files.readAllBytes(f.toPath());
            return new JSONObject(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeJsonAtomic(File f, JSONObject o) throws IOException {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(dir, f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
        }
        try {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            Files.setPosixFilePermissions(f.toPath(),
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignored) {}
    }
}
