package org.securechat.desktop.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Minimal SOCKS5 CONNECT client with remote (ATYP=3) DNS resolution for .onion names. */
public final class Socks5 {
    private Socks5() {}

    public static Socket connect(String proxyHost, int proxyPort, String destHost, int destPort)
            throws IOException {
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
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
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
