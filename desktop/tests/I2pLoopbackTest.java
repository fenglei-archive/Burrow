import org.json.JSONObject;
import org.securechat.desktop.core.BurrowCore;
import org.securechat.desktop.core.Invites;
import org.securechat.desktop.core.Models.Contact;
import org.securechat.desktop.core.Models.GroupMember;
import org.securechat.desktop.core.Models.Message;
import org.securechat.desktop.core.Models.Settings;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** End-to-end I2P DM/group test with a local SAM v3 relay that acts like a tiny I2P network. */
public class I2pLoopbackTest {
    static int checks = 0;
    static void check(boolean c, String label) { if (!c) throw new AssertionError("CHECK FAILED: " + label); checks++; }
    static void waitFor(String label, long ms, BooleanSupplier c) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (c.getAsBoolean()) { checks++; return; }
            Thread.sleep(50);
        }
        throw new AssertionError("TIMEOUT: " + label);
    }
    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { return s.getLocalPort(); }
    }
    static String dest(char c) { return String.valueOf(c).repeat(516); }
    static Message find(List<Message> list, String text) {
        for (Message m : list) if (text.equals(m.text)) return m;
        return null;
    }

    static class Waiter {
        final Socket sock; final OutputStream out; final CountDownLatch paired = new CountDownLatch(1);
        Waiter(Socket s, OutputStream o) { sock = s; out = o; }
    }

    static class FakeSam {
        final ServerSocket server;
        final Map<String, String> sessions = new ConcurrentHashMap<>();
        final Map<String, BlockingQueue<Waiter>> waiters = new ConcurrentHashMap<>();
        volatile boolean closed;
        FakeSam() throws Exception {
            server = new ServerSocket(0, 60, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this::loop, "fake-sam");
            t.setDaemon(true); t.start();
        }
        int port() { return server.getLocalPort(); }
        void close() { closed = true; try { server.close(); } catch (Exception ignored) {} }
        void loop() {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    Thread h = new Thread(() -> handle(s), "fake-sam-conn");
                    h.setDaemon(true); h.start();
                } catch (Exception e) { break; }
            }
        }
        static String line(InputStream in) throws Exception {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') break;
                if (b != '\r') sb.append((char) b);
            }
            return sb.toString();
        }
        static String val(String cmd, String key) {
            int i = cmd.indexOf(" " + key + "=");
            if (i < 0) { if (cmd.startsWith(key + "=")) i = -key.length() - 2; else return ""; }
            int start = cmd.indexOf('=', i) + 1;
            int end = cmd.indexOf(' ', start);
            return end < 0 ? cmd.substring(start) : cmd.substring(start, end);
        }
        void handle(Socket s) {
            boolean keep = false;
            try {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                String hello = line(in);
                if (!hello.toUpperCase().contains("HELLO")) return;
                out.write("SAM HELLO RESULT=OK VERSION=3.3\n".getBytes(StandardCharsets.US_ASCII)); out.flush();
                String cmd = line(in);
                if (cmd.startsWith("SESSION CREATE")) {
                    String id = val(cmd, "ID");
                    String dest = val(cmd, "DESTINATION");
                    sessions.put(id, dest);
                    out.write(("SAM SESSION CREATE RESULT=OK DESTINATION=" + dest + "\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                if (cmd.startsWith("DEST GENERATE")) {
                    out.write("DEST REPLY PUB=AAAA PRIV=AAAA\n".getBytes(StandardCharsets.US_ASCII)); out.flush();
                    return;
                }
                if (cmd.startsWith("STREAM ACCEPT")) {
                    String id = val(cmd, "ID");
                    String dest = sessions.get(id);
                    if (dest == null) return;
                    Waiter w = new Waiter(s, out);
                    waiters.computeIfAbsent(dest, k -> new LinkedBlockingQueue<>()).offer(w);
                    w.paired.await(30, TimeUnit.SECONDS);
                    keep = true; // relay thread owns this socket
                    return;
                }
                if (cmd.startsWith("STREAM CONNECT")) {
                    String dest = val(cmd, "DESTINATION");
                    BlockingQueue<Waiter> q = waiters.computeIfAbsent(dest, k -> new LinkedBlockingQueue<>());
                    Waiter w = q.poll(30, TimeUnit.SECONDS);
                    if (w == null) return;
                    byte[] ok = "STREAM CONNECT RESULT=OK\n".getBytes(StandardCharsets.US_ASCII);
                    w.out.write("STREAM ACCEPT RESULT=OK\n".getBytes(StandardCharsets.US_ASCII)); w.out.flush();
                    out.write(ok); out.flush();
                    w.paired.countDown();
                    pipe(w.sock, s); pipe(s, w.sock);
                    keep = true;
                }
            } catch (Exception ignored) {
            } finally {
                if (!keep) { try { s.close(); } catch (Exception ignored) {} }
            }
        }
        static void pipe(Socket from, Socket to) {
            Thread t = new Thread(() -> {
                try {
                    InputStream in = from.getInputStream();
                    OutputStream out = to.getOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); out.flush(); }
                } catch (Exception ignored) {
                } finally { try { to.close(); } catch (Exception ignored) {} }
            }, "fake-sam-relay");
            t.setDaemon(true); t.start();
        }
    }

    public static void main(String[] args) throws Exception {
        FakeSam sam = new FakeSam();
        int port = sam.port();
        java.io.File dirA = Files.createTempDirectory("burrow-i2p-a").toFile();
        java.io.File dirB = Files.createTempDirectory("burrow-i2p-b").toFile();
        String i2pA = dest('A'), i2pB = dest('B');
        Files.write(new java.io.File(dirA, "i2p_destination.txt").toPath(), ("pub=" + i2pA + "\npriv=" + i2pA + "\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new java.io.File(dirB, "i2p_destination.txt").toPath(), ("pub=" + i2pB + "\npriv=" + i2pB + "\n").getBytes(StandardCharsets.UTF_8));
        BurrowCore a = new BurrowCore(dirA, true, 0, freePort(), freePort(), "");
        BurrowCore b = new BurrowCore(dirB, true, 0, freePort(), freePort(), "");
        Settings sa = a.getSettings(); sa.torExecutable = "/bin/false"; sa.i2pEnabled = true;
        sa.i2pSamHost = "127.0.0.1"; sa.i2pSamPort = port; a.updateSettings(sa);
        Settings sb = b.getSettings(); sb.torExecutable = "/bin/false"; sb.i2pEnabled = true;
        sb.i2pSamHost = "127.0.0.1"; sb.i2pSamPort = port; b.updateSettings(sb);
        a.start(); b.start();
        waitFor("A I2P ready", 20000, a::isI2pReady);
        waitFor("B I2P ready", 20000, b::isI2pReady);
        check(a.getSelfI2p().equals(i2pA) && b.getSelfI2p().equals(i2pB), "I2P destinations");

        check(a.addContact("B", "", b.getMyFpr(), i2pB) == null, "add B via I2P");
        check(b.addContact("A", "", a.getMyFpr(), i2pA) == null, "add A via I2P");
        check(a.sendDirect(b.getMyFpr(), "I2P 私聊第一条") == null, "I2P send first");
        waitFor("B got I2P DM", 20000, () -> find(b.getMessages("dm:" + a.getMyFpr()), "I2P 私聊第一条") != null);
        check(a.sendDirect(b.getMyFpr(), "I2P 私聊第二条") == null, "I2P send second");
        waitFor("B got second I2P DM", 20000, () -> find(b.getMessages("dm:" + a.getMyFpr()), "I2P 私聊第二条") != null);
        long copies = b.getMessages("dm:" + a.getMyFpr()).stream().filter(m -> m.text.equals("I2P 私聊第二条")).count();
        check(copies == 1, "I2P DM stored once");

        check(a.startHostGroup("I2P群主") == null, "host I2P group");
        Invites.Invite gi = Invites.parse(a.getGroupInviteText());
        check(gi.complete() && !gi.i2p.isEmpty() && gi.fpr.equals(a.getMyFpr()), "group invite carries I2P");
        check(b.startJoinGroup(gi.onion, gi.i2p, gi.fpr, "I2P成员") == null, "join via I2P");
        waitFor("B I2P group connected", 30000, b::isGroupConnected);
        waitFor("host sees I2P member", 10000, () -> a.getGroupMembers().size() == 2);
        check(b.sendGroup("I2P 群聊消息") == null, "I2P group send");
        waitFor("host got I2P group chat", 20000, () -> find(a.getMessages("group"), "I2P 群聊消息") != null);

        b.shutdown(); a.shutdown(); sam.close();
        System.out.println("I2P LOOPBACK TESTS OK: " + checks);
    }
}
