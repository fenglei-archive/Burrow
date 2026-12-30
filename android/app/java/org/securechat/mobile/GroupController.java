package org.securechat.mobile;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.database.Cursor;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.securechat.mobile.crypto.Identity;
import org.securechat.mobile.crypto.PreKeyStore;
import org.securechat.mobile.crypto.Primitives;
import org.securechat.mobile.crypto.ProfileStore;
import org.securechat.mobile.crypto.Session;
import org.securechat.mobile.core.CommunityDatabase;
import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.community.GroupMessage;
import org.securechat.mobile.core.community.GroupMessageCrypto;
import org.securechat.mobile.core.community.HostEventChain;
import org.securechat.mobile.core.importing.LegacyImportWriter;
import org.securechat.mobile.core.session.SessionRecord;
import org.securechat.mobile.core.session.SessionRegistry;
import org.securechat.mobile.core.security.SecretVault;
import org.securechat.mobile.core.security.JsonFileCodec;
import org.securechat.mobile.core.security.SecureJsonCrypto;
import org.securechat.mobile.core.syncnet.AuthorKeyProvider;
import org.securechat.mobile.core.syncnet.DatabaseSyncCursorStore;
import org.securechat.mobile.core.syncnet.DatabaseReplicaStore;
import org.securechat.mobile.core.syncnet.Ed25519EventValidator;
import org.securechat.mobile.core.syncnet.EventValidator;
import org.securechat.mobile.core.syncnet.ReplicaEventStore;
import org.securechat.mobile.core.syncnet.ReplicaSyncPeer;
import org.securechat.mobile.core.syncnet.SyncListener;
import org.securechat.mobile.core.syncnet.SyncGroupKeyProvider;
import org.securechat.mobile.core.syncnet.SyncCursorStore;
import org.securechat.mobile.core.syncnet.TransportSyncRuntime;
import org.securechat.mobile.core.transport.Endpoint;
import org.securechat.mobile.core.transport.I2pSamTransport;
import org.securechat.mobile.core.transport.TorSocksTransport;
import org.securechat.mobile.core.transport.Transport;
import org.torproject.jni.TorService;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 自研群聊控制器：群主手机作为常驻节点，成员凭邀请（洋葱地址+指纹）加入。
 * 每个成员与群主之间维护独立的 X3DH + Double Ratchet 加密通道。
 */
public class GroupController {
    public interface Listener { void onChanged(); }

    /**
     * 图片消息沿用文本消息通道传输，但先压缩成 JPEG 再切成多个安全分块。
     * 这样旧群事件和私聊 outbox 的单条文本长度限制保持不变。
     */
    public static final String IMAGE_PREFIX = "[[burrow-img:v1]]";
    public static final String IMAGE_PENDING_PREFIX = "[[burrow-img-pending:v1]]";
    public static final String IMAGE_CHUNK_PREFIX = "[[burrow-img-chunk:v1:";
    public static final String HANDSHAKE_PREFIX = "[[burrow-handshake:v1]]";
    public static final int IMAGE_CHUNK_SIZE = 45000;

