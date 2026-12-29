package org.securechat.mobile;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 实验性 I2P SAM v3 客户端。
 *
 * 当前由 Burrow 内置 i2pd 在本机提供内部 SAM 桥（默认 127.0.0.1:17656）。
 * 只实现 STREAM 会话：一个持久目的地址 + 接受入站流 + 发起的出站流。
 * I2P 与 Tor 是平级通道；私聊和群聊都可以使用任一通道，任一路可用即可连接。
 */
public final class I2pSam {
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
    private final String host;
    private final int port;
    private final File destFile;
    private String destination = "";
    private String privateDestination = "";
    private String sessionId = "";
    private volatile boolean running;
    private volatile Socket acceptControl;

    public I2pSam(String host, int port, File destFile) {
        this.host = host;
        this.port = port;
        this.destFile = destFile;
    }

    public String destination() {
        return destination == null ? "" : destination;
    }

    public String b32() {
        return b32(destination);
    }

    public synchronized void start() throws Exception {
        if (running) return;
        loadOrGenerateDestination();
        if (privateDestination.isEmpty()) throw new Exception("无法生成 I2P 目的地址");
        // 进程重启后旧的 i2pd 会话可能仍在内存中；使用随机 ID 避免与残留会话冲突。
        sessionId = "burrow" + UUID.randomUUID().toString().replace("-", "");
        Socket s = open(5000, 60000);
        BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
        try {
            send(s, "HELLO VERSION MIN=3.0 MAX=3.3\n");
            String hello = readLineFor(in, "SAM HELLO");
            if (!ok(hello)) throw new Exception("SAM HELLO 失败: " + hello);
            send(s, "SESSION CREATE STYLE=STREAM ID=" + sessionId
                    + " DESTINATION=" + privateDestination + " SILENT=false\n");
            String reply = readLineFor(in, "SAM SESSION CREATE");
            if (!ok(reply)) throw new Exception("SAM SESSION CREATE 失败: " + reply);
            String pub = kv(reply, "DESTINATION");
            if (pub != null && !pub.isEmpty()) {
                destination = pub;
                saveDestination();
            }
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
        if (destination.isEmpty()) throw new Exception("SAM 没有返回 I2P 目的地址");
        running = true;
    }

    /** 阻塞等待一条入站 I2P 流；调用者也负责在 close() 时唤醒阻塞。 */
    public Socket accept() throws Exception {
        if (!running) throw new IOException("I2P 会话未启动");
        Socket s = open(0, 0);
        acceptControl = s;
        if (!running) {
            acceptControl = null;
            try { s.close(); } catch (Throwable ignored) {}
            throw new IOException("I2P 会话已关闭");
        }
        BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
        try {
            send(s, "HELLO VERSION MIN=3.0 MAX=3.3\n");
            String hello = readLineFor(in, "SAM HELLO");
            if (!ok(hello)) throw new Exception("SAM HELLO 失败: " + hello);
            send(s, "STREAM ACCEPT ID=" + sessionId + " SILENT=false\n");
            String reply = readLineFor(in, "SAM STREAM ACCEPT");
            if (!ok(reply)) throw new Exception("SAM STREAM ACCEPT 失败: " + reply);
            if (!running) throw new IOException("I2P 会话已关闭");
            acceptControl = null;
            return new SamSocket(s, in);
        } catch (Throwable e) {
            if (acceptControl == s) acceptControl = null;
            try { s.close(); } catch (Throwable ignored) {}
            throw e instanceof Exception ? (Exception) e : new Exception(e);
        }
    }

    public Socket connect(String dest, int timeoutMs) throws Exception {
        if (!running) throw new IOException("I2P 会话未启动");
        String d = sanitizeDestination(dest);
        if (d.isEmpty()) throw new Exception("无效的 I2P 目的地址");
        Socket s = open(5000, Math.max(15000, timeoutMs));
        BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
        try {
            send(s, "HELLO VERSION MIN=3.0 MAX=3.3\n");
            String hello = readLineFor(in, "SAM HELLO");
            if (!ok(hello)) throw new Exception("SAM HELLO 失败: " + hello);
            send(s, "STREAM CONNECT ID=" + sessionId + " DESTINATION=" + d + " SILENT=false\n");
            String reply = readLineFor(in, "SAM STREAM CONNECT");
            if (!ok(reply)) throw new Exception("SAM STREAM CONNECT 失败: " + reply);
            return new SamSocket(s, in);
        } catch (Throwable e) {
            try { s.close(); } catch (Throwable ignored) {}
            throw e instanceof Exception ? (Exception) e : new Exception(e);
        }
    }

    public void close() {
        running = false;
        Socket s = acceptControl;
        acceptControl = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private Socket open(int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        if (readTimeoutMs > 0) s.setSoTimeout(readTimeoutMs);
        return s;
    }

    private static void send(Socket s, String line) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(line.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (buf.size() == 0) return null;
                break;
            }
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 65536) throw new IOException("SAM 响应过长");
        }
        return buf.toString("US-ASCII");
    }

    private static String readLineFor(InputStream in, String step) throws Exception {
        try {
            return readLine(in);
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception(step + " 超时", e);
        }
    }

    private static boolean ok(String line) {
        return line != null && "OK".equalsIgnoreCase(kv(line, "RESULT"));
    }

    private static String kv(String line, String key) {
        if (line == null) return null;
        String needle = " " + key + "=";
        int idx = line.indexOf(needle);
        if (idx < 0) {
            if (line.startsWith(key + "=")) idx = -1; else return null;
        }
        int start = (idx < 0 ? key.length() + 1 : idx + needle.length());
        int end = line.indexOf(' ', start);
        if (end < 0) end = line.length();
        return start >= line.length() ? "" : line.substring(start, end);
    }

    private void loadOrGenerateDestination() throws Exception {
        if (destFile != null && destFile.exists()) {
            List<String> lines = new ArrayList<>();
            try (FileInputStream in = new FileInputStream(destFile)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                int b;
                while ((b = in.read()) >= 0) {
                    if (b == '\n') {
                        lines.add(buf.toString("UTF-8"));
                        buf.reset();
                    } else if (b != '\r') {
                        buf.write(b);
                    }
                }
                if (buf.size() > 0) lines.add(buf.toString("UTF-8"));
            }
            for (String l : lines) {
                if (l.startsWith("pub=")) destination = l.substring(4).trim();
                else if (l.startsWith("priv=")) privateDestination = l.substring(5).trim();
            }
        }
        if (destination.isEmpty() || privateDestination.isEmpty()) {
            Socket s = open(5000, 60000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            try {
                send(s, "HELLO VERSION MIN=3.0 MAX=3.3\n");
                String hello = readLineFor(in, "SAM HELLO");
                if (!ok(hello)) throw new Exception("SAM HELLO 失败: " + hello);
                send(s, "DEST GENERATE SIGNATURE_TYPE=7\n");
                String reply = readLineFor(in, "SAM DEST GENERATE");
                if (reply == null || !reply.startsWith("DEST REPLY")) {
                    throw new Exception("SAM DEST GENERATE 失败: " + reply);
                }
                String pub = kv(reply, "PUB");
                String priv = kv(reply, "PRIV");
                if (pub == null || priv == null || pub.isEmpty() || priv.isEmpty()) {
                    throw new Exception("SAM 返回的目的地址为空");
                }
                destination = pub;
                privateDestination = priv;
                saveDestination();
            } finally {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void saveDestination() {
        if (destFile == null) return;
        try {
            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream out = new FileOutputStream(destFile, false)) {
                out.write(("pub=" + destination + "\n").getBytes(StandardCharsets.UTF_8));
                out.write(("priv=" + privateDestination + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    /** 接受用户填入的 I2P 目的地址；过滤明显无效的值。 */
    public static String sanitizeDestination(String s) {
        if (s == null) return "";
        String d = s.trim();
        String lower = d.toLowerCase(Locale.ROOT);
        if (lower.matches("[a-z2-7]{52}\\.b32\\.i2p")) return lower;
        if (d.length() < 300 || d.length() > 2000) return "";
        if (!d.matches("[A-Za-z0-9+/=\\-~]+")) return "";
        return d;
    }

    public static String b32(String dest) {
        try {
            String d = sanitizeDestination(dest);
            if (d.isEmpty()) return "";
            if (d.toLowerCase(Locale.ROOT).endsWith(".b32.i2p")) {
                return d.toLowerCase(Locale.ROOT);
            }
            // I2P base64 用 '-' 和 '~' 代替标准字符集中的 '+' 和 '/'
            String standard = d.replace('-', '+').replace('~', '/');
            while (standard.length() % 4 != 0) standard += "=";
            byte[] bytes = Base64.getDecoder().decode(standard);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder();
            int bits = 0;
            int val = 0;
            for (byte b : hash) {
                val = (val << 8) | (b & 0xFF);
                bits += 8;
                while (bits >= 5) {
                    sb.append(ALPHABET.charAt((val >> (bits - 5)) & 31));
                    bits -= 5;
                }
            }
            if (bits > 0) sb.append(ALPHABET.charAt((val << (5 - bits)) & 31));
            return sb.toString() + ".b32.i2p";
        } catch (Throwable e) {
            return "";
        }
    }

    /** 将 SAM 返回的二进制流包装成一个普通 Socket，现有握手代码可以直接复用。 */
    private static final class SamSocket extends Socket {
        private final Socket raw;
        private final InputStream in;

        SamSocket(Socket raw, InputStream in) {
            this.raw = raw;
            this.in = in;
        }

        @Override
        public InputStream getInputStream() {
            return in;
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return raw.getOutputStream();
        }

        @Override
        public void setSoTimeout(int timeout) throws SocketException {
            raw.setSoTimeout(timeout);
        }

        @Override
        public int getSoTimeout() throws SocketException {
            return raw.getSoTimeout();
        }

        @Override
        public void close() throws IOException {
            raw.close();
        }

        @Override
        public boolean isClosed() {
            return raw.isClosed();
        }
    }
}
