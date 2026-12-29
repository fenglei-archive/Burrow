import org.json.JSONObject;
import org.securechat.desktop.core.BurrowCore;
import org.securechat.desktop.core.Invites;
import org.securechat.desktop.core.Models.Contact;
import org.securechat.desktop.core.Models.Conversation;
import org.securechat.desktop.core.Models.GroupMember;
import org.securechat.desktop.core.Models.Message;
import org.securechat.desktop.core.Models.Settings;
import org.securechat.desktop.core.Socks5;
import org.securechat.desktop.crypto.Identity;
import org.securechat.desktop.crypto.PreKeyStore;
import org.securechat.desktop.crypto.Primitives;
import org.securechat.desktop.crypto.Session;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * End-to-end headless test of the real desktop core over real sockets.  A tiny
 * local SOCKS5 proxy stands in for Tor and routes fake .onion names to each
 * node's local group/inbox ports, so the complete wire protocol is exercised
 * without needing the public Tor network.
 */
public class LoopbackNodeTest {
    static int checks = 0;

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static void waitFor(String label, long timeoutMs, BooleanSupplier cond) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) { checks++; return; }
            Thread.sleep(60);
        }
        throw new AssertionError("TIMEOUT waiting for: " + label);
    }

    static String onion(char c) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 56; i++) sb.append(c);
        return sb + ".onion";
    }

    static int freePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    // ---------------------------------------------------------------- tiny SOCKS5 relay

    static class Relay {
        static class Route { int groupPort, inboxPort; }
        final ServerSocket server;
        final Map<String, Route> routes = new ConcurrentHashMap<>();
        final Set<String> offline = ConcurrentHashMap.newKeySet();

        Relay() throws Exception {
            server = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket c = server.accept();
                        Thread h = new Thread(() -> handle(c));
                        h.setDaemon(true);
                        h.start();
                    } catch (Exception e) { break; }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        int port() { return server.getLocalPort(); }

        void add(String onion, int groupPort, int inboxPort) {
            Route r = new Route();
            r.groupPort = groupPort; r.inboxPort = inboxPort;
            routes.put(onion, r);
        }

        static int readN(InputStream in, int n) throws Exception {
            byte[] b = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r < 0) throw new Exception("eof");
                off += r;
            }
            return n;
        }

        static void readFully(InputStream in, byte[] b) throws Exception {
            int off = 0;
            while (off < b.length) {
                int r = in.read(b, off, b.length - off);
                if (r < 0) throw new Exception("eof");
                off += r;
            }
        }

        void handle(Socket c) {
            try (Socket s = c) {
                s.setSoTimeout(15000);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                int ver = in.read();
                int nm = in.read();
                if (ver != 5 || nm < 0) return;
                readN(in, nm);
                out.write(new byte[]{5, 0});
                out.flush();
                int v = in.read(), cmd = in.read(), rsv = in.read(), atyp = in.read();
                if (v != 5 || cmd != 1) return;
                String host;
                if (atyp == 3) {
                    int len = in.read();
                    byte[] hb = new byte[len];
                    readFully(in, hb);
                    host = new String(hb, StandardCharsets.US_ASCII);
                } else if (atyp == 1) {
                    byte[] hb = new byte[4];
                    readFully(in, hb);
                    host = InetAddress.getByAddress(hb).getHostAddress();
                } else return;
                byte[] pb = new byte[2];
                readFully(in, pb);
                int port = ((pb[0] & 0xFF) << 8) | (pb[1] & 0xFF);
                Route r = routes.get(host);
                if (r == null || offline.contains(host)) {
                    out.write(new byte[]{5, 1, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                int local = port == 9001 ? r.inboxPort : (port == 9000 ? r.groupPort : -1);
                if (local <= 0) {
                    out.write(new byte[]{5, 1, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                Socket up;
                try { up = new Socket("127.0.0.1", local); }
                catch (Exception e) {
                    out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                out.flush();
                Thread t = new Thread(() -> pipe(s, up));
                t.setDaemon(true);
                t.start();
                pipe(up, s);
            } catch (Exception ignored) {}
        }

        static void pipe(Socket a, Socket b) {
            try {
                InputStream in = a.getInputStream();
                OutputStream out = b.getOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) { out.write(buf, 0, n); out.flush(); }
            } catch (Exception ignored) {
            } finally {
                try { a.close(); } catch (Exception ignored) {}
                try { b.close(); } catch (Exception ignored) {}
            }
        }

        void close() { try { server.close(); } catch (Exception ignored) {} }
    }

    // ---------------------------------------------------------------- test body

    public static void main(String[] args) throws Exception {
        Relay relay = new Relay();
        File root = Files.createTempDirectory("burrow-loopback").toFile();
        File dataA = new File(root, "A"), dataB = new File(root, "B");
        dataA.mkdirs(); dataB.mkdirs();

        String onionA = onion('a'), onionB = onion('b');
        int groupA = freePort(), inboxA = freePort(), groupB = freePort(), inboxB = freePort();
        relay.add(onionA, groupA, inboxA);
        relay.add(onionB, groupB, inboxB);

        BurrowCore a = new BurrowCore(dataA, false, relay.port(), inboxA, groupA, onionA);
        BurrowCore b = new BurrowCore(dataB, false, relay.port(), inboxB, groupB, onionB);
        a.start(); b.start();
        check(a.getNodeStatus().contains("在线"), "node A online");
        check(b.getSelfOnion().equals(onionB), "identity B onion");

        Invites.Invite ca = Invites.parse(a.getMyCardText());
        check(ca.onion.equals(onionA) && ca.fpr.equals(a.getMyFpr()), "card parses (A)");
        Invites.Invite cb = Invites.parse(b.getMyCardText());
        check(cb.onion.equals(onionB) && cb.fpr.equals(b.getMyFpr()), "card parses (B)");
        check(!a.getMyFpr().equals(b.getMyFpr()), "distinct identities");
        check(ca.fpr.matches("[a-z2-7]{4}(?:-[a-z2-7]{4}){3}"), "fingerprint format");

        // contact validation and persistence
        check(a.addContact("B", onionB, b.getMyFpr()) == null, "add B at A");
        check(a.addContact("bad", onionB, "abcd") != null, "reject bad fingerprint");
        check(b.addContact("A", onionA, a.getMyFpr()) == null, "add A at B");

        // -------- direct message over inbox 9001
        check(a.sendDirect(b.getMyFpr(), "你好 B，这是第一条私聊") == null, "send A->B");
        waitFor("A's DM acked", 8000, () -> !hasPending(a, b.getMyFpr(), "你好 B，这是第一条私聊"));
        waitFor("B received DM", 8000, () -> findMessage(b.getMessages("dm:" + a.getMyFpr()), "你好 B，这是第一条私聊") != null);
        Contact cbContact = contactOf(b, a.getMyFpr());
        check(cbContact != null && "A".equals(cbContact.name), "B kept contact name");
        check(cbContact.unread >= 1, "unread incremented");
        check(findMessage(b.getMessages("dm:" + a.getMyFpr()), "你好 B，这是第一条私聊").dir.equals("in"), "DM direction in");
        b.markRead("dm:" + a.getMyFpr());
        check(contactOf(b, a.getMyFpr()).unread == 0, "markRead clears unread");
        check(b.sendDirect(a.getMyFpr(), "收到，A！") == null, "send B->A");
        waitFor("A received reply", 8000, () -> findMessage(a.getMessages("dm:" + b.getMyFpr()), "收到，A！") != null);

        // -------- inbox dedupes retried messages with the same id
        {
            String dupId = "dup-" + UUID.randomUUID();
            JSONObject dm = new JSONObject();
            dm.put("sc", 1); dm.put("kind", "dm"); dm.put("from", "A"); dm.put("fromId", a.getMyFpr());
            dm.put("fromOnion", onionA); dm.put("to", b.getMyFpr()); dm.put("text", "重复投递只应出现一次");
            dm.put("ts", System.currentTimeMillis()); dm.put("id", dupId);
            for (int i = 0; i < 2; i++) {
                Socket s = Socks5.connect("127.0.0.1", relay.port(), onionB, 9001);
                s.setSoTimeout(15000);
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                OutputStream out = s.getOutputStream();
                JSONObject hello = new JSONObject(r.readLine());
                JSONObject bundle = hello.getJSONObject("bundle");
                Session.InitResult ir = Session.buildInit(a.getIdentity(), bundle, dm.toString().getBytes(StandardCharsets.UTF_8));
                out.write((ir.initMessage + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                String ack = r.readLine();
                check(ack != null && new JSONObject(ack).optString("type").equals("dm-ack"), "dedupe delivery acked " + i);
                s.close();
            }
            waitFor("dedupe message present", 5000, () -> findMessage(b.getMessages("dm:" + a.getMyFpr()), "重复投递只应出现一次") != null);
            long n = b.getMessages("dm:" + a.getMyFpr()).stream().filter(m -> m.text.equals("重复投递只应出现一次")).count();
            check(n == 1, "duplicate inbound DM stored once");
        }

        // -------- offline outbox retry
        a.disconnectDirectLinks();
        relay.offline.add(onionB);
        String offlineText = "离线时发出的消息";
        check(a.sendDirect(b.getMyFpr(), offlineText) == null, "queue offline DM");
        waitFor("offline DM pending", 3000, () -> hasPending(a, b.getMyFpr(), offlineText));
        Thread.sleep(400);
        check(findMessage(b.getMessages("dm:" + a.getMyFpr()), offlineText) == null, "not delivered while offline");
        relay.offline.remove(onionB);
        waitFor("outbox retried and delivered", 12000, () -> findMessage(b.getMessages("dm:" + a.getMyFpr()), offlineText) != null);
        waitFor("outbox entry cleared after ack", 6000, () -> !hasPending(a, b.getMyFpr(), offlineText));

        // -------- group: A hosts, B joins (Android 9000 wire flow)
        check(a.startHostGroup("阿泽") == null, "A hosts group");
        Invites.Invite gi = Invites.parse(a.getGroupInviteText());
        check(gi.onion.equals(onionA) && gi.fpr.equals(a.getMyFpr()), "group invite parses");
        check(b.startJoinGroup(gi.onion, gi.fpr, "小安") == null, "B starts join");
        waitFor("B group connected", 10000, b::isGroupConnected);
        waitFor("host sees two members", 6000, () -> a.getGroupMembers().size() == 2);
        waitFor("member sees two members", 6000, () -> b.getGroupMembers().size() == 2);
        GroupMember bm = memberOf(a, b.getMyFpr());
        check(bm != null && "小安".equals(bm.name) && onionB.equals(bm.onion), "host roster has B name/onion");
        check(a.getGroupTitle().equals("我的群聊"), "host group title");
        check(b.getGroupTitle().equals("阿泽 的群聊"), "member group title");
        List<Conversation> bConvs = b.getConversations();
        check(bConvs.stream().anyMatch(c -> c.group && c.name.equals("阿泽 的群聊")), "group in conversations");

        check(b.sendGroup("大家好，我是桌面端小安") == null, "member sends group chat");
        waitFor("host received member chat", 8000, () -> findMessage(a.getMessages("group"), "大家好，我是桌面端小安") != null);
        check(findMessage(a.getMessages("group"), "大家好，我是桌面端小安").fromId.equals(b.getMyFpr()), "host chat fromId");
        check(a.sendGroup("欢迎加入") == null, "host sends group chat");
        waitFor("member received host chat", 8000, () -> findMessage(b.getMessages("group"), "欢迎加入") != null);
        long localCopies = b.getMessages("group").stream().filter(m -> m.text.equals("大家好，我是桌面端小安")).count();
        check(localCopies == 1, "sender keeps exactly one local copy (host broadcast excludes sender)");
        check(memberOf(b, a.getMyFpr()).name.equals("阿泽"), "member sees host name");

        // group member -> private chat via 9001 (after ensureContact)
        check(b.ensureContact(a.getMyFpr()) == null, "member opens host DM");
        check(b.sendDirect(a.getMyFpr(), "群里说的话，私下再确认") == null, "send DM from group pane");
        waitFor("host got DM from member", 8000, () -> findMessage(a.getMessages("dm:" + b.getMyFpr()), "群里说的话，私下再确认") != null);

        // -------- persistence: reload member B and auto-rejoin host A
        b.shutdown();
        // Fresh ephemeral ports; the onion stays the same and the relay updates its route.
        Thread.sleep(300);
        int groupB2 = freePort(), inboxB2 = freePort();
        relay.add(onionB, groupB2, inboxB2);
        BurrowCore b2 = new BurrowCore(dataB, false, relay.port(), inboxB2, groupB2, onionB);
        check(b2.getContacts().stream().anyMatch(c -> c.id.equals(a.getMyFpr())), "contacts persist");
        check(findMessage(b2.getMessages("dm:" + a.getMyFpr()), "收到，A！") != null, "DM history persists");
        check(b2.getGroupRole().equals("join") && b2.getGroupHostOnion().equals(onionA), "group role persists");
        b2.start();
        waitFor("B2 reconnects group", 15000, b2::isGroupConnected);
        waitFor("host still has B", 6000, () -> memberOf(a, b2.getMyFpr()) != null);
        check(b2.sendGroup("重连之后依然能发") == null, "B2 sends after reload");
        waitFor("host got B2 chat", 8000, () -> findMessage(a.getMessages("group"), "重连之后依然能发") != null);

        // -------- persistence: reload host A, saved host state resumes, B2 reconnects
        a.shutdown();
        Thread.sleep(300);
        int groupA2 = freePort(), inboxA2 = freePort();
        relay.add(onionA, groupA2, inboxA2);
        BurrowCore a2 = new BurrowCore(dataA, false, relay.port(), inboxA2, groupA2, onionA);
        check(a2.getGroupRole().equals("host"), "host role persists");
        a2.start();
        waitFor("B2 reconnects to A2", 20000, b2::isGroupConnected);
        waitFor("A2 sees B2", 8000, () -> memberOf(a2, b2.getMyFpr()) != null);
        check(a2.sendGroup("群主重启后的消息") == null, "A2 sends after reload");
        waitFor("B2 got A2 message", 10000, () -> findMessage(b2.getMessages("group"), "群主重启后的消息") != null);
        check(findMessage(a2.getMessages("group"), "重连之后依然能发") != null, "host history persisted");

        // settings
        Settings st = a2.getSettings();
        st.nickname = "新昵称";
        st.theme = "dark";
        check(a2.updateSettings(st) == null, "update settings");
        check(a2.getSettings().nickname.equals("新昵称") && a2.getSettings().theme.equals("dark"), "settings persisted in memory");

        b2.shutdown();
        a2.shutdown();
        relay.close();
        System.out.println("LOOPBACK NODE TESTS OK: " + checks + " (data: " + root + ")");
    }

    static Contact contactOf(BurrowCore core, String id) {
        for (Contact c : core.getContacts()) if (c.id.equals(id)) return c;
        return null;
    }

    static GroupMember memberOf(BurrowCore core, String id) {
        for (GroupMember m : core.getGroupMembers()) if (m.id.equals(id)) return m;
        return null;
    }

    static Message findMessage(List<Message> list, String text) {
        for (Message m : list) if (text.equals(m.text)) return m;
        return null;
    }

    static boolean hasPending(BurrowCore core, String peer, String text) {
        for (Message m : core.getMessages("dm:" + peer)) {
            if ("out".equals(m.dir) && text.equals(m.text)) return m.pending;
        }
        return false;
    }
}