    /** 返回 {图片id, 分块序号, 总分块数, base64数据}；不是图片分块时返回 null。 */
    public static String[] parseImageChunk(String text) {
        if (text == null) return null;
        int at = text.indexOf(IMAGE_CHUNK_PREFIX);
        if (at < 0) return null;
        int end = text.indexOf("]]", at);
        if (end < 0 || end + 2 >= text.length()) return null;
        String[] h = text.substring(at + IMAGE_CHUNK_PREFIX.length(), end).split(":");
        if (h.length != 3) return null;
        String id = h[0];
        if (!id.matches("[A-Za-z0-9_-]{8,64}")) return null;
        try {
            int part = Integer.parseInt(h[1]);
            int total = Integer.parseInt(h[2]);
            if (total < 1 || total > 32 || part < 1 || part > total) return null;
            String data = text.substring(end + 2);
            if (data.isEmpty()) return null;
            return new String[]{id, h[1], h[2], data};
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 给会话列表、通知等非聊天页面使用的图片占位文本。 */
    public static String displayText(String text) {
        if (text == null) return "";
        int at = -1;
        for (String p : new String[]{IMAGE_CHUNK_PREFIX, IMAGE_PREFIX,
                IMAGE_PENDING_PREFIX, HANDSHAKE_PREFIX}) {
            int i = text.indexOf(p);
            if (i >= 0 && (at < 0 || i < at)) at = i;
        }
        return at < 0 ? text : (text.substring(0, at) + "[图片]");
    }

    public static class Message {
        public final String dir;
        public final String from;
        public final String fromId;
        public final String text;
        public final long ts;
        public final String id;
        public boolean read;

        public Message(String dir, String from, String text) {
            this(dir, from, "", text, System.currentTimeMillis(), newId(), true);
        }

        public Message(String dir, String from, String fromId, String text,
                       long ts, String id, boolean read) {
            this.dir = dir;
            this.from = from;
            this.fromId = fromId == null ? "" : fromId;
            this.text = text;
            this.ts = ts;
            this.id = id == null ? newId() : id;
            this.read = read;
        }
    }

    static String newId() {
        return java.util.UUID.randomUUID().toString();
    }

    public static class MemberInfo {
        public final String id;
        public final String name;
        public final String onion;
        public final String avatar;
        public MemberInfo(String id, String name, String onion) {
            this(id, name, onion, "");
        }
        public MemberInfo(String id, String name, String onion, String avatar) {
            this.id = id;
            this.name = name;
            this.onion = onion == null ? "" : onion;
            this.avatar = avatar == null ? "" : avatar;
        }
    }

    /** 会话列表条目：群聊或某个成员/联系人的私聊。 */
    public static class Conversation {
        public final String key;      // 群聊 "group:<群主指纹>"；私聊为对方指纹
        public final String peerId;   // 群聊为空字符串；私聊为对方指纹
        public final boolean group;
        public final String name;
        public final String lastText;
        public final long lastTime;
        public final int unread;
        public final String lastFrom;

        public Conversation(String key, String peerId, boolean group, String name,
                            String lastText, long lastTime, int unread, String lastFrom) {
            this.key = key;
            this.peerId = peerId;
            this.group = group;
            this.name = name;
            this.lastText = lastText == null ? "" : lastText;
            this.lastTime = lastTime;
            this.unread = unread;
            this.lastFrom = lastFrom == null ? "" : lastFrom;
        }
    }

    private static class DmEntry {
        String from, fromId, toId, text;
        long ts;
        DmEntry(String from, String fromId, String toId, String text, long ts) {
            this.from = from; this.fromId = fromId; this.toId = toId; this.text = text; this.ts = ts;
        }
    }

    private static class OutboxEntry {
        String id, peer, text;
        long ts;
        OutboxEntry(String peer, String text, long ts) {
            this(outboxId(peer, text, ts), peer, text, ts);
        }
        OutboxEntry(String id, String peer, String text, long ts) {
            this.id = id;
            this.peer = peer;
            this.text = text;
            this.ts = ts;
        }
    }

    private static String outboxId(String peer, String text, long ts) {
        String raw = "burrow-outbox-v1\0" + (peer == null ? "" : peer) + "\0"
                + ts + "\0" + (text == null ? "" : text);
        return "outbox-" + java.util.UUID.nameUUIDFromBytes(
                raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static class Entry {
        String kind; // "chat" / "sys"
        String from;
        String fromId;
        String text;
        long ts;
        String id;
        boolean read;

        Entry(String kind, String from, String fromId, String text, long ts) {
            this(kind, from, fromId, text, ts, newId(), true);
        }

        Entry(String kind, String from, String fromId, String text,
              long ts, String id, boolean read) {
            this.kind = kind;
            this.from = from;
            this.fromId = fromId;
            this.text = text;
            this.ts = ts;
            this.id = id == null ? newId() : id;
            this.read = read;
        }
    }

    private static class Peer {
        Socket sock;
        BufferedReader reader;
        OutputStream out;
        Session session;
        String id;
        String name;
        final Object cryptoLock = new Object();
        final Object writeLock = new Object();
        volatile boolean open = true;

        void sendRaw(String line) throws IOException {
            synchronized (writeLock) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }

        void sendText(String plain) throws Exception {
            JSONObject env;
            synchronized (cryptoLock) {
                env = session.encryptText(plain);
            }
            sendRaw(env.toString());
        }

        void close() {
            open = false;
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private static class DmLink {
        final String peerId;
        final Peer peer;
        volatile long lastUsed;

        DmLink(String peerId, Peer peer) {
            this.peerId = peerId;
            this.peer = peer;
            this.lastUsed = System.currentTimeMillis();
        }
    }

    private static final int ONION_PORT = 9000;
    private static final int INBOX_PORT = 9001;
    private static final int SYNC_PORT = 9002;
    private static final int DM_CONNECT_TIMEOUT_MS = 15000;
    private static final int DM_LINK_IDLE_SECONDS = 300;
    private static final int TOR_TIMEOUT_SECONDS = 420;
    private static final int MAX_HISTORY = 300;

    private final Context app;
    private final File filesDir;
    private final File profileDir;
    private final File hsDir;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Listener listener;
    private final Object lock = new Object();
    private final Object writeLock = new Object();
    private final List<Message> messages = new ArrayList<>();
    private final LinkedHashMap<String, String> members = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> memberOnions = new LinkedHashMap<>();
    // 独立私聊联系人（不属于当前群成员，不能进入群名册/不能广播给群成员）
    private final LinkedHashMap<String, String> extraContacts = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> extraContactOnions = new LinkedHashMap<>();
    // 头像 spec："e:<内置表情序号>" / "i:<base64 jpeg>" / 空 = 默认首字头像
    private final LinkedHashMap<String, String> memberAvatars = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> extraContactAvatars = new LinkedHashMap<>();
    // v11 alpha：I2P 私聊收件箱地址（完整公钥），与 Tor 洋葱地址并存
    private final LinkedHashMap<String, String> memberI2p = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> extraContactI2p = new LinkedHashMap<>();
    private final List<Entry> history = new ArrayList<>();
    private final List<DmEntry> dms = new ArrayList<>();
    private final LinkedHashMap<String, List<Message>> dmMessages = new LinkedHashMap<>();
    private CommunityDatabase coreDb;
    private SessionRegistry sessionRegistry;
    private boolean sessionUseBridge;
    private String groupKeyB64 = "";
    private byte[] eventSigningSeed;
    private byte[] hostEventEdPub;
    private HostEventChain hostEventChain;
    private volatile SyncListener syncListener;
    private volatile boolean replicaPullRunning;
    private final Map<String, String> replicaPeerOnions = new LinkedHashMap<>();
    private int replicaSyncGeneration;
    private TorSocksTransport torTransportClient;
    private int torTransportPort = -1;
    private final List<Peer> peers = new ArrayList<>();
    private final List<OutboxEntry> outbox = new ArrayList<>();
    private final Object outboxWake = new Object();
    private final Map<String, DmLink> dmLinks = new LinkedHashMap<>();
    private final Map<String, Long> outboxWorkers = new LinkedHashMap<>();
    private final List<Peer> inboxDmPeers = new ArrayList<>();

    private String status = "idle";
    private String mode; // host / join
    private String error;
    private String inviteOnion;
    private String inviteFpr;
    private String inviteI2p = "";
    private String roster = "";
    private String myName = "";
    private String myId = "";
    private String myOnion = "";
    private String myAvatarSpec = "";
    private I2pSam i2pClient;
    private volatile boolean i2pStarting;
    private volatile boolean i2pRouterStarted;
    private volatile boolean i2pPortReleasing;
    private int i2pGeneration;
    private PreKeyStore activeStore;
    private volatile String i2pStatus = "未启用";
    private volatile String myI2pDest = "";
    private volatile String myI2pB32 = "";
    private String activeChat = "";
    private Peer clientPeer;
    private volatile boolean uiActive;
    private volatile String uiViewingKey = "";
    private ServerSocket serverSock;
    private ServerSocket inboxSock;
    private Thread worker;
    private volatile boolean stopRequested;
    private final AtomicLong runEpoch = new AtomicLong(0);

    private TorService torService;
    private boolean torRegistered;
    private boolean torBound;
    private BroadcastReceiver torReceiver;
    private ServiceConnection torConn;
    private CountDownLatch torLatch;
    private volatile String torError;
    private volatile boolean torCircuitOn;
    private volatile boolean torServiceReady;
    private volatile int torSocksPort = -1;
    private int torPortTries;

    private static GroupController instance;

    /** 进程级单例：Activity 销毁后节点、Tor 和收发线程继续运行，重新打开界面立即恢复。 */
    public static synchronized GroupController getInstance(Context context, Listener listener) {
        if (instance == null) {
            instance = new GroupController(context.getApplicationContext(), listener);
        } else {
            instance.listener = listener;
        }
        return instance;
    }

    private GroupController(Context app, Listener listener) {
        this.app = app;
        this.filesDir = app.getFilesDir();
        this.profileDir = new File(filesDir, "profile");
        this.hsDir = new File(filesDir, "hs");
        this.listener = listener;
        SecureJsonCrypto.install(app);
    }

    /** 界面销毁时解除回调，避免持有旧 Activity。 */
    public void setListener(Listener l) {
        this.listener = l;
    }

    public boolean isSessionAlive() {
        Thread w = worker;
        return w != null && w.isAlive();
    }

    // ---- 状态读取 ----

    public String getStatus() { synchronized (lock) { return status; } }
    public String getMode() { synchronized (lock) { return mode; } }
    public String getError() { synchronized (lock) { return error; } }
    public String getInviteOnion() { synchronized (lock) { return inviteOnion; } }
    public String getInviteFpr() { synchronized (lock) { return inviteFpr; } }
    public String getGroupInviteI2p() {
        synchronized (lock) {
            if ("host".equals(mode)) return myI2pDest == null ? "" : myI2pDest;
            return inviteI2p == null ? "" : inviteI2p;
        }
    }
    public String getRoster() { synchronized (lock) { return roster; } }
    public List<Message> getMessages() {
        synchronized (lock) {
            if (activeChat.isEmpty()) return sortedByTimeLocked(messages);
            List<Message> list = dmMessages.get(activeChat);
            return list == null ? new ArrayList<>() : sortedByTimeLocked(list);
        }
    }

    /**
     * 聊天界面按发送方时间戳展示，避免离线补到的旧消息被追加到列表末尾，
     * 看起来像刚发出的最新消息。List.sort 是稳定排序，同一毫秒内保留到达顺序。
     */
    private List<Message> sortedByTimeLocked(List<Message> source) {
        List<Message> out = new ArrayList<>(source);
        out.sort((a, b) -> Long.compare(a.ts, b.ts));
        return out;
    }

    private Message latestMessageLocked(List<Message> source) {
        if (source == null || source.isEmpty()) return null;
        Message latest = source.get(0);
        for (Message m : source) {
            if (m.ts > latest.ts) latest = m;
        }
        return latest;
    }

    public String getActiveChatId() { synchronized (lock) { return activeChat; } }

    public String getActiveChatName() {
        synchronized (lock) {
            if (activeChat.isEmpty()) return "群聊";
            String n = personNameLocked(activeChat);
            return n == null ? "联系人" : n;
        }
    }

    public List<MemberInfo> getMembersList() {
        synchronized (lock) {
            List<MemberInfo> out = new ArrayList<>();
            for (Map.Entry<String, String> e : members.entrySet()) {
                String onion = memberOnions.get(e.getKey());
                out.add(new MemberInfo(e.getKey(), e.getValue(), onion,
                        memberAvatars.get(e.getKey())));
            }
            return out;
        }
    }

    /** UI 用：当前群成员 + 独立私聊联系人（去重）。群名册本身仍只保存在 members。 */
    public List<MemberInfo> getPeopleList() {
        synchronized (lock) {
            LinkedHashMap<String, String> names = new LinkedHashMap<>(members);
            LinkedHashMap<String, String> onions = new LinkedHashMap<>(memberOnions);
            for (Map.Entry<String, String> e : extraContacts.entrySet()) {
                if (!names.containsKey(e.getKey())) names.put(e.getKey(), e.getValue());
                String on = extraContactOnions.get(e.getKey());
                if ((onions.get(e.getKey()) == null || onions.get(e.getKey()).isEmpty())
                        && on != null && !on.isEmpty()) {
                    onions.put(e.getKey(), on);
                }
            }
            List<MemberInfo> out = new ArrayList<>();
            for (Map.Entry<String, String> e : names.entrySet()) {
                String av = memberAvatars.get(e.getKey());
                if (av == null || av.isEmpty()) av = extraContactAvatars.get(e.getKey());
                out.add(new MemberInfo(e.getKey(), e.getValue(), onions.get(e.getKey()), av));
            }
            return out;
        }
    }

    private boolean isKnownPersonLocked(String id) {
        return id != null && (members.containsKey(id) || extraContacts.containsKey(id)
                || id.equals(myId));
    }

    private String personNameLocked(String id) {
        if (id == null) return null;
        String n = members.get(id);
        if (n != null && !n.isEmpty()) return n;
        n = extraContacts.get(id);
        if (n != null && !n.isEmpty()) return n;
        if (id.equals(myId)) return myName;
        return null;
    }

    private String personOnionLocked(String id) {
        if (id == null) return null;
        String o = memberOnions.get(id);
        if (o != null && !o.isEmpty()) return o;
        o = extraContactOnions.get(id);
        return (o == null || o.isEmpty()) ? null : o;
    }

    private String personI2pLocked(String id) {
        if (id == null) return null;
        String d = memberI2p.get(id);
        if (d != null && !d.isEmpty()) return d;
        d = extraContactI2p.get(id);
        return (d == null || d.isEmpty()) ? null : d;
    }

    /** 只要 Tor 或 I2P 有一项可用，就可以发起私聊。 */
    private boolean hasDmAddressLocked(String id) {
        String onion = personOnionLocked(id);
        String i2p = personI2pLocked(id);
        return (onion != null && !onion.isEmpty())
                || (i2p != null && !i2p.isEmpty());
    }

    public String getMyId() { synchronized (lock) { return myId == null ? "" : myId; } }
    public String getMyName() { synchronized (lock) { return myName == null ? "" : myName; } }
    public String getMyOnion() { synchronized (lock) { return myOnion == null ? "" : myOnion; } }
    public String getMyI2pDest() { return myI2pDest == null ? "" : myI2pDest; }
    public String getMyI2pB32() { return myI2pB32 == null ? "" : myI2pB32; }
    public String getI2pStatus() {
        boolean enabled = Prefs.i2pEnabled(app);
        String s = i2pStatus == null ? "" : i2pStatus;
        if (!enabled) {
            synchronized (lock) { if (i2pClient != null) return "已关闭，重置会话后停止"; }
            return "未启用";
        }
        if (s.isEmpty() || "未启用".equals(s)) {
            String st;
            synchronized (lock) { st = status; }
            return "idle".equals(st) ? "已启用，等待启动节点" : "已启用，等待重启节点";
        }
        return s;
    }

    /** Tor 是否已经可用；与 I2P 是平级通道，不依赖另一条。 */
    public boolean isTorChannelReady() {
        return torSocksPort > 0;
    }

    public boolean isI2pChannelReady() {
        synchronized (lock) { return i2pClient != null; }
    }

    public String getTorChannelStatus() {
        if (torSocksPort > 0) return "已连接";
        if (torError != null && !torError.isEmpty()) return "失败";
        String st = getStatus();
        if ("idle".equals(st)) return "未启动";
        if ("error".equals(st)) return "失败";
        if ("tor".equals(st)) return "启动中";
        return "连接中";
    }

    public String getI2pChannelStatus() {
        if (!Prefs.i2pEnabled(app)) return "未启用";
        synchronized (lock) {
            if (i2pClient != null) return "已连接";
        }
        String s = i2pStatus == null ? "" : i2pStatus;
        if (s.startsWith("I2P 路由失败")) return "失败";
        if (s.contains("启动") || s.contains("等待") || s.contains("重试") || s.contains("重连")) {
            return "启动中";
        }
        if (s.isEmpty() || "未启用".equals(s)) {
            String st = getStatus();
            return "idle".equals(st) ? "等待节点" : "启动中";
        }
        return "连接中";
    }

    public void setMyAvatarSpec(String spec) {
        synchronized (lock) { myAvatarSpec = sanitizeAvatarSpec(spec); }
    }

    public String getMyAvatarSpec() {
        synchronized (lock) { return myAvatarSpec == null ? "" : myAvatarSpec; }
    }

    public String getAvatarFor(String id) {
        synchronized (lock) {
            if (id == null) return "";
            String a = memberAvatars.get(id);
            if (a == null || a.isEmpty()) a = extraContactAvatars.get(id);
            return a == null ? "" : a;
        }
    }

    /** 头像缩小后的标识：e:<内置表情序号> / i:<base64 jpeg>；其他值一律丢弃。 */
    private static String sanitizeAvatarSpec(String spec) {
        if (spec == null || spec.isEmpty()) return "";
        if (spec.startsWith("e:")) {
            try {
                int idx = Integer.parseInt(spec.substring(2));
                if (idx >= 0 && idx < AvatarView.GLYPHS.length) return "e:" + idx;
            } catch (Exception ignored) {}
            return "";
        }
        if (spec.startsWith("i:")) return spec.length() <= 30000 ? spec : "";
        return "";
    }

    /** 用户改了头像/昵称后主动同步给群：群主更新名册；成员发 profile 给群主。 */
    public void publishMyProfile() {
        String mMode;
        Peer cp = null;
        String payload = null;
        synchronized (lock) {
            mMode = mode;
            if ("host".equals(mMode)
                    && (!"waiting".equals(status) || myId == null || myId.isEmpty())) {
                mMode = ""; // 群主状态还没加载完，避免覆盖 group_host.json
            } else if ("join".equals(mMode)
                    && (!"connected".equals(status) || clientPeer == null)) {
                mMode = ""; // 尚未连上；join 握手会带上头像
            }
            if ("host".equals(mMode)) {
                if (myId != null && !myId.isEmpty() && !myAvatarSpec.isEmpty()) {
                    memberAvatars.put(myId, myAvatarSpec);
                }
                if (myId != null && !myId.isEmpty() && !myI2pDest.isEmpty()) {
                    memberI2p.put(myId, myI2pDest);
                }
                if (members.containsKey(myId) && myName != null && !myName.isEmpty()) {
                    members.put(myId, myName);
                }
            } else if ("join".equals(mMode)) {
                cp = clientPeer;
                if (cp != null) {
                    try {
                        JSONObject js = new JSONObject();
                        js.put("sc", 1);
                        js.put("kind", "profile");
                        js.put("name", myName == null ? "" : myName);
                        js.put("avatar", myAvatarSpec == null ? "" : myAvatarSpec);
                        js.put("i2p", myI2pDest == null ? "" : myI2pDest);
                        payload = js.toString();
                    } catch (Exception ignored) {}
                }
            }
        }
        if ("host".equals(mMode)) {
            saveHostState();
            broadcastRoster();
            postChanged();
        } else if (cp != null && payload != null) {
            final Peer p = cp;
            final String js = payload;
            new Thread(() -> {
                try {
                    p.sendText(js);
                } catch (Exception e) {
                    Diag.log(app, "profile send failed: " + safeMessage(e));
                }
            }, "sc-profile").start();
        }
    }

    /** 长期身份指纹，即使还没启动任何节点也能从本地身份算出。 */
    public String getMyFingerprint() {
        synchronized (lock) {
            if (myId != null && !myId.isEmpty()) return myId;
        }
        try {
            Identity identity = ProfileStore.loadOrCreateIdentity(profileDir);
            String fpr = Primitives.fingerprint(identity.edPub);
            synchronized (lock) {
                if (myId == null || myId.isEmpty()) myId = fpr;
            }
            return fpr;
        } catch (Throwable e) {
            return "";
        }
    }

    /** 当前群聊的会话 key（群主指纹）；未加入群时用空指纹占位。 */
    public String getGroupKey() {
        synchronized (lock) {
            return "group:" + (inviteFpr == null ? "" : inviteFpr);
        }
    }

    private String groupTitleLocked() {
        if ("host".equals(mode)) return "我的群聊";
        String hostName = inviteFpr == null ? null : members.get(inviteFpr);
        return (hostName == null || hostName.isEmpty()) ? "加密群聊" : hostName + " 的群聊";
    }

    public String getGroupTitle() {
        synchronized (lock) { return groupTitleLocked(); }
    }

    private String lastTextOfLocked(List<Message> list) {
        if (list == null || list.isEmpty()) return "";
        Message m = list.get(list.size() - 1);
        return m.text == null ? "" : m.text;
    }

    private int unreadCountLocked(List<Message> list) {
        if (list == null) return 0;
        int n = 0;
        Set<String> imageIds = new HashSet<>();
        for (Message m : list) {
            if (!"in".equals(m.dir) || m.read) continue;
            String[] image = parseImageChunk(m.text);
            if (image != null) {
                if (imageIds.add(image[0])) n++;
            } else {
                n++;
            }
        }
        return n;
    }

    private String previewOfLocked(Message last, boolean group) {
        if (last == null) return "";
        if ("sys".equals(last.dir)) return displayText(last.text);
        String t = displayText(last.text);
        if (group && "in".equals(last.dir) && last.from != null && !last.from.isEmpty()) {
            return last.from + ": " + t;
        }
        return t;
    }

    /** 会话列表：群聊 + 有消息的私聊，按最后一条消息时间倒序。 */
    public List<Conversation> getConversations() {
        synchronized (lock) {
            List<Conversation> out = new ArrayList<>();
            if (("host".equals(mode) || "join".equals(mode)) && !"idle".equals(status)
                    && inviteFpr != null && !inviteFpr.isEmpty()) {
                Message last = latestMessageLocked(messages);
                out.add(new Conversation("group:" + (inviteFpr == null ? "" : inviteFpr), "",
                        true, groupTitleLocked(), previewOfLocked(last, true),
                        last == null ? 0 : last.ts, unreadCountLocked(messages),
                        last == null || last.from == null ? "" : last.from));
            }
            for (Map.Entry<String, List<Message>> e : dmMessages.entrySet()) {
                List<Message> list = e.getValue();
                if (list == null || list.isEmpty()) continue;
                String peer = e.getKey();
                String nm = personNameLocked(peer);
                if (nm == null || nm.isEmpty()) nm = "联系人";
                Message last = latestMessageLocked(list);
                out.add(new Conversation(peer, peer, false, nm,
                        previewOfLocked(last, false), last.ts, unreadCountLocked(list),
                        last.from == null ? "" : last.from));
            }
            java.util.Collections.sort(out, (a, b) -> Long.compare(b.lastTime, a.lastTime));
            return out;
        }
    }

    /** 标记某个会话（"" 为群聊，否则为对方指纹）收到的消息为已读，并持久化。 */
    public void markRead(String peerIdOrEmpty) {
        synchronized (lock) {
            boolean isGroup = peerIdOrEmpty == null || peerIdOrEmpty.isEmpty();
            List<Message> list = isGroup
                    ? messages : dmMessages.get(peerIdOrEmpty);
            boolean changed = false;
            if (list != null) {
                for (Message m : list) {
                    if ("in".equals(m.dir) && !m.read) {
                        m.read = true;
                        changed = true;
                    }
                }
            }
            if (!changed) return;
            if (isGroup) {
                Set<String> readIds = new HashSet<>();
                for (Message m : messages) {
                    if ("in".equals(m.dir) && m.read) readIds.add(m.id);
                }
                for (Entry e : history) {
                    if (e.id != null && readIds.contains(e.id)) e.read = true;
                }
            }
            persistReadStateLocked(isGroup, peerIdOrEmpty);
            if (isGroup) {
                if ("host".equals(mode)) saveHostState();
            } else {
                saveLocalDmsLocked();
            }
        }
    }

    /** 已读状态必须写回 SQLCipher；否则重启后会从旧 read_flag 重新变成未读。 */
    private void persistReadStateLocked(boolean group, String peerId) {
        try {
            String key = group ? "group:" + (inviteFpr == null ? "" : inviteFpr)
                    : (peerId == null ? "" : peerId);
            if (key.isEmpty() || "group:".equals(key)) return;
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            SQLiteDatabase db = coreDb.getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("read_flag", 1);
            String where = "conversation_type=? AND conversation_key=? "
                    + "AND direction='in' AND read_flag<>1";
            String[] args = new String[]{group ? "group" : "dm", key};
            db.update("live_messages", cv, where, args);
            // 旧迁移消息也在 all_messages 视图中，重启时消费同一份 read_flag。
            db.update("legacy_messages", cv, where, args);
        } catch (Throwable e) {
            Diag.log(app, "persist read state: " + e);
        }
    }

    public int getUnreadCount(String peerIdOrEmpty) {
        synchronized (lock) {
            if (peerIdOrEmpty == null || peerIdOrEmpty.isEmpty()) return unreadCountLocked(messages);
            return unreadCountLocked(dmMessages.get(peerIdOrEmpty));
        }
    }

    public int getTotalUnread() {
        synchronized (lock) {
            int n = 0;
            if ("host".equals(mode) || "join".equals(mode)) n += unreadCountLocked(messages);
            for (List<Message> list : dmMessages.values()) n += unreadCountLocked(list);
            return n;
        }
    }

    /** 供消息气泡显示“发送中”；收到 ack 后会从 outbox 移除。 */
    public boolean isOutboxPending(String messageId) {
        if (messageId == null || messageId.isEmpty()) return false;
        synchronized (lock) {
            for (OutboxEntry o : outbox) {
                if (messageId.equals(o.id)) return true;
            }
        }
        return false;
    }

    public void openGroupChat() {
        synchronized (lock) { activeChat = ""; }
        postChanged();
    }

    public String openDm(String memberId) {
        synchronized (lock) {
            if (!isKnownPersonLocked(memberId)) return "成员不存在";
            if (memberId.equals(myId)) return "这是你自己";
            activeChat = memberId;
            if (!dmMessages.containsKey(memberId)) dmMessages.put(memberId, new ArrayList<>());
        }
        postChanged();
        return null;
    }

    /** 主界面状态：前台是否活跃、当前正在查看的会话 key（null 表示不在会话页）。 */
    public void setUiState(boolean active, String viewingKey) {
        uiActive = active;
        uiViewingKey = viewingKey == null ? "" : viewingKey;
    }

    /** 收到消息时调用：当前正在看该会话则不弹；免打扰在 Notifier 内判断。 */
    private void notifyIncoming(String chatKey, String title, String text) {
        notifyIncoming(chatKey, title, text, System.currentTimeMillis());
    }

    private void notifyIncoming(String chatKey, String title, String text, long ts) {
        try {
            if (chatKey == null || chatKey.isEmpty()) return;
            if (uiActive && chatKey.equals(uiViewingKey)) return;
            String[] imageChunk = parseImageChunk(text);
            if (imageChunk != null && !"1".equals(imageChunk[1])) return;
            text = displayText(text);
            long now = System.currentTimeMillis();
            // 离线很久后才补到的消息只计入未读，不再伪装成刚发生的新消息弹通知。
            if (ts <= 0) ts = now;
            if (now - ts > 5L * 60L * 1000L) return;
            Notifier.show(app, chatKey, title, text, ts);
        } catch (Throwable ignored) {}
    }

    // ---- 生命周期 ----

    public void resumeIfSaved() {
        JSONObject role = readJson(new File(filesDir, "group_role.json"));
        if (role == null) {
            try {
                if (coreDb == null) coreDb = new CommunityDatabase(app);
                if (sessionRegistry == null) sessionRegistry = new SessionRegistry(coreDb);
                SessionRecord active = sessionRegistry.getActive();
                if (active != null) {
                    String err = switchToSession(active.id);
                    if (err != null) Diag.log(app, "resume active session: " + err);
                }
            } catch (Throwable e) {
                Diag.log(app, "resume active session: " + e);
            }
            return;
        }
        boolean bridge = role.optBoolean("useBridge", true);
        String name = role.optString("name", "");
        if ("host".equals(role.optString("role"))) {
            startHost(name, bridge);
        } else if ("join".equals(role.optString("role"))) {
            startJoin(role.optString("onion", ""), role.optString("fpr", ""), name, bridge,
                    role.optString("groupI2p", ""));
        } else if ("solo".equals(role.optString("role"))) {
            startSolo(name, bridge);
        }
    }

    /**
     * 依次切换本地已登记的会话：先停止当前节点，再启动目标会话。
     * 当前只支持 host/join/solo 的顺序切换；多个会话不能同时联网。
     */
    public String switchToSession(String sessionId) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            if (sessionRegistry == null) sessionRegistry = new SessionRegistry(coreDb);
            SessionRecord rec = sessionRegistry.get(sessionId);
            if (rec == null) return "会话不存在";
            synchronized (lock) {
                if (rec.active && isSessionAlive()) return "当前已是活动会话";
            }
            String kind = rec.kind;
            if ("join".equals(kind)
                    && (rec.hostOnion.isEmpty() || rec.hostFpr.isEmpty())) {
                return "该会话缺少群主邀请信息";
            }
            if (!"host".equals(kind) && !"join".equals(kind) && !"solo".equals(kind)) {
                return "暂不支持切换这种会话";
            }
            String name = Prefs.nickname(app);
            boolean bridge = Prefs.useBridge(app);
            String groupI2p = "";
            try {
                JSONObject cfg = new JSONObject(rec.configJson);
                bridge = cfg.optBoolean("useBridge", bridge);
                groupI2p = cfg.optString("groupI2p", "");
            } catch (Exception ignored) {}
            reset();
            final String targetOnion = rec.hostOnion;
            final String targetFpr = rec.hostFpr;
            final String targetName = name;
            final boolean targetBridge = bridge;
            final String targetI2p = groupI2p;
            postStartWhenTorStopped(() -> {
                if ("join".equals(kind)) {
                    startJoin(targetOnion, targetFpr, targetName, targetBridge, targetI2p);
                } else if ("host".equals(kind)) {
                    startHost(targetName, targetBridge);
                } else {
                    startSolo(targetName, targetBridge);
                }
            }, 20);
            return null;
        } catch (Throwable e) {
            Diag.log(app, "switch session: " + e);
            return "切换会话失败";
        }
    }

    /**
     * TorService 的 stopService/onDestroy 是异步的。切换会话时先让旧服务真正退出，
     * 再启动新会话，避免旧实例被 startForegroundService 复用而触发 5 秒超时。
     */
    private void postStartWhenTorStopped(final Runnable start, final int retries) {
        main.postDelayed(() -> {
            if (!"idle".equals(getStatus())) return;
            boolean busy = !TorService.STATUS_OFF.equals(TorService.getCurrentStatus())
                    || isSessionAlive();
            if (busy && retries > 0) {
                postStartWhenTorStopped(start, retries - 1);
            } else {
                start.run();
            }
        }, 300L);
    }

    public String startHost(String name, boolean useBridge) {
        Diag.log(app, "startHost bridge=" + useBridge);
        String myName = sanitizeName(name, null);
        synchronized (lock) {
            if (!"idle".equals(status)) return "请先重置会话";
            if (worker != null && worker.isAlive()) return "上一会话仍在结束，请稍候";
        }
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int localPort = ss.getLocalPort();
            ServerSocket inbox = new ServerSocket();
            inbox.setReuseAddress(true);
            inbox.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int inboxPort = inbox.getLocalPort();
            int syncPort = ensureSyncListener();
            writeTorrc(true, localPort, inboxPort, syncPort, useBridge);
            synchronized (lock) {
                stopRequested = false;
                mode = "host";
                sessionUseBridge = useBridge;
                groupKeyB64 = "";
                hostEventChain = null;
                hostEventEdPub = null;
                replicaPeerOnions.clear();
                replicaSyncGeneration++;
                error = null;
                inviteOnion = null;
                inviteFpr = null;
                inviteI2p = "";
                roster = "";
                messages.clear();
                members.clear();
                history.clear();
                dms.clear();
                dmMessages.clear();
                memberOnions.clear();
                extraContacts.clear();
                extraContactOnions.clear();
                memberAvatars.clear();
                extraContactAvatars.clear();
                memberI2p.clear();
                extraContactI2p.clear();
                outbox.clear();
                activeChat = "";
                peers.clear();
                clientPeer = null;
                serverSock = ss;
                inboxSock = inbox;
                status = "tor";
                loadLocalDmsLocked();
                loadExtraContactsLocked();
            }
            saveRole("host", myName, useBridge, null, null);
            if (!beginTor()) {
                closeQuietly(ss);
                closeQuietly(inbox);
                stopSyncListener();
                synchronized (lock) {
                    serverSock = null;
                    inboxSock = null;
                    status = "error";
                    error = torError == null ? "无法启动 Tor" : "Tor: " + torError;
                }
                postChanged();
                return null;
            }
            final long epoch = runEpoch.incrementAndGet();
            Thread t = new Thread(() -> runHost(ss, myName, epoch), "sc-host");
            synchronized (lock) { worker = t; }
            t.start();
            postChanged();
            return null;
        } catch (Throwable e) {
            Diag.log(app, "startHost EX " + Log.getStackTraceString(e));
            stopSyncListener();
            synchronized (lock) { status = "error"; error = safeMessage(e); }
            postChanged();
            return null;
        }
    }

    public String startJoin(String onion, String expectFpr, String name, boolean useBridge) {
        return startJoin(onion, expectFpr, name, useBridge, "");
    }

    public String startJoin(String onion, String expectFpr, String name, boolean useBridge,
                            String groupI2p) {
        Diag.log(app, "startJoin bridge=" + useBridge);
        String myName = sanitizeName(name, null);
        synchronized (lock) {
            if (!"idle".equals(status)) return "请先重置会话";
            if (worker != null && worker.isAlive()) return "上一会话仍在结束，请稍候";
        }
        try {
            ServerSocket inbox = new ServerSocket();
            inbox.setReuseAddress(true);
            inbox.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int inboxPort = inbox.getLocalPort();
            int syncPort = ensureSyncListener();
            writeTorrc(false, 0, inboxPort, syncPort, useBridge);
            synchronized (lock) {
                stopRequested = false;
                mode = "join";
                sessionUseBridge = useBridge;
                groupKeyB64 = loadGroupKey(expectFpr);
                hostEventEdPub = loadGroupPub(expectFpr);
                replicaPeerOnions.clear();
                replicaPeerOnions.putAll(loadReplicaPeers(expectFpr));
                replicaSyncGeneration++;
                error = null;
                inviteOnion = null;
                inviteFpr = null;
                inviteI2p = "";
                inviteI2p = I2pSam.sanitizeDestination(groupI2p);
                roster = "";
                messages.clear();
                members.clear();
                history.clear();
                dms.clear();
                dmMessages.clear();
                memberOnions.clear();
                extraContacts.clear();
                extraContactOnions.clear();
                memberAvatars.clear();
                extraContactAvatars.clear();
                memberI2p.clear();
                extraContactI2p.clear();
                outbox.clear();
                activeChat = "";
                peers.clear();
                clientPeer = null;
                serverSock = null;
                inboxSock = inbox;
                status = "tor";
                loadLocalDmsLocked();
                loadExtraContactsLocked();
            }
            saveRole("join", myName, useBridge, onion, expectFpr == null ? "" : expectFpr);
            String sessionFpr = expectFpr == null ? "" : expectFpr;
            if (!sessionFpr.isEmpty() && onion != null && !onion.isEmpty()) {
                registerActiveSession("join", "group:" + sessionFpr, "加密群聊",
                        "group:" + sessionFpr, onion, sessionFpr);
            }
            if (!beginTor()) {
                closeQuietly(inbox);
                stopSyncListener();
                synchronized (lock) {
                    inboxSock = null;
                    status = "error";
                    error = torError == null ? "无法启动 Tor" : "Tor: " + torError;
                }
                postChanged();
                return null;
            }
            final String target = onion;
            final String fpr = expectFpr == null ? "" : expectFpr;
            final String i2pTarget = inviteI2p;
            final long epoch = runEpoch.incrementAndGet();
            Thread t = new Thread(() -> runJoin(target, fpr, myName, i2pTarget, epoch), "sc-join");
            synchronized (lock) { worker = t; }
            t.start();
            postChanged();
            return null;
        } catch (Throwable e) {
            Diag.log(app, "startJoin EX " + Log.getStackTraceString(e));
            stopSyncListener();
            synchronized (lock) { status = "error"; error = safeMessage(e); }
            postChanged();
            return null;
        }
    }

    public String startSolo(String name, boolean useBridge) {
        Diag.log(app, "startSolo bridge=" + useBridge);
        String myName = sanitizeName(name, null);
        synchronized (lock) {
            if (!"idle".equals(status)) return "请先重置会话";
            if (worker != null && worker.isAlive()) return "上一会话仍在结束，请稍候";
        }
        try {
            ServerSocket inbox = new ServerSocket();
            inbox.setReuseAddress(true);
            inbox.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int inboxPort = inbox.getLocalPort();
            int syncPort = ensureSyncListener();
            writeTorrc(false, 0, inboxPort, syncPort, useBridge);
            synchronized (lock) {
                stopRequested = false;
                mode = "solo";
                sessionUseBridge = useBridge;
                groupKeyB64 = "";
                hostEventEdPub = null;
                replicaPeerOnions.clear();
                replicaSyncGeneration++;
                error = null;
                inviteOnion = null;
                inviteFpr = null;
                inviteI2p = "";
                roster = "";
                messages.clear();
                members.clear();
                memberOnions.clear();
                extraContacts.clear();
                extraContactOnions.clear();
                memberAvatars.clear();
                extraContactAvatars.clear();
                memberI2p.clear();
                extraContactI2p.clear();
                history.clear();
                dms.clear();
                dmMessages.clear();
                outbox.clear();
                activeChat = "";
                peers.clear();
                clientPeer = null;
                serverSock = null;
                inboxSock = inbox;
                status = "tor";
                loadLocalDmsLocked();
                loadContactsLocked();
            }
            saveRole("solo", myName, useBridge, null, null);
            if (!beginTor()) {
                closeQuietly(inbox);
                stopSyncListener();
                synchronized (lock) {
                    inboxSock = null;
                    status = "error";
                    error = torError == null ? "无法启动 Tor" : "Tor: " + torError;
                }
                postChanged();
                return null;
            }
            final long epoch = runEpoch.incrementAndGet();
            Thread t = new Thread(() -> runSolo(myName, epoch), "sc-solo");
            synchronized (lock) { worker = t; }
            t.start();
            postChanged();
            return null;
        } catch (Throwable e) {
            Diag.log(app, "startSolo EX " + Log.getStackTraceString(e));
            stopSyncListener();
            synchronized (lock) { status = "error"; error = safeMessage(e); }
            postChanged();
            return null;
        }
    }

    private void runSolo(String name, long epoch) {
        try {
            Identity identity = ProfileStore.loadOrCreateIdentity(profileDir);
            PreKeyStore store = ProfileStore.loadOrCreatePreKeys(profileDir, identity);
            synchronized (lock) {
                myId = Primitives.fingerprint(identity.edPub);
                myName = name;
            }
            startI2pEarly(store);
            waitAnyTransportReady(epoch);
            String selfOnion = torSocksPort > 0 ? readOnionHostname() : "";
            synchronized (lock) {
                myOnion = selfOnion;
                memberOnions.put(myId, selfOnion);
                if (!members.containsKey(myId)) members.put(myId, myName);
                inviteOnion = selfOnion;
                inviteFpr = myId;
                status = "waiting";
                rebuildRosterLocked();
            }
            registerActiveSession("solo", "solo:" + myId, "个人私聊节点",
                    "", selfOnion, myId);
            startBackgroundReplicaSyncLoop();
            startAuxThreads(store, epoch);
            Diag.log(app, "solo node ready " + selfOnion);
            postChanged();
            while (!stopRequested && runEpoch.get() == epoch) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        } catch (Throwable e) {
            Diag.log(app, "runSolo EX " + Log.getStackTraceString(e));
            if (!stopRequested && runEpoch.get() == epoch) setError(safeMessage(e));
        } finally {
            ServerSocket ib = null;
            synchronized (lock) {
                if (runEpoch.get() == epoch) {
                    ib = inboxSock;
                    inboxSock = null;
                }
            }
            closeQuietly(ib);
            main.post(() -> {
                if (runEpoch.get() == epoch) teardownTor();
                postChanged();
            });
        }
    }

    public String addContact(String name, String onion, String fpr) {
        return addContact(name, onion, fpr, "");
    }

    public String addContact(String name, String onion, String fpr, String i2p) {
        if (onion == null) onion = "";
        onion = onion.trim().toLowerCase(Locale.ROOT);
        if (!onion.endsWith(".onion") || onion.length() != 62) {
            return "请填写完整的 v3 .onion 地址";
        }
        String i2pRaw = i2p == null ? "" : i2p.trim();
        String i2pDest = I2pSam.sanitizeDestination(i2pRaw);
        if (!i2pRaw.isEmpty() && i2pDest.isEmpty()) return "I2P 地址格式无效";
        String id = normalizeFprInput(fpr);
        if (id == null) return "身份指纹格式：xxxx-xxxx-xxxx-xxxx";
        String nm = sanitizeName(name, shortId(id));
        synchronized (lock) {
            if (id.equals(myId)) return "这是你自己的名片";
            if ("host".equals(mode) || "join".equals(mode)) {
                // 群聊模式下添加的是独立联系人，绝不写进群成员/群名册
                extraContacts.put(id, nm);
                extraContactOnions.put(id, onion);
                if (!i2pDest.isEmpty()) extraContactI2p.put(id, i2pDest);
                saveContactsLocked();
            } else if ("solo".equals(mode)) {
                members.put(id, nm);
                memberOnions.put(id, onion);
                if (!i2pDest.isEmpty()) memberI2p.put(id, i2pDest);
                rebuildRosterLocked();
                saveContactsLocked();
            } else {
                return "请先开启私聊节点或加入群聊";
            }
            if (!dmMessages.containsKey(id)) dmMessages.put(id, new ArrayList<>());
        }
        postChanged();
        return null;
    }

    private static String normalizeFprInput(String s) {
        if (s == null) return null;
        String raw = s.trim().toLowerCase(Locale.ROOT).replace("-", "").replace(" ", "");
        if (!raw.matches("[a-z2-7]{16}")) return null;
        return raw.substring(0, 4) + "-" + raw.substring(4, 8) + "-"
                + raw.substring(8, 12) + "-" + raw.substring(12, 16);
    }

    private void loadContactsLocked() {
        JSONObject o = readJson(new File(filesDir, "private_contacts.json"));
        if (o == null) return;
        JSONArray ms = o.optJSONArray("contacts");
        if (ms == null) return;
        for (int i = 0; i < ms.length(); i++) {
            JSONObject m = ms.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id", "");
            if (id.isEmpty()) continue;
            members.put(id, m.optString("name", "联系人"));
            String on = m.optString("onion", "");
            if (!on.isEmpty()) memberOnions.put(id, on);
            String av = sanitizeAvatarSpec(m.optString("avatar", ""));
            if (!av.isEmpty()) memberAvatars.put(id, av);
            String i2p = I2pSam.sanitizeDestination(m.optString("i2p", ""));
            if (!i2p.isEmpty()) memberI2p.put(id, i2p);
        }
    }

    /** 群聊模式下加载独立私聊联系人（与群成员分开保存）。 */
    private void loadExtraContactsLocked() {
        extraContacts.clear();
        extraContactOnions.clear();
        extraContactAvatars.clear();
        extraContactI2p.clear();
        JSONObject o = readJson(new File(filesDir, "private_contacts.json"));
        if (o == null) return;
        JSONArray ms = o.optJSONArray("contacts");
        if (ms == null) return;
        for (int i = 0; i < ms.length(); i++) {
            JSONObject m = ms.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id", "");
            if (id.isEmpty() || id.equals(myId)) continue;
            extraContacts.put(id, m.optString("name", "联系人"));
            String on = m.optString("onion", "");
            if (!on.isEmpty()) extraContactOnions.put(id, on);
            String av = sanitizeAvatarSpec(m.optString("avatar", ""));
            if (!av.isEmpty()) extraContactAvatars.put(id, av);
            String i2p = I2pSam.sanitizeDestination(m.optString("i2p", ""));
            if (!i2p.isEmpty()) extraContactI2p.put(id, i2p);
        }
    }

    private void saveContactsLocked() {
        try {
            JSONObject o = new JSONObject();
            JSONArray arr = new JSONArray();
            boolean groupMode = "host".equals(mode) || "join".equals(mode);
            Map<String, String> src = groupMode ? extraContacts : members;
            Map<String, String> srcOnions = groupMode ? extraContactOnions : memberOnions;
            Map<String, String> srcAvatars = groupMode ? extraContactAvatars : memberAvatars;
            Map<String, String> srcI2p = groupMode ? extraContactI2p : memberI2p;
            for (Map.Entry<String, String> e : src.entrySet()) {
                JSONObject m = new JSONObject();
                m.put("id", e.getKey());
                m.put("name", e.getValue());
                String on = srcOnions.get(e.getKey());
                m.put("onion", on == null ? "" : on);
                String av = srcAvatars.get(e.getKey());
                m.put("avatar", av == null ? "" : av);
                String i2p = srcI2p.get(e.getKey());
                m.put("i2p", i2p == null ? "" : i2p);
                arr.put(m);
            }
            o.put("contacts", arr);
            writeJson(new File(filesDir, "private_contacts.json"), o);
        } catch (Throwable e) {
            Diag.log(app, "save contacts: " + e);
        }
    }

    public void reset() {
        stopAll();
        deleteQuietly(new File(filesDir, "group_role.json"));
        synchronized (lock) {
            status = "idle";
            mode = null;
            error = null;
            inviteOnion = null;
            inviteFpr = null;
            inviteI2p = "";
            roster = "";
            messages.clear();
            members.clear();
            history.clear();
            dms.clear();
            dmMessages.clear();
            memberOnions.clear();
            extraContacts.clear();
            extraContactOnions.clear();
            memberAvatars.clear();
            extraContactAvatars.clear();
            memberI2p.clear();
            extraContactI2p.clear();
            myI2pDest = "";
            myI2pB32 = "";
            i2pStatus = "未启用";
            activeChat = "";
            myName = "";
            myId = "";
        }
        clearActiveSessionRegistry();
        postChanged();
    }

    /** Activity 销毁时调用：停止会话但保留角色文件，下次启动自动恢复。 */
    public void shutdown() {
        stopAll();
        synchronized (lock) {
            status = "idle";
            error = null;
        }
        postChanged();
    }

    private void stopAll() {
        // 让旧 worker 的延迟清理失效，避免它把刚启动的新会话 Tor 服务拆掉。
        runEpoch.incrementAndGet();
        synchronized (lock) { stopRequested = true; }
        synchronized (outboxWake) { outboxWake.notifyAll(); }
        Peer cp;
        ServerSocket ss;
        ServerSocket inbox;
        Thread w;
        List<Peer> plist;
        List<DmLink> links;
        List<Peer> inboxPeers;
        I2pSam ip;
        synchronized (lock) {
            cp = clientPeer;
            clientPeer = null;
            ss = serverSock;
            serverSock = null;
            inbox = inboxSock;
            inboxSock = null;
            w = worker;
            worker = null;
            plist = new ArrayList<>(peers);
            peers.clear();
            links = new ArrayList<>(dmLinks.values());
            dmLinks.clear();
            inboxPeers = new ArrayList<>(inboxDmPeers);
            inboxDmPeers.clear();
            ip = i2pClient;
            i2pClient = null;
            i2pGeneration++;
            i2pStarting = false;
            activeStore = null;
            i2pStatus = "未启用";
            myI2pDest = "";
            myI2pB32 = "";
        }
        if (cp != null) cp.close();
        closeQuietly(ss);
        closeQuietly(inbox);
        if (ip != null) ip.close();
        if (i2pRouterStarted) {
            i2pRouterStarted = false;
            stopI2pRouterAsync();
        }
        for (Peer p : plist) p.close();
        for (DmLink link : links) link.peer.close();
        for (Peer p : inboxPeers) p.close();
        CountDownLatch latch = torLatch;
        if (latch != null) latch.countDown();
        stopSyncListener();
        teardownTor();
        if (w != null) w.interrupt();
    }

    // ---- 群主 ----

    private void runHost(ServerSocket ss, String hostName, long epoch) {
        try {
            Identity identity = ProfileStore.loadOrCreateIdentity(profileDir);
            PreKeyStore store = ProfileStore.loadOrCreatePreKeys(profileDir, identity);
            String hostFpr = Primitives.fingerprint(identity.edPub);
            eventSigningSeed = identity.edSeed;
            hostEventEdPub = identity.edPub.clone();
            hostEventChain = null;
            // 先加载群状态，I2P 可以与 Tor 引导并行；I2P 入站需要成员表已有内容。
            loadHostState(hostFpr, hostName);
            startI2pEarly(store);
            waitAnyTransportReady(epoch);
            Diag.log(app, "host tor ready");
            String onion = "";
            if (torSocksPort > 0) {
                File hostFile = new File(hsDir, "hostname");
                long deadline = System.currentTimeMillis() + 30000;
                while (System.currentTimeMillis() < deadline && !stopRequested) {
                    if (hostFile.exists()) {
                        String s = readText(hostFile).trim();
                        if (s.endsWith(".onion")) {
                            onion = s;
                            break;
                        }
                    }
                    Thread.sleep(100);
                }
            }
            if (stopRequested) return;
            synchronized (lock) { myOnion = onion; }
            synchronized (lock) {
                memberOnions.put(hostFpr, onion);
                inviteOnion = onion;
                inviteFpr = hostFpr;
                status = "waiting";
            }
            backfillHostHistoryEvents(hostFpr);
            registerActiveSession("host", "group:" + hostFpr, "我的群聊",
                    "group:" + hostFpr, onion, hostFpr);
            startBackgroundReplicaSyncLoop();
            startAuxThreads(store, epoch);
            Diag.log(app, "group host ready " + onion);
            postChanged();

            ss.setSoTimeout(500);
            while (!stopRequested && runEpoch.get() == epoch) {
                Socket s;
                try {
                    s = ss.accept();
                } catch (SocketTimeoutException te) {
                    continue;
                }
                if (s == null) continue;
                final Socket accepted = s;
                Thread t = new Thread(() -> handlePeer(accepted, store, hostFpr), "sc-peer");
                t.start();
            }
        } catch (Throwable e) {
            Diag.log(app, "runHost EX " + Log.getStackTraceString(e));
            if (!stopRequested && runEpoch.get() == epoch) setError(safeMessage(e));
        } finally {
            if (runEpoch.get() == epoch) closePeers();
            closeQuietly(ss);
            main.post(() -> {
                if (runEpoch.get() == epoch) teardownTor();
                postChanged();
            });
        }
    }

    private void handlePeer(Socket s, PreKeyStore store, String hostFpr) {
        Peer p = new Peer();
        p.sock = s;
        try {
            s.setSoTimeout(0);
            p.reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            p.out = s.getOutputStream();

            JSONObject bundle;
            synchronized (store) {
                bundle = store.bundle();
            }
            JSONObject hello = new JSONObject();
            hello.put("type", "bundle");
            hello.put("bundle", bundle);
            p.sendRaw(hello.toString());

            String line = p.reader.readLine();
            if (line == null) throw new Exception("对方没有完成握手");
            JSONObject initMsg = new JSONObject(line);
            byte[][] ik = Identity.parsePublic(initMsg.getJSONObject("identity"));
            p.id = Primitives.fingerprint(ik[1]);

            Session.AcceptResult ar;
            synchronized (store) {
                ar = Session.acceptInit(store, initMsg);
                while (store.opks.size() < PreKeyStore.OPK_POOL) store.newOpk();
                ProfileStore.savePreKeys(profileDir, store);
            }
            p.session = ar.session;
            if (ar.firstPlaintext.length > 0) {
                handleHostPlain(p, new String(ar.firstPlaintext, StandardCharsets.UTF_8), hostFpr);
            }
            while (!stopRequested && p.open) {
                String msgLine = p.reader.readLine();
                if (msgLine == null) break;
                JSONObject env;
                try {
                    env = new JSONObject(msgLine);
                } catch (Exception e) {
                    continue;
                }
                if (!"msg".equals(env.optString("type"))) continue;
                String plain;
                try {
                    synchronized (p.cryptoLock) {
                        plain = p.session.decryptText(env);
                    }
                } catch (Exception e) {
                    continue;
                }
                handleHostPlain(p, plain, hostFpr);
            }
        } catch (Throwable e) {
            Diag.log(app, "peer ended: " + safeMessage(e));
        } finally {
            p.close();
            boolean removed = false;
            synchronized (lock) {
                removed = peers.remove(p);
            }
            if (removed) postChanged();
        }
    }

    private void handleHostPlain(Peer p, String plain, String hostFpr) {
        JSONObject js = parseInner(plain);
        if (js == null) {
            if (p.name != null && !plain.isEmpty()) {
                hostAcceptChat(p, plain);
            }
            return;
        }
        String kind = js.optString("kind");
        if ("join".equals(kind)) {
            String given = js.optString("name", "");
            String joinerOnion = js.optString("onion", "");
            String joinerI2p = I2pSam.sanitizeDestination(js.optString("i2p", ""));
            boolean hasAvatarField = js.has("avatar");
            String joinerAvatar = sanitizeAvatarSpec(js.optString("avatar", ""));
            synchronized (lock) {
                boolean isNew = !members.containsKey(p.id);
                String oldName = members.get(p.id);
                String assigned = sanitizeName(given, shortId(p.id));
                if (assigned.isEmpty()) assigned = "成员-" + shortId(p.id);
                members.put(p.id, assigned);
                if (!joinerOnion.isEmpty()) memberOnions.put(p.id, joinerOnion);
                if (!joinerI2p.isEmpty()) memberI2p.put(p.id, joinerI2p);
                if (hasAvatarField) {
                    if (!joinerAvatar.isEmpty()) memberAvatars.put(p.id, joinerAvatar);
                    else memberAvatars.remove(p.id);
                }
                p.name = assigned;
                rebuildRosterLocked();
                // 去掉同一身份的旧连接
                List<Peer> oldOnes = new ArrayList<>();
                for (Peer other : peers) {
                    if (other != p && p.id.equals(other.id)) oldOnes.add(other);
                }
                for (Peer other : oldOnes) {
                    peers.remove(other);
                    other.close();
                }
                if (!peers.contains(p)) peers.add(p);
                if (isNew) {
                    addSystemLocked(assigned + " 加入群组");
                } else if (oldName != null && !oldName.equals(assigned)) {
                    addSystemLocked(oldName + " 改名为 " + assigned);
                }
            }
            try {
                p.sendText(buildWelcome(p.id).toString());
            } catch (Exception e) {
                p.close();
            }
            broadcastRoster();
            saveHostState();
            postChanged();
        } else if ("profile".equals(kind)) {
            if (p.name == null) return;
            boolean hasAvatar = js.has("avatar");
            String avatar = sanitizeAvatarSpec(js.optString("avatar", ""));
            String profileI2p = I2pSam.sanitizeDestination(js.optString("i2p", ""));
            synchronized (lock) {
                if (js.has("name")) {
                    String nm = sanitizeName(js.optString("name", ""), shortId(p.id));
                    if (!nm.isEmpty()) {
                        members.put(p.id, nm);
                        p.name = nm;
                    }
                }
                if (hasAvatar) {
                    if (!avatar.isEmpty()) memberAvatars.put(p.id, avatar);
                    else memberAvatars.remove(p.id);
                }
                if (!profileI2p.isEmpty()) memberI2p.put(p.id, profileI2p);
            }
            broadcastRoster();
            saveHostState();
            postChanged();
        } else if ("chat".equals(kind)) {
            if (p.name == null) return;
            String text = js.optString("text", "");
            if (!text.isEmpty()) hostAcceptChat(p, text);
        } else if ("dm".equals(kind)) {
            if (p.name == null) return;
            hostHandleDm(p, js);
        }
    }

    private void hostAcceptChat(Peer p, String text) {
        long ts = System.currentTimeMillis();
        String msgId = newId();
        JSONObject out = new JSONObject();
        try {
            out.put("sc", 1);
            out.put("kind", "chat");
            out.put("from", p.name);
            out.put("fromId", p.id);
            out.put("text", text);
            out.put("ts", ts);
            out.put("id", msgId);
        } catch (Exception ignored) {}
        String nKey;
        String nTitle;
        synchronized (lock) {
            history.add(new Entry("chat", p.name, p.id, text, ts, msgId, false));
            trimHistoryLocked();
            addGroupMessageLocked(new Message("in", p.name, p.id, text, ts, msgId, false));
            nKey = "group:" + (inviteFpr == null ? "" : inviteFpr);
            nTitle = groupTitleLocked();
        }
        saveHostState();
        broadcast(out.toString(), p);
        notifyIncoming(nKey, nTitle, (p.name == null ? "成员" : p.name) + ": " + text, ts);
        postChanged();
    }

    private void hostHandleDm(Peer p, JSONObject js) {
        String target = js.optString("to", "");
        String text = js.optString("text", "");
        if (target.isEmpty() || text.isEmpty() || target.equals(p.id)) return;
        if (!members.containsKey(target)) return;
        long ts = js.optLong("ts", System.currentTimeMillis());
        String msgId = js.optString("id", "");
        if (msgId == null || msgId.isEmpty()) msgId = newId();
        DmEntry d = new DmEntry(p.name, p.id, target, text, ts);
        String nTitle = null;
        boolean addedHostDm = false;
        synchronized (lock) {
            dms.add(d);
            trimDmsLocked();
            if (target.equals(myId)) {
                addedHostDm = addDmMessageLocked(p.id, "in", p.id, p.name, text, ts,
                        msgId, false);
                saveLocalDmsLocked();
                String nm = members.get(p.id);
                nTitle = (nm == null || nm.isEmpty()) ? p.name : nm;
            }
        }
        saveHostState();
        if (nTitle != null && addedHostDm) notifyIncoming(p.id, nTitle, text, ts);
        if (!target.equals(myId)) {
            String fromOnion;
            String fromI2p;
            synchronized (lock) {
                fromOnion = memberOnions.get(p.id);
                fromI2p = memberI2p.get(p.id);
            }
            JSONObject out = new JSONObject();
            try {
                out.put("sc", 1);
                out.put("kind", "dm");
                out.put("from", p.name);
                out.put("fromId", p.id);
                out.put("fromOnion", fromOnion == null ? "" : fromOnion);
                out.put("fromI2p", fromI2p == null ? "" : fromI2p);
                out.put("to", target);
                out.put("text", text);
                out.put("ts", ts);
                out.put("id", msgId);
            } catch (Exception ignored) {}
            sendToMember(target, out.toString());
        }
        postChanged();
    }

    private void loadHostState(String hostFpr, String hostName) throws Exception {
        JSONObject o = readJson(new File(filesDir, "group_host.json"));
        synchronized (lock) {
            members.clear();
            history.clear();
            messages.clear();
            dms.clear();
            memberOnions.clear();
            memberI2p.clear();
            memberAvatars.clear();
            groupKeyB64 = unprotectGroupKey(o == null ? "" : o.optString("groupKey", ""));
            if (o != null) {
                JSONArray ms = o.optJSONArray("members");
                if (ms != null) {
                    for (int i = 0; i < ms.length(); i++) {
                        JSONObject m = ms.optJSONObject(i);
                        if (m != null) {
                            members.put(m.optString("id"), m.optString("name"));
                            String on = m.optString("onion", "");
                            if (!on.isEmpty()) memberOnions.put(m.optString("id"), on);
                            String i2p = I2pSam.sanitizeDestination(m.optString("i2p", ""));
                            if (!i2p.isEmpty()) memberI2p.put(m.optString("id"), i2p);
                            String av = sanitizeAvatarSpec(m.optString("avatar", ""));
                            if (!av.isEmpty()) memberAvatars.put(m.optString("id"), av);
                        }
                    }
                }
                JSONArray hs = o.optJSONArray("history");
                if (hs != null) {
                    for (int i = 0; i < hs.length(); i++) {
                        JSONObject h = hs.optJSONObject(i);
                        if (h == null) continue;
                        history.add(new Entry(
                                h.optString("kind", "chat"),
                                h.optString("from", ""),
                                h.optString("fromId", ""),
                                h.optString("text", ""),
                                h.optLong("ts", 0),
                                h.optString("id", null),
                                h.optBoolean("read", true)));
                    }
                }
                JSONArray da = o.optJSONArray("dms");
                if (da != null) {
                    for (int i = 0; i < da.length(); i++) {
                        JSONObject d = da.optJSONObject(i);
                        if (d == null) continue;
                        dms.add(new DmEntry(
                                d.optString("from", ""),
                                d.optString("fromId", ""),
                                d.optString("toId", ""),
                                d.optString("text", ""),
                                d.optLong("ts", 0)));
                    }
                }
            }
            members.put(hostFpr, hostName);
            myId = hostFpr;
            myName = hostName;
            rebuildRosterLocked();
            reconcileHostHistoryToCoreLocked(hostFpr, history);
            List<Entry> coreHistory = loadGroupHistoryFromCoreLocked(hostFpr);
            if (!coreHistory.isEmpty()) {
                history.clear();
                history.addAll(coreHistory);
            }
            for (Entry e : history) {
                messages.add(entryToMessage(e));
            }
            if (messages.size() > 400) {
                messages.subList(0, messages.size() - 400).clear();
            }
            if (groupKeyB64.isEmpty()) {
                groupKeyB64 = Primitives.b64e(Primitives.randomBytes(32));
            }
        }
        saveHostState();
    }

    // ---- 成员（客户端） ----

    private void runJoin(String onion, String expectFpr, String name, String groupI2p,
                         long epoch) {
        try {
            Identity identity = ProfileStore.loadOrCreateIdentity(profileDir);
            PreKeyStore store = ProfileStore.loadOrCreatePreKeys(profileDir, identity);
            myId = Primitives.fingerprint(identity.edPub);
            myName = name;
            synchronized (lock) {
                inviteFpr = expectFpr;
                inviteOnion = onion;
                inviteI2p = groupI2p == null ? "" : groupI2p;
                List<Entry> localHistory = loadGroupEntriesRawLocked(
                        "group:" + (expectFpr == null ? "" : expectFpr));
                if (!localHistory.isEmpty()) {
                    messages.clear();
                    for (Entry e : localHistory) messages.add(entryToMessage(e));
                    if (messages.size() > 400) {
                        messages.subList(0, messages.size() - 400).clear();
                    }
                }
            }
            startI2pEarly(store);
            waitAnyTransportReady(epoch);
            String selfOnion = torSocksPort > 0 ? readOnionHostname() : "";
            synchronized (lock) { myOnion = selfOnion; }
            startAuxThreads(store, epoch);
            startReplicaSyncLoop(expectFpr);
            startBackgroundReplicaSyncLoop();
            Diag.log(app, "join tor ready");
            boolean everConnected = false;
            long i2pWaitDeadline = System.currentTimeMillis() + 90000L;
            while (!stopRequested && runEpoch.get() == epoch) {
                synchronized (lock) {
                    status = everConnected ? "reconnecting" : "connecting";
                    error = null;
                }
                postChanged();
                Peer p = null;
                boolean waitingForI2p = false;
                try {
                    String currentI2p;
                    synchronized (lock) { currentI2p = inviteI2p; }
                    Socket s = connectGroupRetry(onion, currentI2p,
                            everConnected ? 0 : 120000);
                    if (stopRequested) {
                        closeQuietly(s);
                        break;
                    }
                    p = clientHandshake(s, expectFpr, identity, name, selfOnion);
                    synchronized (lock) {
                        clientPeer = p;
                        status = "connected";
                        inviteOnion = onion; // 成员也可以展示群二维码：指向群主邀请地址
                    }
                    everConnected = true;
                    Diag.log(app, "join connected");
                    postChanged();
                    clientReceiveLoop(p);
                } catch (Exception e) {
                    if (stopRequested) break;
                    Diag.log(app, "join attempt: " + Log.getStackTraceString(e));
                    if (!everConnected) {
                        boolean i2pStarting;
                        synchronized (lock) { i2pStarting = i2pClient == null; }
                        if (!groupI2p.isEmpty() && Prefs.i2pEnabled(app)
                                && i2pStarting
                                && System.currentTimeMillis() < i2pWaitDeadline) {
                            waitingForI2p = true;
                        } else {
                            setError(friendlyError(e));
                            break;
                        }
                    }
                } finally {
                    if (p != null) {
                        p.close();
                        synchronized (lock) {
                            if (clientPeer == p) clientPeer = null;
                        }
                    }
                }
                if (stopRequested) break;
                if (!everConnected && !waitingForI2p) break;
                synchronized (lock) {
                    if (!"error".equals(status)) status = "reconnecting";
                }
                postChanged();
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        } catch (Throwable e) {
            Diag.log(app, "runJoin EX " + Log.getStackTraceString(e));
            if (!stopRequested && runEpoch.get() == epoch) setError(safeMessage(e));
        } finally {
            Peer cp = null;
            synchronized (lock) {
                if (runEpoch.get() == epoch) {
                    cp = clientPeer;
                    clientPeer = null;
                }
            }
            if (cp != null) cp.close();
            main.post(() -> {
                if (runEpoch.get() == epoch) teardownTor();
                postChanged();
            });
        }
    }

    private TorSocksTransport getTorTransport() throws IOException {
        int port = torSocksPort;
        if (port <= 0 || port > 65535) throw new IOException("Tor SOCKS 端口未就绪");
        synchronized (lock) {
            if (torTransportClient == null || torTransportPort != port) {
                if (torTransportClient != null) {
                    try { torTransportClient.close(); } catch (Exception ignored) {}
                }
                torTransportClient = new TorSocksTransport("127.0.0.1", port);
                torTransportPort = port;
            }
            return torTransportClient;
        }
    }

    private int ensureSyncListener() throws IOException {
        SyncListener current = syncListener;
        if (current != null && current.isRunning()) return current.port();
        if (current != null) {
            try { current.close(); } catch (Exception ignored) {}
            syncListener = null;
        }
        if (coreDb == null) coreDb = new CommunityDatabase(app);
        SyncListener listener = new SyncListener(new DatabaseReplicaStore(coreDb), 0,
                this::syncGroupKeyFor);
        int port = listener.start();
        syncListener = listener;
        return port;
    }

    private void stopSyncListener() {
        SyncListener current = syncListener;
        syncListener = null;
        if (current != null) {
            try { current.close(); } catch (Exception ignored) {}
        }
    }

    private void startReplicaSyncLoop(String hostId) {
        final int generation = replicaSyncGeneration;
        new Thread(() -> {
            while (!stopRequested && generation == replicaSyncGeneration
                    && "join".equals(mode)) {
                startReplicaPullAfterWelcome();
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "sc-replica-sync").start();
    }

    /**
     * 在 Tor 会话运行期间，顺带为所有已保存的加入群执行副本拉取。
     * 当前活动群仍走自己的实时路径，这里只补非活动会话的数据库副本。
     */
    private void startBackgroundReplicaSyncLoop() {
        final int generation = replicaSyncGeneration;
        new Thread(() -> {
            while (!stopRequested && generation == replicaSyncGeneration) {
                try {
                    pullInactiveJoinSessions();
                } catch (Throwable e) {
                    Diag.log(app, "background replica sync: " + safeMessage(e));
                }
                try {
                    Thread.sleep(30000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "sc-replica-background").start();
    }

    private void pullInactiveJoinSessions() {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            if (sessionRegistry == null) sessionRegistry = new SessionRegistry(coreDb);
            boolean currentJoin;
            String currentHost;
            synchronized (lock) {
                currentJoin = "join".equals(mode);
                currentHost = inviteFpr;
            }
            List<SessionRecord> all = sessionRegistry.listAll();
            for (SessionRecord rec : all) {
                if (stopRequested) break;
                if (rec == null || !"join".equals(rec.kind)
                        || rec.hostFpr.isEmpty() || rec.hostOnion.isEmpty()) continue;
                if (currentJoin && rec.hostFpr.equals(currentHost)) continue;
                String keyB64 = loadGroupKey(rec.hostFpr);
                if (keyB64 == null || keyB64.isEmpty()) continue;
                byte[] key;
                try {
                    key = Primitives.b64d(keyB64);
                } catch (Exception e) {
                    continue;
                }
                byte[] hostPub = loadGroupPub(rec.hostFpr);
                if (key == null || key.length != 32 || hostPub == null) continue;
                pullBackgroundSession(rec, key, hostPub);
            }
        } catch (Throwable e) {
            Diag.log(app, "inactive replica sessions: " + safeMessage(e));
        }
    }

    private void pullBackgroundSession(SessionRecord rec, byte[] key, byte[] hostPub) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            String groupId = "group:" + rec.hostFpr;
            ReplicaEventStore store = new DatabaseReplicaStore(coreDb);
            SyncCursorStore cursors = new DatabaseSyncCursorStore(coreDb);
            AuthorKeyProvider keys = (gid, authorId) ->
                    rec.hostFpr.equals(authorId) ? hostPub : null;
            EventValidator validator = new Ed25519EventValidator(keys);
            Map<String, Transport> transports = new LinkedHashMap<>();
            transports.put("tor", getTorTransport());
            SyncGroupKeyProvider clientKeys = gid ->
                    groupId.equals(gid) ? key : null;
            TransportSyncRuntime runtime = new TransportSyncRuntime(
                    store, cursors, validator, transports, clientKeys);
            List<ReplicaSyncPeer> peers = new ArrayList<>();
            peers.add(new ReplicaSyncPeer(rec.hostFpr, groupId,
                    java.util.Collections.singletonList(
                            new Endpoint("tor", rec.hostOnion, SYNC_PORT, 100, 0))));
            String selfId = getMyId();
            Map<String, String> roster = loadReplicaPeers(rec.hostFpr);
            for (Map.Entry<String, String> p : roster.entrySet()) {
                String id = p.getKey();
                String onion = p.getValue();
                if (id == null || id.isEmpty() || id.equals(rec.hostFpr)
                        || id.equals(selfId) || onion == null || onion.isEmpty()) continue;
                peers.add(new ReplicaSyncPeer(rec.hostFpr + "@" + id, groupId,
                        java.util.Collections.singletonList(
                                new Endpoint("tor", onion, SYNC_PORT, 100, 0))));
            }
            int ok = 0;
            for (ReplicaSyncPeer peer : peers) {
                if (stopRequested) break;
                try {
                    runtime.pullFromPeer(peer, 64, 8);
                    ok++;
                } catch (Throwable e) {
                    Diag.log(app, "background pull " + peer.sourceId + ": "
                            + safeMessage(e));
                }
            }
            projectHostEventsToDatabase(groupId, key, rec.hostFpr, hostPub, rec.title);
            Diag.log(app, "background replica sync group=" + groupId + " peers=" + ok
                    + "/" + peers.size());
        } catch (Throwable e) {
            Diag.log(app, "background session " + rec.hostFpr + ": " + safeMessage(e));
        }
    }

    private void projectHostEventsToDatabase(String groupId, byte[] key, String hostId,
                                             byte[] hostPub, String title) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            List<Event> events = coreDb.latestEvents(groupId, hostId, 400);
            if (events.isEmpty()) return;
            String selfId = getMyId();
            SQLiteDatabase db = coreDb.getWritableDatabase();
            boolean changed = false;
            for (Event ev : events) {
                if (!Event.TYPE_MESSAGE.equals(ev.type)) continue;
                if (!Primitives.ed25519Verify(hostPub, ev.signingMaterial(), ev.signature)) {
                    continue;
                }
                GroupMessage gm;
                try {
                    gm = GroupMessageCrypto.decryptMessage(key, groupId, ev.payload);
                } catch (Throwable e) {
                    continue;
                }
                if (messageIdExistsInCoreLocked(gm.msgId)) continue;
                String dir = "sys".equals(gm.dir) ? "sys"
                        : (selfId != null && selfId.equals(gm.fromId) ? "out" : "in");
                ContentValues v = new ContentValues();
                v.put("id", gm.msgId);
                v.put("conversation_key", groupId);
                v.put("conversation_type", "group");
                v.put("direction", dir);
                v.put("author_id", gm.fromId);
                v.put("author_name", gm.from);
                v.put("recipient_id", "");
                v.put("text", gm.text);
                v.put("timestamp", gm.ts);
                v.put("read_flag", "in".equals(dir) ? 0 : 1);
                v.put("imported_at", System.currentTimeMillis());
                if (db.insertWithOnConflict("live_messages", null, v,
                        SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                    changed = true;
                    try {
                        long now = System.currentTimeMillis();
                        if (!"sys".equals(dir)
                                && (selfId == null || !selfId.equals(gm.fromId))
                                && gm.ts > now - 5L * 60L * 1000L) {
                            Notifier.show(app, groupId,
                                    title == null || title.isEmpty() ? "加密群聊" : title,
                                    gm.text, gm.ts);
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (changed) {
                ContentValues cv = new ContentValues();
                cv.put("id", groupId);
                cv.put("community_id", "");
                cv.put("group_id", groupId);
                cv.put("type", "group");
                cv.put("peer_id", "");
                cv.put("title", title == null || title.isEmpty() ? "加密群聊" : title);
                cv.put("legacy_key", groupId);
                cv.put("created_at", System.currentTimeMillis());
                cv.put("updated_at", System.currentTimeMillis());
                db.insertWithOnConflict("conversations", null, cv,
                        SQLiteDatabase.CONFLICT_IGNORE);
            }
        } catch (Throwable e) {
            Diag.log(app, "background project: " + safeMessage(e));
        }
    }

    private void startReplicaPullAfterWelcome() {
        final String hostId;
        final String hostOnion;
        final byte[] key;
        final byte[] hostPub;
        final String selfId;
        final Map<String, String> peerOnions;
        synchronized (lock) {
            if (!"join".equals(mode) || replicaPullRunning) return;
            if (groupKeyB64 == null || groupKeyB64.isEmpty()
                    || inviteFpr == null || inviteFpr.isEmpty()
                    || inviteOnion == null || inviteOnion.isEmpty()
                    || hostEventEdPub == null) return;
            byte[] decoded;
            try {
                decoded = Primitives.b64d(groupKeyB64);
            } catch (Exception e) {
                return;
            }
            if (decoded == null || decoded.length != 32) return;
            hostId = inviteFpr;
            hostOnion = inviteOnion;
            key = decoded;
            hostPub = hostEventEdPub.clone();
            selfId = myId;
            peerOnions = new LinkedHashMap<>(replicaPeerOnions);
        }
        replicaPullRunning = true;
        new Thread(() -> {
            try {
                pullReplicaEvents(hostId, hostOnion, key, hostPub, selfId, peerOnions);
            } finally {
                replicaPullRunning = false;
            }
        }, "sc-replica-pull").start();
    }

    private void pullReplicaEvents(String hostId, String hostOnion, byte[] key, byte[] hostPub,
                                   String selfId, Map<String, String> peerOnions) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            String groupId = "group:" + hostId;
            ReplicaEventStore store = new DatabaseReplicaStore(coreDb);
            SyncCursorStore cursors = new DatabaseSyncCursorStore(coreDb);
            AuthorKeyProvider keys = (gid, authorId) ->
                    hostId.equals(authorId) ? hostPub : null;
            EventValidator validator = new Ed25519EventValidator(keys);
            Map<String, Transport> transports = new LinkedHashMap<>();
            transports.put("tor", getTorTransport());
            SyncGroupKeyProvider clientKeys = gid ->
                    groupId.equals(gid) ? key : null;
            TransportSyncRuntime runtime = new TransportSyncRuntime(
                    store, cursors, validator, transports, clientKeys);
            List<ReplicaSyncPeer> peers = new ArrayList<>();
            peers.add(new ReplicaSyncPeer(hostId, groupId,
                    java.util.Collections.singletonList(
                            new Endpoint("tor", hostOnion, SYNC_PORT, 100, 0))));
            if (peerOnions != null) {
                for (Map.Entry<String, String> p : peerOnions.entrySet()) {
                    String id = p.getKey();
                    String onion = p.getValue();
                    if (id == null || id.isEmpty() || id.equals(hostId) || id.equals(selfId)
                            || onion == null || onion.isEmpty()) continue;
                    peers.add(new ReplicaSyncPeer(hostId + "@" + id, groupId,
                            java.util.Collections.singletonList(
                                    new Endpoint("tor", onion, SYNC_PORT, 100, 0))));
                }
            }
            int ok = 0;
            for (ReplicaSyncPeer peer : peers) {
                try {
                    runtime.pullFromPeer(peer, 64, 8);
                    ok++;
                } catch (Throwable e) {
                    Diag.log(app, "replica pull peer " + peer.sourceId + ": "
                            + safeMessage(e));
                }
            }
            projectHostEventsToMessages(groupId, key, hostId, hostPub);
            Diag.log(app, "replica pull ok group=" + groupId + " peers=" + ok
                    + "/" + peers.size());
        } catch (Throwable e) {
            Diag.log(app, "replica pull: " + safeMessage(e));
        }
    }

    private void projectHostEventsToMessages(String groupId, byte[] key,
                                             String hostId, byte[] hostPub) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            List<Event> events = coreDb.latestEvents(groupId, hostId, 400);
            if (events.isEmpty()) return;
            boolean changed = false;
            synchronized (lock) {
                if (!"join".equals(mode) || inviteFpr == null || !inviteFpr.equals(hostId)) {
                    return;
                }
                for (Event ev : events) {
                    if (!Event.TYPE_MESSAGE.equals(ev.type)) continue;
                    if (!Primitives.ed25519Verify(hostPub, ev.signingMaterial(), ev.signature)) {
                        continue;
                    }
                    GroupMessage gm;
                    try {
                        gm = GroupMessageCrypto.decryptMessage(key, groupId, ev.payload);
                    } catch (Throwable e) {
                        continue;
                    }
                    if (hasMessageIdLocked(gm.msgId) || messageIdExistsInCoreLocked(gm.msgId)) {
                        continue;
                    }
                    String dir = "sys".equals(gm.dir) ? "sys"
                            : (myId != null && myId.equals(gm.fromId) ? "out" : "in");
                    addGroupMessageLocked(new Message(dir, gm.from, gm.fromId, gm.text,
                            gm.ts, gm.msgId, !"in".equals(dir)));
                    changed = true;
                }
            }
            if (changed) postChanged();
        } catch (Throwable e) {
            Diag.log(app, "project host events: " + safeMessage(e));
        }
    }

    private boolean hasMessageIdLocked(String id) {
        if (id == null || id.isEmpty()) return false;
        for (Message m : messages) {
            if (id.equals(m.id)) return true;
        }
        return false;
    }

    private boolean messageIdExistsInCoreLocked(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            try (Cursor c = coreDb.getReadableDatabase().rawQuery(
                    "SELECT 1 FROM all_messages WHERE id=? LIMIT 1", new String[]{id})) {
                return c.moveToFirst();
            }
        } catch (Throwable e) {
            return false;
        }
    }

    private Socket connectRetry(String onion, long maxMillis) throws Exception {
        long deadline = maxMillis > 0 ? System.currentTimeMillis() + maxMillis : 0;
        Exception last = null;
        while (!stopRequested) {
            try {
                return getTorTransport().dial(
                        new Endpoint("tor", onion, ONION_PORT, 100, 0), DM_CONNECT_TIMEOUT_MS);
            } catch (IOException e) {
                last = e;
                if (maxMillis > 0 && System.currentTimeMillis() > deadline) break;
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        throw last == null ? new Exception("连接已取消") : last;
    }

    private Peer clientHandshake(Socket s, String expectFpr, Identity identity, String name, String selfOnion)
            throws Exception {
        Peer p = new Peer();
        p.sock = s;
        s.setSoTimeout(0);
        p.reader = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        p.out = s.getOutputStream();
        p.id = Primitives.fingerprint(identity.edPub);
        p.name = name;

        String line = p.reader.readLine();
        if (line == null) throw new Exception("对方没有发来预密钥包");
        JSONObject hello = new JSONObject(line);
        if (!"bundle".equals(hello.optString("type"))) throw new Exception("对方没有发来预密钥包");
        JSONObject bundle = hello.getJSONObject("bundle");
        PreKeyStore.ParsedBundle parsed = PreKeyStore.verifyBundle(bundle);
        String fpr = Primitives.fingerprint(parsed.ikEd);
        if (!expectFpr.isEmpty()
                && !normalizeFpr(expectFpr).equals(normalizeFpr(fpr))) {
            throw new Exception("身份指纹不匹配：期望 " + expectFpr + "，实际 " + fpr);
        }
        Session.InitResult ir = Session.buildInit(identity, bundle, new byte[0]);
        p.session = ir.session;
        synchronized (lock) {
            inviteFpr = fpr;
            hostEventEdPub = parsed.ikEd == null ? null : parsed.ikEd.clone();
        }
        saveGroupPub(fpr, parsed.ikEd);
        p.sendRaw(ir.initMessage.toString());
        JSONObject join = new JSONObject();
        join.put("sc", 1);
        join.put("kind", "join");
        join.put("name", name);
        join.put("onion", selfOnion == null ? "" : selfOnion);
        join.put("i2p", myI2pDest == null ? "" : myI2pDest);
        join.put("avatar", myAvatarSpec == null ? "" : myAvatarSpec);
        p.sendText(join.toString());
        return p;
    }

    private void clientReceiveLoop(Peer p) throws Exception {
        while (!stopRequested && p.open) {
            String line = p.reader.readLine();
            if (line == null) break;
            JSONObject env;
            try {
                env = new JSONObject(line);
            } catch (Exception e) {
                continue;
            }
            if (!"msg".equals(env.optString("type"))) continue;
            String plain;
            try {
                synchronized (p.cryptoLock) {
                    plain = p.session.decryptText(env);
                }
            } catch (Exception e) {
                continue;
            }
            handleClientPlain(plain);
        }
    }

    private void handleClientPlain(String plain) {
        JSONObject js = parseInner(plain);
        if (js == null) {
            if (!plain.isEmpty()) {
                String nKey;
                String nTitle;
                synchronized (lock) {
                    addGroupMessageLocked(new Message("in", "群主", inviteFpr, plain,
                            System.currentTimeMillis(), newId(), false));
                    nKey = "group:" + (inviteFpr == null ? "" : inviteFpr);
                    nTitle = groupTitleLocked();
                }
                notifyIncoming(nKey, nTitle, plain);
                postChanged();
            }
            return;
        }
        String kind = js.optString("kind");
        if ("welcome".equals(kind)) {
            JSONObject finalJs = js;
            synchronized (lock) {
                String you = finalJs.optString("you", myId);
                if (!you.isEmpty()) myId = you;
                members.clear();
                memberOnions.clear();
                memberI2p.clear();
                memberAvatars.clear();
                JSONArray ms = finalJs.optJSONArray("members");
                if (ms != null) {
                    for (int i = 0; i < ms.length(); i++) {
                        JSONObject m = ms.optJSONObject(i);
                        if (m != null) {
                            members.put(m.optString("id"), m.optString("name"));
                            String on = m.optString("onion", "");
                            if (!on.isEmpty()) memberOnions.put(m.optString("id"), on);
                            String i2p = I2pSam.sanitizeDestination(m.optString("i2p", ""));
                            if (!i2p.isEmpty()) memberI2p.put(m.optString("id"), i2p);
                            String av = sanitizeAvatarSpec(m.optString("avatar", ""));
                            if (!av.isEmpty()) memberAvatars.put(m.optString("id"), av);
                        }
                    }
                }
                if (!myOnion.isEmpty()) memberOnions.put(myId, myOnion);
                if (myId != null && !myId.isEmpty() && myAvatarSpec != null && !myAvatarSpec.isEmpty()) {
                    memberAvatars.put(myId, myAvatarSpec);
                }
                String gk = finalJs.optString("groupKey", "");
                if (!gk.isEmpty()) {
                    try {
                        if (Primitives.b64d(gk).length == 32) {
                            groupKeyB64 = gk;
                            saveGroupKey(inviteFpr == null ? "" : inviteFpr, gk);
                        }
                    } catch (Exception ignored) {}
                }
                String hostI2p = I2pSam.sanitizeDestination(finalJs.optString("hostI2p", ""));
                if (!hostI2p.isEmpty()) {
                    inviteI2p = hostI2p;
                    if (inviteFpr != null && !inviteFpr.isEmpty()) {
                        memberI2p.put(inviteFpr, hostI2p);
                    }
                    saveRole("join", myName, sessionUseBridge, inviteOnion, inviteFpr);
                }
                replicaPeerOnions.clear();
                replicaPeerOnions.putAll(memberOnions);
                saveReplicaPeers(inviteFpr == null ? "" : inviteFpr);
                messages.clear();
                java.util.List<Entry> welcomeEntries = new ArrayList<>();
                JSONArray hs = finalJs.optJSONArray("history");
                if (hs != null) {
                    for (int i = 0; i < hs.length(); i++) {
                        JSONObject h = hs.optJSONObject(i);
                        if (h == null) continue;
                        Entry historyEntry = new Entry(
                                h.optString("kind", "chat"),
                                h.optString("from", ""),
                                h.optString("fromId", ""),
                                h.optString("text", ""),
                                h.optLong("ts", 0),
                                h.optString("id", null),
                                true);
                        welcomeEntries.add(historyEntry);
                        messages.add(entryToMessage(historyEntry));
                    }
                }
                if (messages.size() > 400) {
                    messages.subList(0, messages.size() - 400).clear();
                }
                if (!welcomeEntries.isEmpty()) {
                    recordGroupEntriesToCoreLocked(
                            "group:" + (inviteFpr == null ? "" : inviteFpr),
                            groupTitleLocked(), myId, welcomeEntries);
                }
                JSONArray dmArr = finalJs.optJSONArray("dms");
                if (dmArr != null) {
                    for (int i = 0; i < dmArr.length(); i++) {
                        JSONObject d = dmArr.optJSONObject(i);
                        if (d == null) continue;
                        String fid = d.optString("fromId", "");
                        String tid = d.optString("toId", "");
                        String peer = myId.equals(fid) ? tid : fid;
                        if (peer.isEmpty()) continue;
                        String dir = myId.equals(fid) ? "out" : "in";
                        String dtext = d.optString("text", "");
                        long dts = d.optLong("ts", 0);
                        // 不能清空本地私聊：这里同时有独立私聊、直连私聊和旧版经群主中转记录。
                        // 群主 welcome 带回的旧 dms 只做去重合并。
                        if (hasDmEquivalentLocked(peer, dir, fid, dtext, dts)) continue;
                        addDmMessageLocked(peer, dir, fid, d.optString("from", ""),
                                dtext, dts, newId(), true, false);
                    }
                }
                rebuildRosterLocked();
                status = "connected";
                String sFpr = inviteFpr == null ? "" : inviteFpr;
                registerActiveSession("join", "group:" + sFpr, groupTitleLocked(),
                        "group:" + sFpr, inviteOnion == null ? "" : inviteOnion, sFpr);
                startReplicaPullAfterWelcome();
            }
            postChanged();
        } else if ("roster".equals(kind)) {
            JSONArray ms = js.optJSONArray("members");
            synchronized (lock) {
                members.clear();
                memberOnions.clear();
                memberI2p.clear();
                memberAvatars.clear();
                if (ms != null) {
                    for (int i = 0; i < ms.length(); i++) {
                        JSONObject m = ms.optJSONObject(i);
                        if (m != null) {
                            members.put(m.optString("id"), m.optString("name"));
                            String on = m.optString("onion", "");
                            if (!on.isEmpty()) memberOnions.put(m.optString("id"), on);
                            String i2p = I2pSam.sanitizeDestination(m.optString("i2p", ""));
                            if (!i2p.isEmpty()) memberI2p.put(m.optString("id"), i2p);
                            String av = sanitizeAvatarSpec(m.optString("avatar", ""));
                            if (!av.isEmpty()) memberAvatars.put(m.optString("id"), av);
                        }
                    }
                }
                if (!myOnion.isEmpty() && !myId.isEmpty()) memberOnions.put(myId, myOnion);
                if (!myId.isEmpty() && myAvatarSpec != null && !myAvatarSpec.isEmpty()) {
                    memberAvatars.put(myId, myAvatarSpec);
                }
                rebuildRosterLocked();
            }
            postChanged();
        } else if ("chat".equals(kind)) {
            String from = js.optString("from", "");
            String fromId = js.optString("fromId", "");
            String text = js.optString("text", "");
            if (text.isEmpty()) return;
            String nKey = null;
            String nTitle = null;
            final long msgTs = js.optLong("ts", System.currentTimeMillis());
            synchronized (lock) {
                boolean mine = fromId.equals(myId);
                String id = js.optString("id", null);
                addGroupMessageLocked(new Message(mine ? "out" : "in", from, fromId, text,
                        msgTs, id, mine));
                if (!mine) {
                    nKey = "group:" + (inviteFpr == null ? "" : inviteFpr);
                    nTitle = groupTitleLocked();
                }
            }
            if (nKey != null) notifyIncoming(nKey, nTitle, from + ": " + text, msgTs);
            postChanged();
        } else if ("dm".equals(kind)) {
            String from = js.optString("from", "");
            String fromId = js.optString("fromId", "");
            String toId = js.optString("to", "");
            String text = js.optString("text", "");
            String fromOnion = js.optString("fromOnion", "");
            String fromI2p = I2pSam.sanitizeDestination(js.optString("fromI2p", ""));
            if (text.isEmpty()) return;
            String peer;
            String dir;
            if (myId.equals(fromId)) {
                peer = toId;
                dir = "out";
            } else if (myId.equals(toId)) {
                peer = fromId;
                dir = "in";
            } else {
                return;
            }
            String nTitle = null;
            boolean addedDm;
            final long msgTs = js.optLong("ts", System.currentTimeMillis());
            synchronized (lock) {
                if ("in".equals(dir)) {
                    if (members.containsKey(peer)) {
                        if (!fromOnion.isEmpty()) memberOnions.put(peer, fromOnion);
                        if (!fromI2p.isEmpty()) memberI2p.put(peer, fromI2p);
                    } else if (extraContacts.containsKey(peer)) {
                        if (!fromOnion.isEmpty()) extraContactOnions.put(peer, fromOnion);
                        if (!fromI2p.isEmpty()) extraContactI2p.put(peer, fromI2p);
                    }
                }
                String id = js.optString("id", null);
                addedDm = addDmMessageLocked(peer, dir, fromId, from, text, msgTs, id,
                        "out".equals(dir));
                if ("in".equals(dir) && addedDm) {
                    String nm = personNameLocked(peer);
                    nTitle = (nm == null || nm.isEmpty()) ? from : nm;
                }
            }
            if (nTitle != null) notifyIncoming(peer, nTitle, text, msgTs);
            postChanged();
        } else if ("system".equals(kind)) {
            String text = js.optString("text", "");
            if (!text.isEmpty()) {
                synchronized (lock) {
                    addGroupMessageLocked(new Message("sys", "", "", text,
                            System.currentTimeMillis(), newId(), true));
                }
                postChanged();
            }
        }
    }

    // ---- 发送 ----

    public String send(String text) {
        if (text == null || text.isEmpty()) return "消息为空";
        if (text.getBytes(StandardCharsets.UTF_8).length > 0xFFFF) return "消息过长";
        String mMode;
        String active;
        synchronized (lock) {
            mMode = mode;
            active = activeChat;
        }
        if ("host".equals(mMode)) {
            final String hostName;
            final String hostId;
            synchronized (lock) {
                if (!"waiting".equals(status)) return "群组尚未就绪";
                if (!active.isEmpty() && (!isKnownPersonLocked(active) || active.equals(myId))) {
                    return "成员不存在";
                }
                if (!active.isEmpty() && !hasDmAddressLocked(active)) {
                    return "对方没有可用的私聊地址";
                }
                hostName = myName;
                hostId = myId;
            }
            long ts = System.currentTimeMillis();
            String msgId = newId();
            JSONObject out = new JSONObject();
            try {
                out.put("sc", 1);
                if (active.isEmpty()) {
                    out.put("kind", "chat");
                } else {
                    out.put("kind", "dm");
                    out.put("to", active);
                }
                out.put("from", hostName);
                out.put("fromId", hostId);
                out.put("text", text);
                out.put("ts", ts);
                out.put("id", msgId);
            } catch (Exception ignored) {}
            if (active.isEmpty()) {
                synchronized (lock) {
                    history.add(new Entry("chat", hostName, hostId, text, ts, msgId, true));
                    trimHistoryLocked();
                    addGroupMessageLocked(new Message("out", hostName, hostId, text, ts, msgId, true));
                }
                saveHostState();
                postChanged();
                final String payload = out.toString();
                new Thread(() -> broadcast(payload, null), "sc-host-send").start();
            } else {
                final String target = active;
                synchronized (lock) {
                    OutboxEntry oe = new OutboxEntry(target, text, ts);
                    addDmMessageLocked(target, "out", hostId, hostName, text, ts, oe.id, true);
                    enqueueOutboxLocked(oe);
                    saveLocalDmsLocked();
                }
                postChanged();
            }
            return null;
        }
        if ("solo".equals(mMode)) {
            if (active.isEmpty()) return "请先在联系人列表里选择一个联系人";
            final String target = active;
            long ts = System.currentTimeMillis();
            synchronized (lock) {
                if (!isKnownPersonLocked(target) || target.equals(myId)) return "联系人不存在";
                if (!hasDmAddressLocked(target)) return "该联系人没有可用的私聊地址";
                OutboxEntry oe = new OutboxEntry(target, text, ts);
                addDmMessageLocked(target, "out", myId, myName, text, ts, oe.id, true);
                enqueueOutboxLocked(oe);
                saveLocalDmsLocked();
            }
            postChanged();
            return null;
        }
        final Peer p;
        final String dmTarget = active;
        synchronized (lock) {
            if (!"connected".equals(status) || clientPeer == null) return "尚未连接到群组";
            if (!dmTarget.isEmpty() && !isKnownPersonLocked(dmTarget)) return "成员不存在";
            p = clientPeer;
        }
        if (!dmTarget.isEmpty()) {
            final String target = dmTarget;
            long ts = System.currentTimeMillis();
            synchronized (lock) {
                if (!hasDmAddressLocked(target)) {
                    return "对方没有可用的私聊地址";
                }
                OutboxEntry oe = new OutboxEntry(target, text, ts);
                addDmMessageLocked(target, "out", myId, myName, text, ts, oe.id, true);
                enqueueOutboxLocked(oe);
                saveLocalDmsLocked();
            }
            postChanged();
            return null;
        }
        final String payload;
        try {
            JSONObject js = new JSONObject();
            js.put("sc", 1);
            if (dmTarget.isEmpty()) {
                js.put("kind", "chat");
            } else {
                js.put("kind", "dm");
                js.put("to", dmTarget);
            }
            js.put("text", text);
            payload = js.toString();
        } catch (Exception e) {
            return "消息编码失败";
        }
        long gts = System.currentTimeMillis();
        String gid = newId();
        synchronized (lock) {
            if (dmTarget.isEmpty()) {
                addGroupMessageLocked(new Message("out", myName, myId, text, gts, gid, true));
            } else {
                addDmMessageLocked(dmTarget, "out", myId, myName, text, gts, gid, true);
            }
        }
        postChanged();
        new Thread(() -> {
            try {
                p.sendText(payload);
            } catch (Exception e) {
                Diag.log(app, "join send failed: " + safeMessage(e));
            }
        }, "sc-join-send").start();
        return null;
    }

    // ---- 群主广播 ----

    private void broadcast(String plain, Peer except) {
        List<Peer> snapshot;
        synchronized (lock) { snapshot = new ArrayList<>(peers); }
        for (Peer peer : snapshot) {
            if (peer == except || !peer.open || peer.name == null) continue;
            try {
                peer.sendText(plain);
            } catch (Exception e) {
                peer.close();
            }
        }
        postChanged();
    }

    private void broadcastRoster() {
        JSONObject o = new JSONObject();
        try {
            o.put("sc", 1);
            o.put("kind", "roster");
            synchronized (lock) { o.put("members", membersArrayLocked()); }
        } catch (Exception ignored) {}
        broadcast(o.toString(), null);
    }

    private JSONObject buildWelcome(String you) {
        JSONObject o = new JSONObject();
        synchronized (lock) {
            try {
                o.put("sc", 1);
                o.put("kind", "welcome");
                o.put("you", you);
                o.put("members", membersArrayLocked());
                o.put("history", historyArrayLocked());
                o.put("dms", dmsForLocked(you));
                if (!groupKeyB64.isEmpty()) o.put("groupKey", groupKeyB64);
                if (myI2pDest != null && !myI2pDest.isEmpty()) {
                    o.put("hostI2p", myI2pDest);
                }
            } catch (Exception ignored) {}
        }
        return o;
    }

    private JSONArray membersArrayLocked() {
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, String> e : members.entrySet()) {
            try {
                JSONObject m = new JSONObject();
                m.put("id", e.getKey());
                m.put("name", e.getValue());
                String onion = memberOnions.get(e.getKey());
                m.put("onion", onion == null ? "" : onion);
                String i2p = e.getKey().equals(myId) && !myI2pDest.isEmpty()
                        ? myI2pDest : memberI2p.get(e.getKey());
                m.put("i2p", i2p == null ? "" : i2p);
                String avatar = e.getKey().equals(myId) && myAvatarSpec != null && !myAvatarSpec.isEmpty()
                        ? myAvatarSpec : memberAvatars.get(e.getKey());
                m.put("avatar", avatar == null ? "" : avatar);
                arr.put(m);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONArray historyArrayLocked() {
        JSONArray arr = new JSONArray();
        for (Entry e : history) {
            try {
                JSONObject h = new JSONObject();
                h.put("kind", e.kind);
                h.put("from", e.from);
                h.put("fromId", e.fromId);
                h.put("text", e.text);
                h.put("ts", e.ts);
                h.put("id", e.id);
                h.put("read", e.read);
                arr.put(h);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONArray dmsArrayLocked() {
        JSONArray arr = new JSONArray();
        for (DmEntry d : dms) {
            try {
                JSONObject h = new JSONObject();
                h.put("from", d.from);
                h.put("fromId", d.fromId);
                h.put("toId", d.toId);
                h.put("text", d.text);
                h.put("ts", d.ts);
                arr.put(h);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONArray dmsForLocked(String you) {
        JSONArray arr = new JSONArray();
        for (DmEntry d : dms) {
            if (!you.equals(d.fromId) && !you.equals(d.toId)) continue;
            try {
                JSONObject h = new JSONObject();
                h.put("from", d.from);
                h.put("fromId", d.fromId);
                h.put("toId", d.toId);
                h.put("text", d.text);
                h.put("ts", d.ts);
                arr.put(h);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private boolean addDmMessageLocked(String peerId, String dir, String from, String text) {
        return addDmMessageLocked(peerId, dir, "", from, text,
                System.currentTimeMillis(), newId(), !"in".equals(dir));
    }

    private boolean addDmMessageLocked(String peerId, String dir, String fromId, String from,
                                       String text, long ts, String id, boolean read) {
        return addDmMessageLocked(peerId, dir, fromId, from, text, ts, id, read, true);
    }

    private boolean addDmMessageLocked(String peerId, String dir, String fromId, String from,
                                       String text, long ts, String id, boolean read,
                                       boolean recordLive) {
        List<Message> list = dmMessages.get(peerId);
        if (list == null) {
            list = new ArrayList<>();
            dmMessages.put(peerId, list);
        }
        if (id != null && !id.isEmpty()) {
            for (Message existing : list) {
                if (id.equals(existing.id)) return false;
            }
        }
        // 旧版本在 ack 丢失重试时可能给同一条消息生成过不同 id；按
        // 同一发送者/方向/时间/正文识别为同一条，既清理历史重复也阻止重复通知。
        for (Message existing : list) {
            if ("in".equals(dir) && existing.ts == ts && existing.dir.equals(dir)
                    && existing.fromId.equals(fromId)
                    && existing.text.equals(text)) return false;
        }
        Message msg = new Message(dir, from, fromId, text, ts, id, read);
        list.add(msg);
        if (list.size() > 400) list.remove(0);
        if (recordLive) recordLiveDmLocked(peerId, msg);
        return true;
    }

    /** 把当前私聊消息镜像进新的社区数据库，供本地会话库和后续多会话读写使用。 */
    private void recordLiveDmLocked(String peerId, Message msg) {
        try {
            if (peerId == null || peerId.isEmpty()) return;
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            SQLiteDatabase db = coreDb.getWritableDatabase();
            ContentValues v = new ContentValues();
            v.put("id", msg.id);
            v.put("conversation_key", peerId);
            v.put("conversation_type", "dm");
            v.put("direction", msg.dir);
            v.put("author_id", msg.fromId);
            v.put("author_name", msg.from);
            v.put("recipient_id", "out".equals(msg.dir) ? peerId : myId);
            v.put("text", msg.text);
            v.put("timestamp", msg.ts);
            v.put("read_flag", msg.read ? 1 : 0);
            v.put("imported_at", System.currentTimeMillis());
            db.insertWithOnConflict("live_messages", null, v, SQLiteDatabase.CONFLICT_IGNORE);
            String title = personNameLocked(peerId);
            if (title == null || title.isEmpty()) title = msg.from;
            ContentValues cv = new ContentValues();
            cv.put("id", peerId);
            cv.put("community_id", "");
            cv.put("group_id", "");
            cv.put("type", "dm");
            cv.put("peer_id", peerId);
            cv.put("title", title == null ? "" : title);
            cv.put("legacy_key", peerId);
            cv.put("created_at", msg.ts > 0 ? msg.ts : System.currentTimeMillis());
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        } catch (Throwable e) {
            Diag.log(app, "live dm db: " + e);
        }
    }

    private boolean hasDmEquivalentLocked(String peerId, String dir, String fromId,
                                          String text, long ts) {
        List<Message> list = dmMessages.get(peerId);
        if (list == null) return false;
        String t = text == null ? "" : text;
        String f = fromId == null ? "" : fromId;
        for (Message m : list) {
            if (m.ts == ts && dir.equals(m.dir)
                    && f.equals(m.fromId == null ? "" : m.fromId)
                    && t.equals(m.text == null ? "" : m.text)) {
                return true;
            }
        }
        return false;
    }

    private void trimDmsLocked() {
        while (dms.size() > 800) dms.remove(0);
    }

    private void sendToMember(String memberId, String plain) {
        Peer target = null;
        synchronized (lock) {
            for (Peer peer : peers) {
                if (peer.open && memberId.equals(peer.id)) {
                    target = peer;
                    break;
                }
            }
        }
        if (target == null) return;
        try {
            target.sendText(plain);
        } catch (Exception e) {
            target.close();
        }
        postChanged();
    }

    private void addSystemLocked(String text) {
        long ts = System.currentTimeMillis();
        String id = newId();
        history.add(new Entry("sys", "", "", text, ts, id, true));
        trimHistoryLocked();
        addGroupMessageLocked(new Message("sys", "", "", text, ts, id, true));
    }

    private Message addGroupMessageLocked(Message msg) {
        messages.add(msg);
        if (messages.size() > 400) messages.remove(0);
        recordLiveGroupLocked(msg);
        recordHostMessageEventLocked(msg);
        return msg;
    }

    /** 把当前群聊的新消息镜像进新数据库，供多会话恢复和只读会话库使用。 */
    private void recordLiveGroupLocked(Message msg) {
        try {
            String groupKey;
            String title;
            synchronized (lock) {
                if (!"host".equals(mode) && !"join".equals(mode)) return;
                groupKey = "group:" + (inviteFpr == null ? "" : inviteFpr);
                if (groupKey.length() <= "group:".length()) return;
                title = groupTitleLocked();
            }
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            SQLiteDatabase db = coreDb.getWritableDatabase();
            ContentValues v = new ContentValues();
            v.put("id", msg.id);
            v.put("conversation_key", groupKey);
            v.put("conversation_type", "group");
            v.put("direction", msg.dir);
            v.put("author_id", msg.fromId);
            v.put("author_name", msg.from);
            v.put("recipient_id", "");
            v.put("text", msg.text);
            v.put("timestamp", msg.ts);
            v.put("read_flag", msg.read ? 1 : 0);
            v.put("imported_at", System.currentTimeMillis());
            db.insertWithOnConflict("live_messages", null, v, SQLiteDatabase.CONFLICT_IGNORE);
            ContentValues cv = new ContentValues();
            cv.put("id", groupKey);
            cv.put("community_id", "");
            cv.put("group_id", groupKey);
            cv.put("type", "group");
            cv.put("peer_id", "");
            cv.put("title", title == null ? "" : title);
            cv.put("legacy_key", groupKey);
            cv.put("created_at", msg.ts > 0 ? msg.ts : System.currentTimeMillis());
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        } catch (Throwable e) {
            Diag.log(app, "live group db: " + e);
        }
    }

    private void initHostEventChainLocked() {
        try {
            if (eventSigningSeed == null) {
                eventSigningSeed = ProfileStore.loadOrCreateIdentity(profileDir).edSeed;
            }
            String hostFpr = myId;
            if (hostFpr == null || hostFpr.isEmpty()) return;
            String groupId = "group:" + (inviteFpr == null || inviteFpr.isEmpty()
                    ? hostFpr : inviteFpr);
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            Event last = coreDb.lastEvent(groupId, hostFpr);
            hostEventChain = new HostEventChain(groupId, hostFpr, eventSigningSeed, last);
        } catch (Throwable e) {
            hostEventChain = null;
            Diag.log(app, "init host event chain: " + e);
        }
    }

    /** 主机为每条新群聊消息生成一条加密、签名事件，供后续只读复本同步。 */
    private void recordHostMessageEventLocked(Message msg) {
        if (!"host".equals(mode) || msg == null || "sys".equals(msg.dir)) return;
        try {
            if (groupKeyB64 == null || groupKeyB64.isEmpty()) return;
            byte[] key = Primitives.b64d(groupKeyB64);
            if (key == null || key.length != 32) return;
            if (hostEventChain == null) initHostEventChainLocked();
            if (hostEventChain == null) return;
            GroupMessage gm = new GroupMessage(msg.id, msg.dir, msg.fromId, msg.from,
                    msg.text, msg.ts, msg.read);
            byte[] payload = GroupMessageCrypto.encryptMessage(
                    key, hostEventChain.groupId(), gm);
            Event event = hostEventChain.nextEvent(newId(), "", msg.ts,
                    Event.TYPE_MESSAGE, payload);
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            boolean appended = coreDb.appendEvent(event);
            if (!appended) {
                // 事件已被占用或与数据库链状态不一致时，下次从数据库尾部重建。
                hostEventChain = null;
                Diag.log(app, "host event append rejected");
            }
        } catch (Throwable e) {
            hostEventChain = null;
            Diag.log(app, "host event: " + e);
        }
    }

    /**
     * 群内还没有任何主机事件时，把当前保留的群历史回填成事件。
     * 已有事件链时不回填，避免把旧消息插到新事件之后打乱顺序。
     */
    private void backfillHostHistoryEvents(String hostFpr) {
        synchronized (lock) {
            try {
                if (!"host".equals(mode) || history.isEmpty()) return;
                if (groupKeyB64 == null || groupKeyB64.isEmpty()) return;
                byte[] key = Primitives.b64d(groupKeyB64);
                if (key == null || key.length != 32) return;
                if (coreDb == null) coreDb = new CommunityDatabase(app);
                String groupId = "group:" + hostFpr;
                if (coreDb.lastEvent(groupId, hostFpr) != null) {
                    hostEventChain = null;
                    return;
                }
                if (eventSigningSeed == null) {
                    eventSigningSeed = ProfileStore.loadOrCreateIdentity(profileDir).edSeed;
                }
                HostEventChain chain = new HostEventChain(groupId, hostFpr, eventSigningSeed);
                for (Entry e : history) {
                    if (e == null || "sys".equals(e.kind)) continue;
                    try {
                        String dir = hostFpr.equals(e.fromId) ? "out" : "in";
                        GroupMessage gm = new GroupMessage(e.id, dir, e.fromId, e.from,
                                e.text, e.ts, e.read);
                        byte[] payload = GroupMessageCrypto.encryptMessage(key, groupId, gm);
                        Event ev = chain.nextEvent(newId(), "", e.ts,
                                Event.TYPE_MESSAGE, payload);
                        if (!coreDb.appendEvent(ev)) {
                            chain = null;
                            break;
                        }
                    } catch (Throwable ignored) {}
                }
                hostEventChain = null;
            } catch (Throwable e) {
                hostEventChain = null;
                Diag.log(app, "backfill group events: " + safeMessage(e));
            }
        }
    }

    /**
     * alpha.8 迁移完成后、alpha.11 开始实时写群消息之间产生的群历史补齐到 live_messages。
     * 只补齐库里没有的 (direction, author, timestamp, text)，不会重写旧迁移行。
     */
    private void reconcileHostHistoryToCoreLocked(String hostFpr, List<Entry> entries) {
        try {
            if (entries == null || entries.isEmpty()) return;
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            SQLiteDatabase db = coreDb.getWritableDatabase();
            if (!LegacyImportWriter.isCompleted(db)) return;
            String groupKey = "group:" + hostFpr;
            java.util.HashSet<String> existing = new java.util.HashSet<>();
            try (Cursor c = db.rawQuery(
                    "SELECT direction, author_id, text, timestamp FROM all_messages "
                            + "WHERE conversation_key=? AND conversation_type='group'",
                    new String[]{groupKey})) {
                while (c.moveToNext()) {
                    existing.add(groupHistorySignature(c.getString(0), c.getString(1),
                            c.getString(2), c.getLong(3)));
                }
            }
            for (Entry e : entries) {
                String dir = "sys".equals(e.kind) ? "sys" : (hostFpr.equals(e.fromId) ? "out" : "in");
                String sig = groupHistorySignature(dir, e.fromId, e.text, e.ts);
                if (existing.contains(sig)) continue;
                ContentValues v = new ContentValues();
                v.put("id", e.id == null || e.id.isEmpty() ? newId() : e.id);
                v.put("conversation_key", groupKey);
                v.put("conversation_type", "group");
                v.put("direction", dir);
                v.put("author_id", e.fromId == null ? "" : e.fromId);
                v.put("author_name", e.from == null ? "" : e.from);
                v.put("recipient_id", "");
                v.put("text", e.text == null ? "" : e.text);
                v.put("timestamp", e.ts);
                v.put("read_flag", e.read ? 1 : 0);
                v.put("imported_at", System.currentTimeMillis());
                db.insertWithOnConflict("live_messages", null, v, SQLiteDatabase.CONFLICT_IGNORE);
                existing.add(sig);
            }
            ContentValues cv = new ContentValues();
            cv.put("id", groupKey);
            cv.put("community_id", "");
            cv.put("group_id", groupKey);
            cv.put("type", "group");
            cv.put("peer_id", "");
            cv.put("title", "我的群聊");
            cv.put("legacy_key", groupKey);
            cv.put("created_at", System.currentTimeMillis());
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        } catch (Throwable e) {
            Diag.log(app, "reconcile group history: " + e);
        }
    }

    private static String groupHistorySignature(String dir, String authorId, String text, long ts) {
        return (dir == null ? "" : dir) + "\u0000" + (authorId == null ? "" : authorId)
                + "\u0000" + ts + "\u0000" + (text == null ? "" : text);
    }

    /** 把从欢迎消息或本地历史拿到的群记录补入新库，按内容和时间避免重复。 */
    private void recordGroupEntriesToCoreLocked(String groupKey, String title, String selfId,
                                                List<Entry> entries) {
        try {
            if (entries == null || entries.isEmpty() || groupKey == null
                    || groupKey.length() <= "group:".length()) return;
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            SQLiteDatabase db = coreDb.getWritableDatabase();
            java.util.HashSet<String> existing = new java.util.HashSet<>();
            try (Cursor c = db.rawQuery(
                    "SELECT direction, author_id, text, timestamp FROM all_messages "
                            + "WHERE conversation_key=? AND conversation_type='group'",
                    new String[]{groupKey})) {
                while (c.moveToNext()) {
                    existing.add(groupHistorySignature(c.getString(0), c.getString(1),
                            c.getString(2), c.getLong(3)));
                }
            }
            for (Entry e : entries) {
                String dir = "sys".equals(e.kind) ? "sys"
                        : (selfId != null && selfId.equals(e.fromId) ? "out" : "in");
                String sig = groupHistorySignature(dir, e.fromId, e.text, e.ts);
                if (existing.contains(sig)) continue;
                ContentValues v = new ContentValues();
                v.put("id", e.id == null || e.id.isEmpty() ? newId() : e.id);
                v.put("conversation_key", groupKey);
                v.put("conversation_type", "group");
                v.put("direction", dir);
                v.put("author_id", e.fromId == null ? "" : e.fromId);
                v.put("author_name", e.from == null ? "" : e.from);
                v.put("recipient_id", "");
                v.put("text", e.text == null ? "" : e.text);
                v.put("timestamp", e.ts);
                v.put("read_flag", e.read ? 1 : 0);
                v.put("imported_at", System.currentTimeMillis());
                db.insertWithOnConflict("live_messages", null, v, SQLiteDatabase.CONFLICT_IGNORE);
                existing.add(sig);
            }
            ContentValues cv = new ContentValues();
            cv.put("id", groupKey);
            cv.put("community_id", "");
            cv.put("group_id", groupKey);
            cv.put("type", "group");
            cv.put("peer_id", "");
            cv.put("title", title == null ? "" : title);
            cv.put("legacy_key", groupKey);
            cv.put("created_at", System.currentTimeMillis());
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        } catch (Throwable e) {
            Diag.log(app, "record group entries: " + e);
        }
    }

    /** 群主迁移完成后，群历史从新库读取；数据库为空时保留旧 JSON 兜底。 */
    private List<Entry> loadGroupHistoryFromCoreLocked(String hostFpr) {
        List<Entry> out = new ArrayList<>();
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            SQLiteDatabase db = coreDb.getReadableDatabase();
            if (!LegacyImportWriter.isCompleted(db)) return out;
            String sql = "SELECT id, direction, author_name, author_id, text, timestamp, read_flag "
                    + "FROM all_messages WHERE conversation_key=? AND conversation_type='group' "
                    + "ORDER BY timestamp ASC, id ASC";
            try (Cursor c = db.rawQuery(sql, new String[]{"group:" + hostFpr})) {
                while (c.moveToNext()) {
                    String dir = c.getString(1);
                    String kind = "sys".equals(dir) ? "sys" : "chat";
                    out.add(new Entry(kind, c.getString(2), c.getString(3), c.getString(4),
                            c.getLong(5), c.getString(0), c.getInt(6) > 0));
                }
            }
            if (out.size() > MAX_HISTORY) {
                out = new ArrayList<>(out.subList(out.size() - MAX_HISTORY, out.size()));
            }
        } catch (Throwable e) {
            Diag.log(app, "load group history core: " + e);
            return new ArrayList<>();
        }
        return out;
    }

    /** 不限迁移状态，供成员在离线/启动时先恢复本地已保存的群历史。 */
    private List<Entry> loadGroupEntriesRawLocked(String groupKey) {
        List<Entry> out = new ArrayList<>();
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            String sql = "SELECT id, direction, author_name, author_id, text, timestamp, read_flag "
                    + "FROM all_messages WHERE conversation_key=? AND conversation_type='group' "
                    + "ORDER BY timestamp ASC, id ASC";
            try (Cursor c = coreDb.getReadableDatabase().rawQuery(sql, new String[]{groupKey})) {
                while (c.moveToNext()) {
                    String dir = c.getString(1);
                    out.add(new Entry("sys".equals(dir) ? "sys" : "chat",
                            c.getString(2), c.getString(3), c.getString(4),
                            c.getLong(5), c.getString(0), c.getInt(6) > 0));
                }
            }
            if (out.size() > MAX_HISTORY) {
                out = new ArrayList<>(out.subList(out.size() - MAX_HISTORY, out.size()));
            }
        } catch (Throwable e) {
            Diag.log(app, "load group entries: " + e);
            return new ArrayList<>();
        }
        return out;
    }

    private void trimHistoryLocked() {
        while (history.size() > MAX_HISTORY) history.remove(0);
    }

    private void rebuildRosterLocked() {
        StringBuilder sb = new StringBuilder();
        sb.append("群成员 (").append(members.size()).append("): ");
        boolean first = true;
        for (Map.Entry<String, String> e : members.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getValue()).append("(").append(shortId(e.getKey())).append(")");
        }
        roster = sb.toString();
    }

    private Message entryToMessage(Entry e) {
        if ("sys".equals(e.kind)) return new Message("sys", "", "", e.text, e.ts, e.id, true);
        String dir;
        if (!myId.isEmpty() && myId.equals(e.fromId)) dir = "out";
        else dir = "in";
        return new Message(dir, e.from, e.fromId, e.text, e.ts, e.id, e.read);
    }

    private void saveHostState() {
        synchronized (lock) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", myName);
                o.put("members", membersArrayLocked());
                o.put("history", historyArrayLocked());
                o.put("dms", dmsArrayLocked());
                if (!groupKeyB64.isEmpty()) o.put("groupKey", protectGroupKey(groupKeyB64));
                writeJson(new File(filesDir, "group_host.json"), o);
            } catch (Throwable e) {
                Diag.log(app, "saveHostState: " + e);
            }
        }
    }

    // ---- 独立私聊（点对点，收件箱 9001） ----

    private String readOnionHostname() throws Exception {
        File hostFile = new File(hsDir, "hostname");
        long deadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < deadline && !stopRequested) {
            if (hostFile.exists()) {
                String s = readText(hostFile).trim();
                if (s.endsWith(".onion")) return s;
            }
            Thread.sleep(100);
        }
        throw new Exception("未找到洋葱地址（隐藏服务未就绪）");
    }

    private void startAuxThreads(PreKeyStore store, long epoch) {
        activeStore = store;
        new Thread(() -> inboxLoop(store, epoch), "sc-inbox").start();
        new Thread(() -> outboxLoop(epoch), "sc-outbox").start();
        new Thread(() -> startI2pInbox(store), "sc-i2p").start();
    }

    /** I2P 路由/SAM 与 Tor 引导并行，不阻塞 Tor 的启动；重复调用由 startI2pInbox 的 guard 吸收。 */
    private void startI2pEarly(PreKeyStore store) {
        synchronized (lock) { activeStore = store; }
        new Thread(() -> startI2pInbox(store), "sc-i2p-early").start();
    }

    /** 设置页在节点运行中打开 I2P 开关时立即尝试启动；Tor 会话不受影响。 */
    public void enableI2pIfRunning() {
        if (!Prefs.i2pEnabled(app)) return;
        PreKeyStore store;
        synchronized (lock) {
            if ("idle".equals(status) || i2pClient != null || i2pStarting) return;
            store = activeStore;
        }
        if (store != null) new Thread(() -> startI2pInbox(store), "sc-i2p").start();
    }

    /** 设置页关闭 I2P 时立即停止会话与收件箱；已建立的连接随 session 关闭。 */
    public void disableI2pIfRunning() {
        I2pSam ip;
        synchronized (lock) {
            i2pGeneration++;
            i2pStarting = false;
            ip = i2pClient;
            i2pClient = null;
            myI2pDest = "";
            myI2pB32 = "";
            i2pStatus = "未启用";
        }
        if (ip != null) ip.close();
        if (i2pRouterStarted) {
            i2pRouterStarted = false;
            stopI2pRouterAsync();
        }
        postChanged();
    }

    /** 停止内置 i2pd 后，在后台等待 SAM 端口释放；不在 UI/会话线程阻塞。 */
    private void stopI2pRouterAsync() {
        i2pPortReleasing = true;
        I2pRouterService.stop(app);
        new Thread(() -> {
            long deadline = System.currentTimeMillis() + 4000L;
            while (samPortOpen() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100L); } catch (InterruptedException ignored) { break; }
            }
            i2pPortReleasing = false;
            postChanged();
        }, "sc-i2p-stop-wait").start();
    }

    /** 节点运行时重启 I2P：关闭当前会话和内置路由，再重新创建收件箱会话。 */
    public void restartI2pIfRunning() {
        if (!Prefs.i2pEnabled(app)) return;
        final PreKeyStore store;
        synchronized (lock) {
            if ("idle".equals(status)) return;
            store = activeStore;
        }
        disableI2pIfRunning();
        if (store == null) return;
        new Thread(() -> {
            try {
                // 给 I2pRouterService 的 STOP 命令留出退出时间，避免复用正在停止的路由。
                Thread.sleep(500L);
            } catch (InterruptedException ignored) {}
            startI2pInbox(store);
        }, "sc-i2p-restart").start();
    }

    /** v11 alpha：在 Tor 之外并行启动 I2P SAM 私聊收件箱；不可用时只记录状态，不影响 Tor。 */
    private boolean samPortOpen() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(Prefs.i2pSamHost(app), Prefs.i2pSamPort(app)), 800);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static String i2pStageLabel(String stage) {
        if ("assets".equals(stage)) return "准备资源";
        if ("load".equals(stage)) return "加载原生库";
        if ("init".equals(stage)) return "初始化 i2pd";
        if ("start".equals(stage)) return "启动 i2pd";
        return stage == null || stage.isEmpty() ? "启动中" : stage;
    }

    private void startI2pInbox(PreKeyStore store) {
        if (!Prefs.i2pEnabled(app)) {
            i2pStatus = "未启用";
            return;
        }
        final int gen;
        synchronized (lock) {
            if (i2pStarting || i2pClient != null) return;
            i2pStarting = true;
            gen = ++i2pGeneration;
            myI2pDest = "";
            myI2pB32 = "";
            i2pStatus = "正在启动 I2P";
        }
        postChanged();
        I2pSam sam = null;
        boolean startedRouter = false;
        try {
            // 上一次停止的旧 i2pd 可能还在退出；后台等端口释放后再探测，避免把旧进程当外部 SAM。
            long releaseDeadline = System.currentTimeMillis() + 4000L;
            while (i2pPortReleasing && System.currentTimeMillis() < releaseDeadline
                    && !stopRequested && gen == i2pGeneration) {
                try { Thread.sleep(100L); } catch (InterruptedException ie) {
                    throw new Exception("I2P 启动被中断");
                }
            }
            // 外部 SAM 与内置 i2pd 是等价路径；没有外部 SAM 时启动内置路由。
            if (!samPortOpen()) {
                I2pRouterService.clearStatus(app);
                if (!I2pRouterService.start(app)) {
                    throw new Exception("无法启动内置 I2P 路由");
                }
                startedRouter = true;
                i2pRouterStarted = true;
                long waitStart = System.currentTimeMillis();
                long deadline = waitStart + 90000L;
                String lastRouterStatus = "";
                while (System.currentTimeMillis() < deadline
                        && !stopRequested && gen == i2pGeneration) {
                    String routerStatus = I2pRouterService.readStatus(app);
                    if (routerStatus == null) routerStatus = "";
                    if (routerStatus != null && routerStatus.startsWith("error:")) {
                        throw new Exception(routerStatus.substring(6));
                    }
                    if (!routerStatus.equals(lastRouterStatus)) {
                        lastRouterStatus = routerStatus;
                        if (routerStatus.startsWith("stage:")) {
                            String stage = routerStatus.substring(6);
                            synchronized (lock) {
                                if (gen == i2pGeneration) i2pStatus = "I2P 启动中: " + i2pStageLabel(stage);
                            }
                            postChanged();
                        } else if ("running".equals(routerStatus)) {
                            synchronized (lock) {
                                if (gen == i2pGeneration) i2pStatus = "I2P 路由已启动，等待 SAM";
                            }
                            postChanged();
                        } else if (routerStatus.isEmpty()
                                && System.currentTimeMillis() - waitStart > 4000) {
                            synchronized (lock) {
                                if (gen == i2pGeneration) i2pStatus = "I2P 服务未响应";
                            }
                            postChanged();
                        }
                    }
                    if (samPortOpen()) break;
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ie) {
                        throw new Exception("I2P 启动被中断");
                    }
                }
                if (!samPortOpen()) {
                    throw new Exception("内置 I2P 路由启动超时"
                            + (lastRouterStatus.isEmpty() ? "" : "（" + lastRouterStatus + "）"));
                }
            }
            Throwable lastStartError = null;
            long samDeadline = System.currentTimeMillis() + 90000L;
            int attempt = 0;
            // i2pd 的 TCP 端口可能先于 SAM 真正可握手；ECONNREFUSED 是启动竞态，
            // 不应当直接判定路由失败。给路由 90 秒完成 HELLO/SESSION 就绪。
            while (System.currentTimeMillis() < samDeadline
                    && !stopRequested && gen == i2pGeneration) {
                attempt++;
                sam = new I2pSam(Prefs.i2pSamHost(app), Prefs.i2pSamPort(app),
                        new File(filesDir, "i2p_destination.txt"));
                try {
                    sam.start();
                    lastStartError = null;
                    break;
                } catch (Throwable e) {
                    lastStartError = e;
                    Diag.log(app, "i2p SAM start retry " + attempt + ": " + safeMessage(e));
                    String routerStatus = startedRouter ? I2pRouterService.readStatus(app) : null;
                    if (routerStatus != null && routerStatus.startsWith("error:")) {
                        lastStartError = new Exception(routerStatus.substring(6));
                        break;
                    }
                    synchronized (lock) {
                        if (gen == i2pGeneration) i2pStatus = "I2P SAM 启动中，重试 " + attempt;
                    }
                    postChanged();
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException ie) {
                        throw new Exception("I2P 启动被中断");
                    }
                }
            }
            if (lastStartError != null) {
                if (lastStartError instanceof Exception) throw (Exception) lastStartError;
                throw new Exception(safeMessage(lastStartError));
            }
            synchronized (lock) {
                if (gen != i2pGeneration) return;
                i2pClient = sam;
                myI2pDest = sam.destination();
                myI2pB32 = sam.b32();
                i2pStatus = "I2P 已连接";
            }
            postChanged();
            // I2P 就绪后把本机地址同步到当前群名册/资料，供成员互通私聊。
            publishMyProfile();
            while (!stopRequested && gen == i2pGeneration) {
                Socket s;
                try {
                    s = sam.accept();
                } catch (Throwable e) {
                    if (stopRequested || gen != i2pGeneration) break;
                    Diag.log(app, "i2p accept: " + safeMessage(e));
                    synchronized (lock) {
                        if (gen == i2pGeneration) i2pStatus = "I2P 重连中";
                    }
                    postChanged();
                    try { Thread.sleep(1500); } catch (InterruptedException ie) { break; }
                    continue;
                }
                new Thread(() -> handleInboxConnection(s, store), "sc-i2p-peer").start();
            }
        } catch (Throwable e) {
            String routerStatus = I2pRouterService.readStatus(app);
            String detail = null;
            if (routerStatus != null && routerStatus.startsWith("error:")) {
                detail = routerStatus.substring(6);
            }
            if (detail == null || detail.trim().isEmpty()) {
                detail = safeMessage(e);
            }
            if (detail == null || detail.trim().isEmpty()) detail = "SAM 不可用";
            if (detail.length() > 180) detail = detail.substring(0, 177) + "…";
            final String failText = "I2P 路由失败: " + detail;
            boolean current;
            synchronized (lock) {
                current = gen == i2pGeneration;
                if (current) {
                    i2pStatus = failText;
                    i2pStarting = false;
                    if (i2pClient == sam) i2pClient = null;
                    myI2pDest = "";
                    myI2pB32 = "";
                }
            }
            Diag.log(app, "i2p start: " + safeMessage(e));
            if (startedRouter) {
                i2pRouterStarted = false;
                I2pRouterService.stop(app);
            }
            if (current) postChanged();
        } finally {
            boolean current;
            synchronized (lock) {
                current = gen == i2pGeneration;
                if (current) {
                    i2pStarting = false;
                    if (sam != null && i2pClient == sam) i2pClient = null;
                    myI2pDest = "";
                    myI2pB32 = "";
                }
            }
            if (sam != null) {
                sam.close();
            }
            if (current) postChanged();
        }
    }

    private void inboxLoop(PreKeyStore store, long epoch) {
        ServerSocket srv = inboxSock;
        if (srv == null) return;
        try {
            srv.setSoTimeout(500);
            while (!stopRequested && runEpoch.get() == epoch) {
                Socket s;
                try {
                    s = srv.accept();
                } catch (SocketTimeoutException te) {
                    continue;
                }
                final Socket conn = s;
                new Thread(() -> handleInboxConnection(conn, store), "sc-inbox-peer").start();
            }
        } catch (Throwable e) {
            if (!stopRequested) Diag.log(app, "inbox loop ended: " + safeMessage(e));
        }
    }

    private void handleInboxConnection(Socket s, PreKeyStore store) {
        try {
            s.setSoTimeout(15000);
            Peer p = new Peer();
            p.sock = s;
            p.reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            p.out = s.getOutputStream();
            JSONObject bundle;
            synchronized (store) { bundle = store.bundle(); }
            JSONObject hello = new JSONObject();
            hello.put("type", "bundle");
            hello.put("bundle", bundle);
            p.sendRaw(hello.toString());
            String line = p.reader.readLine();
            if (line == null) throw new Exception("empty init");
            JSONObject initMsg = new JSONObject(line);
            byte[][] ik = Identity.parsePublic(initMsg.getJSONObject("identity"));
            String senderId = Primitives.fingerprint(ik[1]);
            p.id = senderId;
            Session.AcceptResult ar;
            synchronized (store) {
                ar = Session.acceptInit(store, initMsg);
                while (store.opks.size() < PreKeyStore.OPK_POOL) store.newOpk();
                ProfileStore.savePreKeys(profileDir, store);
            }
            p.session = ar.session;
            String plain = new String(ar.firstPlaintext, StandardCharsets.UTF_8);
            JSONObject js = parseInner(plain);
            if (js != null && "join".equals(js.optString("kind"))) {
                boolean hostMode;
                String hostFpr;
                synchronized (lock) {
                    hostMode = "host".equals(mode);
                    hostFpr = myId;
                }
                if (hostMode && hostFpr != null && !hostFpr.isEmpty()) {
                    p.id = senderId;
                    s.setSoTimeout(0);
                    handleHostPlain(p, plain, hostFpr);
                    try {
                        while (!stopRequested && p.open) {
                            String msgLine = p.reader.readLine();
                            if (msgLine == null) break;
                            JSONObject env;
                            try {
                                env = new JSONObject(msgLine);
                            } catch (Exception ex) {
                                continue;
                            }
                            if (!"msg".equals(env.optString("type"))) continue;
                            String nextPlain;
                            try {
                                synchronized (p.cryptoLock) {
                                    nextPlain = p.session.decryptText(env);
                                }
                            } catch (Exception ex) {
                                continue;
                            }
                            handleHostPlain(p, nextPlain, hostFpr);
                        }
                    } finally {
                        synchronized (lock) { peers.remove(p); }
                        p.close();
                    }
                    return;
                }
            }
            if (js != null && "dm".equals(js.optString("kind"))) {
                handleIncomingDm(p, js);
                p.sendRaw("{\"type\":\"dm-ack\"}");
                s.setSoTimeout(DM_LINK_IDLE_SECONDS * 1000);
                synchronized (lock) { inboxDmPeers.add(p); }
                try {
                    while (!stopRequested && p.open) {
                        String nextLine;
                        try {
                            nextLine = p.reader.readLine();
                        } catch (SocketTimeoutException te) {
                            break;
                        }
                        if (nextLine == null) break;
                        JSONObject env;
                        try {
                            env = new JSONObject(nextLine);
                        } catch (Exception ex) {
                            continue;
                        }
                        if (!"msg".equals(env.optString("type"))) continue;
                        String nextPlain;
                        try {
                            synchronized (p.cryptoLock) {
                                nextPlain = p.session.decryptText(env);
                            }
                        } catch (Exception ex) {
                            continue;
                        }
                        JSONObject nextJs = parseInner(nextPlain);
                        if (nextJs == null || !"dm".equals(nextJs.optString("kind"))) {
                            continue;
                        }
                        handleIncomingDm(p, nextJs);
                        p.sendRaw("{\"type\":\"dm-ack\"}");
                    }
                } finally {
                    synchronized (lock) { inboxDmPeers.remove(p); }
                }
            } else {
                p.sendRaw("{\"type\":\"dm-ack\"}");
            }
        } catch (Throwable e) {
            Diag.log(app, "inbox conn: " + safeMessage(e));
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** 处理一条直连私聊；可被同一持久连接上的后续消息重复调用。 */
    private void handleIncomingDm(Peer p, JSONObject js) {
        String senderId = p.id == null ? "" : p.id;
        if (senderId.isEmpty()) return;
        String from = js.optString("from", "");
        String fromOnion = js.optString("fromOnion", "");
        String fromAvatar = sanitizeAvatarSpec(js.optString("fromAvatar", ""));
        String fromI2p = I2pSam.sanitizeDestination(js.optString("fromI2p", ""));
        String text = js.optString("text", "");
        final long msgTs = js.optLong("ts", System.currentTimeMillis());
        if (text.isEmpty()) return;
        String nTitle;
        String md;
        boolean addedDm;
        synchronized (lock) {
            md = mode;
            String displayName;
            if ("solo".equals(md)) {
                if (!members.containsKey(senderId)) {
                    String nm = sanitizeName(from, shortId(senderId));
                    members.put(senderId, nm);
                    addSystemLocked(nm + " 通过私聊联系了你");
                }
                if (!fromOnion.isEmpty()) memberOnions.put(senderId, fromOnion);
                if (!fromAvatar.isEmpty()) memberAvatars.put(senderId, fromAvatar);
                if (!fromI2p.isEmpty()) memberI2p.put(senderId, fromI2p);
                displayName = members.get(senderId);
                rebuildRosterLocked();
                saveContactsLocked();
            } else if ("host".equals(md) || "join".equals(md)) {
                if (members.containsKey(senderId)) {
                    if (!fromOnion.isEmpty()) memberOnions.put(senderId, fromOnion);
                    if (!fromAvatar.isEmpty()) memberAvatars.put(senderId, fromAvatar);
                    if (!fromI2p.isEmpty()) memberI2p.put(senderId, fromI2p);
                    displayName = members.get(senderId);
                } else {
                    String nm = extraContacts.get(senderId);
                    if (nm == null || nm.isEmpty()) {
                        nm = sanitizeName(from, shortId(senderId));
                    }
                    extraContacts.put(senderId, nm);
                    if (!fromOnion.isEmpty()) extraContactOnions.put(senderId, fromOnion);
                    if (!fromAvatar.isEmpty()) extraContactAvatars.put(senderId, fromAvatar);
                    if (!fromI2p.isEmpty()) extraContactI2p.put(senderId, fromI2p);
                    displayName = nm;
                    saveContactsLocked();
                }
            } else {
                displayName = from;
            }
            addedDm = addDmMessageLocked(senderId, "in", senderId,
                    displayName == null || displayName.isEmpty() ? from : displayName, text,
                    msgTs, js.optString("id", null), false);
            saveLocalDmsLocked();
            nTitle = displayName == null || displayName.isEmpty() ? from : displayName;
        }
        if (addedDm) notifyIncoming(senderId, nTitle, text, msgTs);
        synchronized (lock) { md = mode; }
        if ("host".equals(md)) saveHostState();
        postChanged();
    }

    private void outboxLoop(long epoch) {
        while (!stopRequested && runEpoch.get() == epoch) {
            Set<String> peers = new HashSet<>();
            synchronized (lock) {
                for (OutboxEntry o : outbox) peers.add(o.peer);
            }
            for (String peer : peers) {
                synchronized (lock) {
                    Long workerEpoch = outboxWorkers.get(peer);
                    if (workerEpoch != null && workerEpoch == epoch) continue;
                    outboxWorkers.put(peer, epoch);
                }
                new Thread(() -> drainPeerOutbox(peer, epoch),
                        "sc-dm-" + shortId(peer)).start();
            }
            synchronized (outboxWake) {
                try {
                    outboxWake.wait(2000L);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
    }

    /** 每个联系人一个独立 worker：一个离线联系人不会阻塞其他会话。 */
    private void drainPeerOutbox(String peer, long epoch) {
        try {
            while (!stopRequested && runEpoch.get() == epoch) {
                OutboxEntry entry = null;
                synchronized (lock) {
                    for (OutboxEntry o : outbox) {
                        if (peer.equals(o.peer)) {
                            entry = o;
                            break;
                        }
                    }
                }
                if (entry == null) break;
                boolean delivered = deliverDirect(entry.peer, entry.text, entry.ts, entry.id);
                if (!delivered) {
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        } finally {
            synchronized (lock) {
                Long workerEpoch = outboxWorkers.get(peer);
                if (workerEpoch != null && workerEpoch == epoch) {
                    outboxWorkers.remove(peer);
                }
            }
            synchronized (outboxWake) { outboxWake.notifyAll(); }
        }
    }

    private Socket connectInboxSocket(String onion, String i2p) throws Exception {
        return connectDual(onion, INBOX_PORT, i2p, 0);
    }

    private Socket connectDual(String onion, int onionPort, String i2p,
                               int i2pPort) throws Exception {
        final String onionClean = onion == null ? "" : onion.trim();
        final String i2pClean = i2p == null ? "" : i2p.trim();
        I2pSam ip;
        synchronized (lock) { ip = i2pClient; }
        final boolean hasI2p = ip != null && !i2pClean.isEmpty();
        final boolean hasTor = !onionClean.isEmpty();
        if (hasI2p && hasTor) {
            // 双通道并行竞速：谁先连通用谁；失败的一路继续失败也不会影响已成功的连接。
            final BlockingQueue<Object[]> results = new LinkedBlockingQueue<>();
            final AtomicBoolean claimed = new AtomicBoolean(false);
            Thread i2pThread = new Thread(() -> {
                Socket s = null;
                try {
                    s = new I2pSamTransport(ip).dial(
                            new Endpoint("i2p", i2pClean, i2pPort, 100, 0), DM_CONNECT_TIMEOUT_MS);
                    if (claimed.compareAndSet(false, true)) {
                        results.offer(new Object[]{s, null});
                    } else {
                        closeQuietly(s);
                    }
                } catch (Throwable e) {
                    results.offer(new Object[]{null, e});
                }
            }, "sc-dial-i2p");
            Thread torThread = new Thread(() -> {
                Socket s = null;
                try {
                    s = getTorTransport().dial(
                            new Endpoint("tor", onionClean, onionPort, 100, 0), DM_CONNECT_TIMEOUT_MS);
                    if (claimed.compareAndSet(false, true)) {
                        results.offer(new Object[]{s, null});
                    } else {
                        closeQuietly(s);
                    }
                } catch (Throwable e) {
                    results.offer(new Object[]{null, e});
                }
            }, "sc-dial-tor");
            i2pThread.setDaemon(true);
            torThread.setDaemon(true);
            i2pThread.start();
            torThread.start();
            Throwable last = null;
            try {
                for (int i = 0; i < 2; i++) {
                    Object[] result = results.poll(
                            DM_CONNECT_TIMEOUT_MS + 2000L, TimeUnit.MILLISECONDS);
                    if (result == null) break;
                    if (result[0] != null) return (Socket) result[0];
                    last = (Throwable) result[1];
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                claimed.set(true);
                throw new Exception("连接被取消");
            } catch (Throwable e) {
                claimed.set(true);
                throw e;
            }
            claimed.set(true);
            if (last instanceof Exception) throw (Exception) last;
            if (last != null) throw new Exception(safeMessage(last));
            throw new Exception("Tor / I2P 连接超时");
        }
        Throwable last = null;
        if (hasI2p) {
            try {
                return new I2pSamTransport(ip).dial(
                        new Endpoint("i2p", i2pClean, i2pPort, 100, 0), DM_CONNECT_TIMEOUT_MS);
            } catch (Throwable e) {
                last = e;
                Diag.log(app, "i2p dm connect: " + safeMessage(e));
            }
        }
        if (hasTor) {
            try {
                return getTorTransport().dial(
                        new Endpoint("tor", onionClean, onionPort, 100, 0), DM_CONNECT_TIMEOUT_MS);
            } catch (Throwable e) {
                if (last != null) e.addSuppressed(last);
                last = e;
            }
        }
        if (last instanceof Exception) throw (Exception) last;
        if (last != null) throw new Exception(safeMessage(last));
        throw new Exception("联系人没有可用的收件地址");
    }

    private Socket connectGroupRetry(String onion, String groupI2p, long maxMillis) throws Exception {
        long deadline = maxMillis > 0 ? System.currentTimeMillis() + maxMillis : 0;
        Exception last = null;
        while (!stopRequested) {
            try {
                return connectDual(onion, ONION_PORT, groupI2p, 0);
            } catch (Exception e) {
                last = e;
                if (maxMillis > 0 && System.currentTimeMillis() > deadline) break;
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        throw last == null ? new Exception("连接已取消") : last;
    }

    private boolean deliverDirect(String peerId, String text, long ts, String deliveryId) {
        String onion;
        String i2p;
        synchronized (lock) {
            onion = personOnionLocked(peerId);
            i2p = personI2pLocked(peerId);
        }
        if ((onion == null || onion.isEmpty()) && (i2p == null || i2p.isEmpty())) return false;

        // 已有长连接：直接在同一 Double Ratchet 会话上发送，避免每条消息重新握手。
        DmLink existing;
        synchronized (lock) { existing = dmLinks.get(peerId); }
        if (existing != null
                && System.currentTimeMillis() - existing.lastUsed
                > (DM_LINK_IDLE_SECONDS - 30) * 1000L) {
            dropDmLink(peerId, existing);
            existing.peer.close();
            existing = null;
        }
        if (existing != null) {
            try {
                sendDmOnLink(existing, peerId, text, ts, deliveryId);
                return true;
            } catch (Throwable e) {
                dropDmLink(peerId, existing);
                existing.peer.close();
                Diag.log(app, "dm link retry: " + safeMessage(e));
            }
        }
        if (tryNewDmConnection(peerId, onion, i2p, text, ts, deliveryId)) return true;
        if (onion != null && !onion.isEmpty()
                && tryNewDmConnection(peerId, onion, "", text, ts, deliveryId)) return true;
        if (i2p != null && !i2p.isEmpty()
                && tryNewDmConnection(peerId, "", i2p, text, ts, deliveryId)) return true;
        return false;
    }

    private boolean tryNewDmConnection(String peerId, String onion, String i2p,
                                       String text, long ts, String deliveryId) {
        Socket s = null;
        Peer p = null;
        try {
            s = connectDual(onion, INBOX_PORT, i2p, 0);
            p = sendDmOverSocket(s, peerId, text, ts, deliveryId);
            storeDmLink(peerId, p);
            return true;
        } catch (Throwable e) {
            if (p != null) p.close();
            else closeQuietly(s);
            Diag.log(app, "dm deliver retry: " + safeMessage(e));
            return false;
        }
    }

    private JSONObject buildDmJson(String peerId, String text, long ts, String deliveryId)
            throws Exception {
        JSONObject js = new JSONObject();
        js.put("sc", 1);
        js.put("kind", "dm");
        js.put("from", myName);
        js.put("fromId", myId);
        js.put("fromOnion", myOnion);
        js.put("fromAvatar", myAvatarSpec == null ? "" : myAvatarSpec);
        js.put("fromI2p", myI2pDest == null ? "" : myI2pDest);
        js.put("to", peerId);
        js.put("text", text);
        js.put("ts", ts);
        js.put("id", deliveryId == null || deliveryId.isEmpty() ? newId() : deliveryId);
        return js;
    }

    private void sendDmOnLink(DmLink link, String peerId, String text, long ts,
                              String deliveryId) throws Exception {
        link.peer.sock.setSoTimeout(DM_CONNECT_TIMEOUT_MS);
        link.peer.sendText(buildDmJson(peerId, text, ts, deliveryId).toString());
        String ack = link.peer.reader.readLine();
        if (ack == null) throw new Exception("no ack");
        link.lastUsed = System.currentTimeMillis();
        markDmDelivered(peerId, deliveryId);
    }

    /** 在刚建立的连接上完成首条 DM 的握手、发送并等待 ack；成功后保留连接。 */
    private Peer sendDmOverSocket(Socket s, String peerId, String text, long ts,
                                  String deliveryId) throws Exception {
        Peer p = new Peer();
        p.sock = s;
        p.id = peerId;
        p.reader = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        p.out = s.getOutputStream();
        s.setSoTimeout(15000);
        String line = p.reader.readLine();
        if (line == null) throw new Exception("no bundle");
        JSONObject hello = new JSONObject(line);
        if (!"bundle".equals(hello.optString("type"))) throw new Exception("not a bundle");
        JSONObject bundle = hello.getJSONObject("bundle");
        PreKeyStore.ParsedBundle parsed = PreKeyStore.verifyBundle(bundle);
        if (!peerId.equals(Primitives.fingerprint(parsed.ikEd))) {
            throw new Exception("对方身份指纹不匹配");
        }
        Identity identity = ProfileStore.loadOrCreateIdentity(profileDir);
        JSONObject js = buildDmJson(peerId, text, ts, deliveryId);
        Session.InitResult ir = Session.buildInit(
                identity, bundle, js.toString().getBytes(StandardCharsets.UTF_8));
        p.session = ir.session;
        p.sendRaw(ir.initMessage.toString());
        String ack = p.reader.readLine();
        if (ack == null) throw new Exception("no ack");
        markDmDelivered(peerId, deliveryId);
        return p;
    }

    private void storeDmLink(String peerId, Peer p) {
        synchronized (lock) {
            DmLink old = dmLinks.put(peerId, new DmLink(peerId, p));
            if (old != null && old.peer != p) old.peer.close();
        }
    }

    private void dropDmLink(String peerId, DmLink link) {
        synchronized (lock) {
            if (dmLinks.get(peerId) == link) dmLinks.remove(peerId);
        }
    }

    private void markDmDelivered(String peerId, String deliveryId) {
        synchronized (lock) {
            if (deliveryId != null) {
                for (int i = 0; i < outbox.size(); i++) {
                    OutboxEntry o = outbox.get(i);
                    if (o.id.equals(deliveryId)) {
                        outbox.remove(i);
                        markOutboxDeliveredLocked(o.id);
                        saveLocalDmsLocked();
                        break;
                    }
                }
            }
        }
        postChanged();
    }

    private void saveLocalDmsLocked() {
        try {
            JSONObject o = new JSONObject();
            JSONArray msgs = new JSONArray();
            for (Map.Entry<String, List<Message>> e : dmMessages.entrySet()) {
                for (Message m : e.getValue()) {
                    JSONObject mj = new JSONObject();
                    mj.put("peer", e.getKey());
                    mj.put("dir", m.dir);
                    mj.put("from", m.from);
                    mj.put("fromId", m.fromId);
                    mj.put("text", m.text);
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
                j.put("peer", x.peer);
                j.put("text", x.text);
                j.put("ts", x.ts);
                ob.put(j);
            }
            o.put("outbox", ob);
            writeJson(new File(filesDir, "dm_local.json"), o);
        } catch (Throwable e) {
            Diag.log(app, "save dm: " + e);
        }
    }

    private void loadLocalDmsLocked() {
        boolean migrated = false;
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            if (LegacyImportWriter.isCompleted(coreDb.getWritableDatabase())) {
                migrated = true;
                loadDmsFromCoreLocked();
            }
        } catch (Throwable e) {
            Diag.log(app, "load dms core: " + e);
        }
        loadOutboxFromCoreLocked();
        JSONObject o = readJson(new File(filesDir, "dm_local.json"));
        if (o != null) {
            JSONArray msgs = o.optJSONArray("msgs");
            if (msgs == null) msgs = new JSONArray();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String peer = m.optString("peer");
                String dir = m.optString("dir", "in");
                String fromId = m.optString("fromId", "");
                String from = m.optString("from", "");
                String text = m.optString("text", "");
                long ts = m.optLong("ts", 0);
                if (migrated) {
                    // alpha.8→alpha.9 之间可能已有未镜像到新库的私聊，补齐并写 live 表。
                    if (!hasDmEquivalentLocked(peer, dir, fromId, text, ts)) {
                        addDmMessageLocked(peer, dir, fromId, from, text, ts,
                                m.optString("id", null), m.optBoolean("read", true), true);
                    }
                } else {
                    addDmMessageLocked(peer, dir, fromId, from, text, ts,
                            m.optString("id", null), m.optBoolean("read", true), false);
                }
            }
        }
        JSONArray ob = o == null ? null : o.optJSONArray("outbox");
        reconcileJsonOutboxLocked(ob);
    }

    /** 迁移完成后从新库恢复所有私聊；旧 JSON 只继续承载尚未发送的 outbox。 */
    private boolean loadDmsFromCoreLocked() {
        int count = 0;
        String sql = "SELECT conversation_key, direction, author_id, author_name, text, "
                + "timestamp, read_flag, id FROM all_messages "
                + "WHERE conversation_type='dm' ORDER BY timestamp ASC, id ASC";
        try (Cursor c = coreDb.getReadableDatabase().rawQuery(sql, null)) {
            while (c.moveToNext()) {
                addDmMessageLocked(c.getString(0), c.getString(1), c.getString(2),
                        c.getString(3), c.getString(4), c.getLong(5), c.getString(7),
                        c.getInt(6) > 0, false);
                count++;
            }
        }
        return count > 0;
    }

    private boolean outboxHasIdLocked(String id) {
        for (OutboxEntry e : outbox) {
            if (e.id != null && e.id.equals(id)) return true;
        }
        return false;
    }

    private boolean persistOutboxToCoreLocked(OutboxEntry entry) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            org.securechat.mobile.core.OutboxItem item =
                    new org.securechat.mobile.core.OutboxItem(
                            entry.id, "", entry.peer, "dm", entry.peer,
                            (entry.text == null ? "" : entry.text).getBytes(StandardCharsets.UTF_8),
                            entry.ts > 0 ? entry.ts : System.currentTimeMillis());
            return coreDb.enqueueOutbox(item);
        } catch (Throwable e) {
            Diag.log(app, "enqueue outbox db: " + e);
            return false;
        }
    }

    private void enqueueOutboxLocked(OutboxEntry entry) {
        if (!outboxHasIdLocked(entry.id)) outbox.add(entry);
        persistOutboxToCoreLocked(entry);
        synchronized (outboxWake) { outboxWake.notifyAll(); }
    }

    private void markOutboxDeliveredLocked(String id) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            coreDb.markOutboxSucceeded(id, System.currentTimeMillis());
        } catch (Throwable e) {
            Diag.log(app, "mark outbox done: " + e);
        }
    }

    private void loadOutboxFromCoreLocked() {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            String sql = "SELECT id, target, payload, created_at FROM outbox "
                    + "WHERE state IN ('pending','failed') ORDER BY created_at ASC, id ASC";
            try (Cursor c = coreDb.getReadableDatabase().rawQuery(sql, null)) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    if (outboxHasIdLocked(id)) continue;
                    byte[] payload = c.getBlob(2);
                    String text = payload == null ? "" : new String(payload, StandardCharsets.UTF_8);
                    outbox.add(new OutboxEntry(id, c.getString(1), text, c.getLong(3)));
                }
            }
        } catch (Throwable e) {
            Diag.log(app, "load outbox db: " + e);
        }
    }

    private void reconcileJsonOutboxLocked(JSONArray ob) {
        if (ob == null) return;
        for (int i = 0; i < ob.length(); i++) {
            JSONObject j = ob.optJSONObject(i);
            if (j == null) continue;
            OutboxEntry entry = new OutboxEntry(j.optString("peer"), j.optString("text"),
                    j.optLong("ts", 0));
            if (outboxHasIdLocked(entry.id)) continue;
            try {
                if (coreDb == null) coreDb = new CommunityDatabase(app);
                if (coreDb.getOutbox(entry.id) != null) continue;
            } catch (Throwable ignored) {}
            outbox.add(entry);
            persistOutboxToCoreLocked(entry);
        }
    }

    private void registerActiveSession(String kind, String id, String title, String groupKey,
                                       String onion, String fpr) {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            if (sessionRegistry == null) sessionRegistry = new SessionRegistry(coreDb);
            long now = System.currentTimeMillis();
            String config = "";
            try {
                JSONObject cfg = new JSONObject();
                cfg.put("role", kind);
                cfg.put("useBridge", sessionUseBridge);
                if ("join".equals(kind) && inviteI2p != null && !inviteI2p.isEmpty()) {
                    cfg.put("groupI2p", inviteI2p);
                }
                config = cfg.toString();
            } catch (Exception ignored) {}
            sessionRegistry.upsert(new SessionRecord(id, kind, title, groupKey,
                    onion, fpr, true, config, now, now, now));
        } catch (Throwable e) {
            Diag.log(app, "register session: " + e);
        }
    }

    private void clearActiveSessionRegistry() {
        try {
            if (coreDb == null) coreDb = new CommunityDatabase(app);
            if (sessionRegistry == null) sessionRegistry = new SessionRegistry(coreDb);
            sessionRegistry.clearActive(System.currentTimeMillis());
        } catch (Throwable e) {
            Diag.log(app, "clear active session: " + e);
        }
    }

    private File groupKeyFile(String fpr) {
        String safe = (fpr == null ? "" : fpr).replaceAll("[^A-Za-z0-9-]", "_");
        return new File(filesDir, "group_key_" + safe + ".json");
    }

    private String loadGroupKey(String fpr) {
        JSONObject o = readJson(groupKeyFile(fpr));
        return o == null ? "" : unprotectGroupKey(o.optString("key", ""));
    }

    private void saveGroupKey(String fpr, String key) {
        if (key == null || key.isEmpty()) return;
        try {
            File f = groupKeyFile(fpr);
            JSONObject o = readJson(f);
            if (o == null) o = new JSONObject();
            o.put("key", protectGroupKey(key));
            writeJson(f, o);
        } catch (Throwable e) {
            Diag.log(app, "save group key: " + e);
        }
    }

    private String protectGroupKey(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            return SecretVault.encrypt(app, raw);
        } catch (Throwable e) {
            Diag.log(app, "protect group key: " + e);
            return raw;
        }
    }

    private String unprotectGroupKey(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        if (!SecretVault.isEncrypted(stored)) return stored;
        try {
            return SecretVault.decrypt(app, stored);
        } catch (Throwable e) {
            Diag.log(app, "unprotect group key: " + e);
            return "";
        }
    }

    private byte[] loadGroupPub(String fpr) {
        try {
            JSONObject o = readJson(groupKeyFile(fpr));
            if (o == null) return null;
            String pub = o.optString("pub", "");
            if (pub.isEmpty()) return null;
            byte[] bytes = Primitives.b64d(pub);
            return bytes != null && bytes.length == 32 ? bytes : null;
        } catch (Throwable e) {
            return null;
        }
    }

    private void saveGroupPub(String fpr, byte[] pub) {
        if (pub == null || pub.length != 32) return;
        try {
            File f = groupKeyFile(fpr);
            JSONObject o = readJson(f);
            if (o == null) o = new JSONObject();
            o.put("pub", Primitives.b64e(pub));
            writeJson(f, o);
        } catch (Throwable e) {
            Diag.log(app, "save group pub: " + e);
        }
    }

    private File replicaPeersFile(String fpr) {
        String safe = (fpr == null ? "" : fpr).replaceAll("[^A-Za-z0-9-]", "_");
        return new File(filesDir, "group_peers_" + safe + ".json");
    }

    private Map<String, String> loadReplicaPeers(String fpr) {
        Map<String, String> out = new LinkedHashMap<>();
        JSONObject o = readJson(replicaPeersFile(fpr));
        if (o == null) return out;
        JSONObject members = o.optJSONObject("members");
        if (members == null) return out;
        for (java.util.Iterator<String> it = members.keys(); it.hasNext(); ) {
            String id = it.next();
            String onion = members.optString(id, "");
            if (id != null && !id.isEmpty() && onion != null && !onion.isEmpty()) {
                out.put(id, onion);
            }
        }
        return out;
    }

    private void saveReplicaPeers(String fpr) {
        try {
            JSONObject o = new JSONObject();
            JSONObject members = new JSONObject();
            synchronized (lock) {
                for (Map.Entry<String, String> e : memberOnions.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty()
                            && e.getValue() != null && !e.getValue().isEmpty()) {
                        members.put(e.getKey(), e.getValue());
                    }
                }
            }
            o.put("members", members);
            writeJson(replicaPeersFile(fpr), o);
        } catch (Throwable e) {
            Diag.log(app, "save replica peers: " + e);
        }
    }

    /** 同步端点鉴权用：按 groupId 查找本机为该群保存的 32 字节群密钥。 */
    private byte[] syncGroupKeyFor(String groupId) {
        if (groupId == null || !groupId.startsWith("group:")) return null;
        String hostFpr = groupId.substring("group:".length());
        if (hostFpr.isEmpty()) return null;
        try {
            synchronized (lock) {
                if (!groupKeyB64.isEmpty()
                        && (hostFpr.equals(inviteFpr) || hostFpr.equals(myId))) {
                    byte[] key = Primitives.b64d(groupKeyB64);
                    if (key != null && key.length == 32) return key;
                }
            }
            String keyB64 = loadGroupKey(hostFpr);
            if (keyB64.isEmpty()) return null;
            byte[] key = Primitives.b64d(keyB64);
            return key != null && key.length == 32 ? key : null;
        } catch (Throwable e) {
            return null;
        }
    }

    private void saveRole(String role, String name, boolean bridge, String onion, String fpr) {
        try {
            JSONObject o = new JSONObject();
            o.put("role", role);
            o.put("name", name);
            o.put("useBridge", bridge);
            if (onion != null) o.put("onion", onion);
            if (fpr != null) o.put("fpr", fpr);
            if (inviteI2p != null && !inviteI2p.isEmpty()) {
                o.put("groupI2p", inviteI2p);
            }
            writeJson(new File(filesDir, "group_role.json"), o);
        } catch (Throwable ignored) {}
    }

    // ---- Tor 绑定（与 ChatController 相同的逻辑） ----

    private void writeTorrc(boolean hidden, int localPort, int inboxPort, int syncPort,
                            boolean useBridge) throws Exception {
        File torrc = TorService.getTorrc(app);
        File parent = torrc.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        StringBuilder sb = new StringBuilder();
        sb.append("Log notice file ").append(new File(filesDir, "tor.log").getAbsolutePath()).append('\n');
        if (true) {
            if (!hsDir.exists() && !hsDir.mkdirs()) throw new Exception("无法创建隐藏服务目录");
            try { Os.chmod(hsDir.getAbsolutePath(), 0700); } catch (Exception ignored) {}
            sb.append("HiddenServiceDir ").append(hsDir.getAbsolutePath()).append('\n');
            if (localPort > 0) {
                sb.append("HiddenServicePort ").append(ONION_PORT)
                        .append(" 127.0.0.1:").append(localPort).append('\n');
            }
            sb.append("HiddenServicePort ").append(INBOX_PORT)
                    .append(" 127.0.0.1:").append(inboxPort).append('\n');
            if (syncPort > 0) {
                sb.append("HiddenServicePort ").append(SYNC_PORT)
                        .append(" 127.0.0.1:").append(syncPort).append('\n');
            }
        }
        if (useBridge) {
            File plugin = new File(app.getApplicationInfo().nativeLibraryDir, "libsnowflake.so");
            if (!plugin.exists()) throw new Exception("未找到 Snowflake 组件，请安装新版 APK");
            try {
                File cert = new File(filesDir, "cacert.pem");
                if (!cert.exists() || cert.length() < 1024) copyAsset("ca-certificates.crt", cert);
                Os.setenv("SSL_CERT_FILE", cert.getAbsolutePath(), true);
                Os.setenv("SSL_CERT_DIR",
                        "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts", true);
                Os.setenv("TMPDIR", app.getCacheDir().getAbsolutePath(), true);
            } catch (Throwable ignored) {}
            sb.append("UseBridges 1\n");
            sb.append("ClientTransportPlugin snowflake exec ")
                    .append(plugin.getAbsolutePath())
                    .append(" -url https://snowflake-broker.torproject.net/")
                    .append(" -ice stun:stun.l.google.com:19302 -max 3\n");
            sb.append("Bridge snowflake 192.0.2.3:1 2B280B23E1107BB62ABFC40DDCC8824814F80A72\n");
        }
        FileWriter w = new FileWriter(torrc, false);
        try {
            w.write(sb.toString());
        } finally {
            w.close();
        }
        Diag.log(app, "torrc written bridge=" + useBridge);
    }

    private boolean beginTor() {
        torError = null;
        torCircuitOn = false;
        torServiceReady = false;
        torSocksPort = -1;
        Updater.setTorSocksPort(-1);
        torPortTries = 0;
        torService = null;
        torLatch = new CountDownLatch(1);

        torReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String action = intent.getAction();
                if (TorService.ACTION_ERROR.equals(action)) {
                    String msg = intent.getStringExtra(Intent.EXTRA_TEXT);
                    torError = (msg == null || msg.isEmpty()) ? "Tor 出错" : msg;
                    Diag.log(app, "Tor error broadcast: " + torError);
                    CountDownLatch latch = torLatch;
                    if (latch != null) latch.countDown();
                } else if (TorService.ACTION_STATUS.equals(action)) {
                    String st = intent.getStringExtra(TorService.EXTRA_STATUS);
                    Diag.log(app, "Tor status: " + st);
                    if (TorService.STATUS_ON.equals(st)) {
                        torCircuitOn = true;
                        trySignalTorReady();
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(TorService.ACTION_STATUS);
        filter.addAction(TorService.ACTION_ERROR);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(torReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(torReceiver, filter);
            }
            torRegistered = true;
        } catch (Throwable e) {
            torError = "注册 Tor 状态监听失败: " + safeMessage(e);
            torLatch.countDown();
            return false;
        }

        torConn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                try {
                    TorService.LocalBinder binder = (TorService.LocalBinder) service;
                    torService = binder.getService();
                    Diag.log(app, "TorService connected");
                } catch (Throwable e) {
                    torError = "无法获取 Tor 服务: " + safeMessage(e);
                }
                torServiceReady = torService != null;
                if (torServiceReady) {
                    trySignalTorReady();
                } else {
                    CountDownLatch latch = torLatch;
                    if (latch != null) latch.countDown();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                torService = null;
                torServiceReady = false;
                torError = "Tor 服务已断开";
                CountDownLatch latch = torLatch;
                if (latch != null) latch.countDown();
            }

            @Override
            public void onBindingDied(ComponentName name) {
                torService = null;
                torServiceReady = false;
                torError = "Tor 服务绑定失效";
                CountDownLatch latch = torLatch;
                if (latch != null) latch.countDown();
            }
        };

        boolean ok;
        try {
            Intent intent = new Intent(app, TorService.class);
            ok = app.bindService(intent, torConn, Context.BIND_AUTO_CREATE);
            if (ok) {
                try {
                    Intent svc = new Intent(app, TorService.class);
                    if (Build.VERSION.SDK_INT >= 26) {
                        app.startForegroundService(svc);
                    } else {
                        app.startService(svc);
                    }
                } catch (Throwable e) {
                    Diag.log(app, "startForegroundService failed: " + safeMessage(e));
                }
            }
        } catch (Throwable e) {
            torError = "无法绑定 Tor 服务: " + safeMessage(e);
            ok = false;
        }
        if (ok) {
            torBound = true;
        } else {
            if (torError == null) torError = "无法启动 Tor 服务";
            unregisterTorReceiver();
            torLatch.countDown();
        }
        Diag.log(app, "bindService ok=" + ok + " err=" + torError);
        return ok;
    }

    private void trySignalTorReady() {
        TorService svc = torService;
        CountDownLatch latch = torLatch;
        if (svc == null || !torCircuitOn || latch == null) return;
        int port = -1;
        try { port = svc.getSocksPort(); } catch (Exception ignored) {}
        if (port > 0) {
            torSocksPort = port;
            Updater.setTorSocksPort(port);
            Diag.log(app, "Tor ready port=" + port);
            latch.countDown();
            return;
        }
        torPortTries++;
        if (torPortTries > 50) {
            torError = "Tor SOCKS 端口未就绪";
            latch.countDown();
            return;
        }
        main.postDelayed(this::trySignalTorReady, 200);
    }

    private void unregisterTorReceiver() {
        if (torRegistered) {
            try {
                app.unregisterReceiver(torReceiver);
            } catch (Exception ignored) {}
            torRegistered = false;
        }
    }

    private void teardownTor() {
        unregisterTorReceiver();
        if (torBound) {
            try {
                app.unbindService(torConn);
            } catch (Exception ignored) {}
            torBound = false;
        }
        try {
            app.stopService(new Intent(app, TorService.class));
        } catch (Exception ignored) {}
        torService = null;
        torServiceReady = false;
        torCircuitOn = false;
        Updater.setTorSocksPort(-1);
        CountDownLatch latch = torLatch;
        if (latch != null) latch.countDown();
        torLatch = null;
        torConn = null;
        torReceiver = null;
    }

    /**
     * 等待 Tor 或 I2P 任意一条通道就绪；两者是平级通道，不要求先等 Tor。
     * 若其中一条仍在启动且另一条已可用，立即放行，后续连接自行选择可用通道。
     */
    private void waitAnyTransportReady(long epoch) throws Exception {
        if (torLatch == null) throw new Exception("节点尚未启动");
        long deadline = System.currentTimeMillis() + TOR_TIMEOUT_SECONDS * 1000L;
        while (!stopRequested && runEpoch.get() == epoch) {
            boolean torReady;
            boolean i2pReady;
            synchronized (lock) {
                torReady = torSocksPort > 0;
                i2pReady = i2pClient != null;
            }
            if (torReady || i2pReady) return;
            boolean i2pOn = Prefs.i2pEnabled(app);
            String i2pErr = i2pStatus == null ? "" : i2pStatus;
            if (torError != null && (!i2pOn || i2pErr.startsWith("I2P 路由失败"))) {
                throw new Exception("Tor/I2P 均未就绪: Tor " + torError
                        + (i2pOn ? "；" + i2pErr : "；I2P 已关闭"));
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new Exception("Tor/I2P 启动超时（Tor: " + (torError == null ? "等待中" : torError)
                        + "；I2P: " + (i2pErr.isEmpty() ? "等待中" : i2pErr) + "）"
                        + torLogTail());
            }
            try { Thread.sleep(100L); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Exception("等待节点启动被中断");
            }
        }
        throw new Exception("节点启动已取消");
    }

    private void waitTorReady() throws Exception {
        CountDownLatch latch = torLatch;
        if (latch == null) throw new Exception("Tor 尚未启动");
        boolean ok = latch.await(TOR_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Diag.log(app, "waitTorReady ok=" + ok + " torError=" + torError);
        if (torError != null) throw new Exception("Tor: " + torError);
        if (!ok) throw new Exception(
                "Tor 启动超时（Snowflake 首次可能需要几分钟）。请重置后重试。" + torLogTail());
        if (torSocksPort <= 0) throw new Exception("Tor SOCKS 端口未就绪");
    }

    // ---- 工具 ----

    private static JSONObject parseInner(String plain) {
        if (plain == null || !plain.startsWith("{")) return null;
        try {
            JSONObject o = new JSONObject(plain);
            return o.optInt("sc", 0) == 1 ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String sanitizeName(String name, String fallbackId) {
        if (name == null) name = "";
        name = name.trim().replaceAll("[\\r\\n\\t]+", " ");
        if (name.length() > 24) name = name.substring(0, 24);
        if (name.isEmpty()) name = fallbackId == null ? "无名" : "成员-" + fallbackId;
        return name;
    }

    private static String shortId(String id) {
        if (id == null) return "????";
        int dash = id.indexOf('-');
        return dash > 0 ? id.substring(0, dash) : id.substring(0, Math.min(4, id.length()));
    }

    private static String normalizeFpr(String s) {
        return s.replace("-", "").replace(" ", "").toLowerCase(Locale.ROOT);
    }

    private void closePeers() {
        List<Peer> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(peers);
            peers.clear();
        }
        for (Peer p : snapshot) p.close();
    }

    private void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void closeQuietly(ServerSocket s) {
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void deleteQuietly(File f) {
        try { f.delete(); } catch (Exception ignored) {}
    }

    private void appendSystem(String text) {
        synchronized (lock) {
            addGroupMessageLocked(new Message("sys", "", "", text,
                    System.currentTimeMillis(), newId(), true));
        }
        postChanged();
    }

    private void setError(String msg) {
        synchronized (lock) {
            status = "error";
            error = msg;
        }
        postChanged();
    }

    private void postChanged() {
        main.post(() -> {
            if (listener != null) listener.onChanged();
        });
    }

    private String torLogTail() {
        try {
            File f = new File(filesDir, "tor.log");
            if (!f.exists()) return "";
            byte[] buf = new byte[(int) Math.min(f.length(), 2048)];
            FileInputStream in = new FileInputStream(f);
            try {
                long skip = f.length() - buf.length;
                while (skip > 0) {
                    long s = in.skip(skip);
                    if (s <= 0) break;
                    skip -= s;
                }
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                in.close();
            }
            String s = new String(buf, StandardCharsets.UTF_8).trim().replace('\n', ' ');
            if (s.length() > 320) s = s.substring(s.length() - 320);
            return s.isEmpty() ? "" : " [" + s + "]";
        } catch (Throwable e) {
            return "";
        }
    }

    private void copyAsset(String name, File out) throws Exception {
        InputStream in = app.getAssets().open(name);
        FileOutputStream fos = new FileOutputStream(out);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            fos.close();
        }
    }

    private static JSONObject readJson(File f) {
        if (f == null || !f.exists()) return null;
        try {
            return new JSONObject(JsonFileCodec.readText(f));
        } catch (Throwable e) {
            return null;
        }
    }

    private static void writeJson(File f, JSONObject o) throws Exception {
        JsonFileCodec.writeText(f, o.toString());
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    private static String safeMessage(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    private static String friendlyError(Exception e) {
        String m = safeMessage(e);
        if (m.contains("错误码 4") || m.contains("错误码 3")) {
            return "连不上群主（对方不在线，或群聊尚未就绪）。请稍后重试";
        }
        return m;
    }

    private static Socket socks5Connect(String proxyHost, int proxyPort,
                                        String destHost, int destPort) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(proxyHost, proxyPort), 30000);
            s.setSoTimeout(120000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{5, 1, 0});
            out.flush();
            byte[] resp = readN(in, 2);
            if (resp[0] != 5 || resp[1] != 0) throw new IOException("SOCKS5 认证失败");
            byte[] host = destHost.getBytes(StandardCharsets.US_ASCII);
            if (host.length > 255) throw new IOException("目标域名过长");
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(5);
            req.write(1);
            req.write(0);
            req.write(3);
            req.write(host.length);
            req.write(host);
            req.write((destPort >> 8) & 0xFF);
            req.write(destPort & 0xFF);
            out.write(req.toByteArray());
            out.flush();
            byte[] head = readN(in, 4);
            if (head[0] != 5) throw new IOException("SOCKS5 应答版本错误");
            if (head[1] != 0) throw new IOException("SOCKS5 连接失败（错误码 " + head[1] + "）");
            int atyp = head[3] & 0xFF;
            if (atyp == 1) {
                readN(in, 6);
            } else if (atyp == 3) {
                int len = readN(in, 1)[0] & 0xFF;
                readN(in, len + 2);
            } else if (atyp == 4) {
                readN(in, 18);
            } else {
                throw new IOException("SOCKS5 地址类型错误");
            }
            s.setSoTimeout(0);
            return s;
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) {}
            throw (e instanceof IOException) ? (IOException) e : new IOException(e);
        }
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("SOCKS5 连接被关闭");
            off += r;
        }
        return buf;
    }
}
