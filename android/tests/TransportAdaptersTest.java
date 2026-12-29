package org.securechat.mobile.core.transport;

import org.securechat.mobile.I2pSam;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 纯 JVM 测试：本地 SOCKS5 mock 与本地 SAM mock 验证 TorSocksTransport 和
 * I2pSamTransport。只绑定 127.0.0.1 随机端口，不访问真实 Tor/I2P 网络。
 */
public final class TransportAdaptersTest {
    static int checks = 0;

    interface Action {
        void run() throws Exception;
    }

    static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("CHECK FAILED: " + label);
        }
        checks++;
    }

    static IllegalArgumentException expectIllegalArgument(Action action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            checks++;
            return expected;
        } catch (Throwable other) {
            throw new AssertionError("CHECK FAILED (expected IllegalArgumentException): "
                    + label + ", got " + other, other);
        }
        throw new AssertionError(
                "CHECK FAILED (expected IllegalArgumentException): " + label);
    }

    static IOException expectIOException(Action action, String label) {
        try {
            action.run();
        } catch (IOException expected) {
            checks++;
            return expected;
        } catch (Throwable other) {
            throw new AssertionError("CHECK FAILED (expected IOException): "
                    + label + ", got " + other, other);
        }
        throw new AssertionError("CHECK FAILED (expected IOException): " + label);
    }

    static Endpoint ep(String transportId, String address, int port) {
        return new Endpoint(transportId, address, port, 0, 0L);
    }

    static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    public static void main(String[] args) throws Exception {
        torContractAndValidation();
        torNoAuthSuccess();
        torUserPassSuccess();
        torFailuresCloseSockets();
        torTimeoutAndCloseDuringHandshake();
        i2pSeamAndCloseRace();
        i2pSamMockIntegration();
        System.out.println("TRANSPORT_ADAPTERS_TEST_OK checks=" + checks);
    }

    static void torContractAndValidation() throws Exception {
        TorSocksTransport transport = new TorSocksTransport();
        check("tor".equals(transport.transportId()), "tor exposes transportId 'tor'");
        check(transport.canDial(), "tor canDial is true");
        check(!transport.canListen(), "tor canListen is false");
        transport.close();
        transport.close();
        checks++;

        expectIllegalArgument(() -> new TorSocksTransport(" ", 9050),
                "blank SOCKS host rejected");
        expectIllegalArgument(() -> new TorSocksTransport(null, 9050),
                "null SOCKS host rejected");
        expectIllegalArgument(() -> new TorSocksTransport("127.0.0.1", 0),
                "SOCKS port 0 rejected");
        expectIllegalArgument(() -> new TorSocksTransport("127.0.0.1", 65536),
                "SOCKS port above 65535 rejected");
        expectIllegalArgument(() -> new TorSocksTransport("127.0.0.1", 9050, "user", null),
                "username without password rejected");
        expectIllegalArgument(() -> new TorSocksTransport("127.0.0.1", 9050, "user", ""),
                "username with empty password rejected");
        expectIllegalArgument(
                () -> new TorSocksTransport("127.0.0.1", 9050, repeat('u', 256), "pass"),
                "oversized SOCKS username rejected");
        expectIllegalArgument(
                () -> new TorSocksTransport("127.0.0.1", 9050, "user", repeat('p', 256)),
                "oversized SOCKS password rejected");

        TorSocksTransport noCredentials =
                new TorSocksTransport("127.0.0.1", 9050, "", "");
        noCredentials.close();
        checks++;

        final TorSocksTransport closed =
                new TorSocksTransport("127.0.0.1", 9050, "", "");
        closed.close();
        IOException closedError = expectIOException(
                () -> closed.dial(ep("tor", "peer.onion", 443), 100),
                "closed tor transport rejects dial");
        check(closedError.getMessage().contains("closed"),
                "closed tor error explains state");

        final TorSocksTransport open = new TorSocksTransport("127.0.0.1", 9050);
        try {
            expectIllegalArgument(() -> open.dial(null, 100),
                    "tor rejects null endpoint");
            expectIllegalArgument(() -> open.dial(ep("i2p", "peer.i2p", 0), 100),
                    "tor rejects foreign transportId");
            expectIllegalArgument(() -> open.dial(ep("tor", "peer.onion", 0), 100),
                    "tor rejects port 0");
            expectIllegalArgument(
                    () -> open.dial(ep("tor", "peer.onion", 443), -1),
                    "tor rejects negative timeout");
            expectIllegalArgument(
                    () -> open.dial(ep("tor", repeat('a', 256), 443), 100),
                    "tor rejects address above 255 bytes");
        } finally {
            open.close();
        }
    }

    static void torNoAuthSuccess() throws Exception {
        final AtomicReference<String> seenHost = new AtomicReference<>();
        final AtomicInteger seenPort = new AtomicInteger(-1);
        final CountDownLatch sessionClosed = new CountDownLatch(1);
        LocalServer server = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                byte[] greeting = readFully(in, 2);
                if ((greeting[0] & 0xFF) != 5 || (greeting[1] & 0xFF) != 1) {
                    throw new AssertionError("unexpected SOCKS5 greeting header");
                }
                byte[] methods = readFully(in, greeting[1] & 0xFF);
                if ((methods[0] & 0xFF) != 0) {
                    throw new AssertionError("expected no-auth method only");
                }
                send(out, 5, 0);
                SocksRequest request = readConnectRequest(in);
                seenHost.set(request.host);
                seenPort.set(request.port);
                // 使用 DOMAINNAME 类型的 BND.ADDR 覆盖客户端 ATYP=3 解析分支。
                send(out, 5, 0, 0, 3, 10,
                        'b', 'i', 'n', 'd', '.', 'o', 'n', 'i', 'o', 'n', 0x01, 0xBB);
                echoUntilClosed(in, out, sessionClosed);
            }
        });
        TorSocksTransport transport =
                new TorSocksTransport("127.0.0.1", server.port());
        try {
            Socket socket = transport.dial(ep("tor", "example.onion", 443), 3000);
            check(socket.getSoTimeout() == 0,
                    "successful tor dial resets SO_TIMEOUT to 0");
            check("example.onion".equals(seenHost.get()),
                    "tor sends endpoint address as SOCKS5 domain");
            check(seenPort.get() == 443, "tor sends endpoint port");
            byte[] payload = "tor-ping".getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();
            byte[] echoed = readFully(socket.getInputStream(), payload.length);
            check(Arrays.equals(payload, echoed),
                    "tor socket carries payload after SOCKS5 handshake");
            socket.close();
            check(sessionClosed.await(3, TimeUnit.SECONDS),
                    "mock server observed tor socket close");
        } finally {
            transport.close();
            server.close();
        }
        server.checkNoFailure();
    }

    static void torUserPassSuccess() throws Exception {
        final AtomicReference<String> seenHost = new AtomicReference<>();
        final AtomicInteger seenPort = new AtomicInteger(-1);
        final CountDownLatch sessionClosed = new CountDownLatch(1);
        LocalServer server = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                SocksRequest request =
                        serveUserPass(in, out, "alice", "s3cret!", 0);
                seenHost.set(request.host);
                seenPort.set(request.port);
                send(out, 5, 0, 0, 1, 127, 0, 0, 1, 0x1F, 0x90);
                echoUntilClosed(in, out, sessionClosed);
            }
        });
        TorSocksTransport transport =
                new TorSocksTransport("127.0.0.1", server.port(), "alice", "s3cret!");
        try {
            Socket socket = transport.dial(ep("tor", "auth.onion", 9001), 3000);
            check("auth.onion".equals(seenHost.get()),
                    "authenticated tor sends endpoint address");
            check(seenPort.get() == 9001,
                    "authenticated tor sends endpoint port");
            byte[] payload = "auth-ping".getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();
            check(Arrays.equals(payload,
                            readFully(socket.getInputStream(), payload.length)),
                    "authenticated tor socket carries payload");
            socket.close();
            check(sessionClosed.await(3, TimeUnit.SECONDS),
                    "mock server observed authenticated socket close");
        } finally {
            transport.close();
            server.close();
        }
        server.checkNoFailure();
    }

    static void torFailuresCloseSockets() throws Exception {
        final CountDownLatch authClosed = new CountDownLatch(1);
        LocalServer authServer = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                serveUserPass(in, out, "user", "badpass", 1);
                awaitClientClosed(socket, in, authClosed);
            }
        });
        TorSocksTransport authTransport = new TorSocksTransport(
                "127.0.0.1", authServer.port(), "user", "badpass");
        try {
            IOException error = expectIOException(
                    () -> authTransport.dial(ep("tor", "example.onion", 443), 2000),
                    "SOCKS5 auth failure throws IOException");
            check(error.getMessage().contains("authentication"),
                    "auth failure message identifies authentication");
            check(authClosed.await(3, TimeUnit.SECONDS),
                    "socket closed after SOCKS5 auth failure");
        } finally {
            authTransport.close();
            authServer.close();
        }
        authServer.checkNoFailure();

        final CountDownLatch methodClosed = new CountDownLatch(1);
        LocalServer methodServer = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                byte[] greeting = readFully(in, 2);
                readFully(in, greeting[1] & 0xFF);
                send(out, 5, 0xFF);
                awaitClientClosed(socket, in, methodClosed);
            }
        });
        TorSocksTransport methodTransport =
                new TorSocksTransport("127.0.0.1", methodServer.port());
        try {
            IOException error = expectIOException(
                    () -> methodTransport.dial(ep("tor", "example.onion", 443), 2000),
                    "SOCKS5 method rejection throws IOException");
            check(error.getMessage().contains("rejected"),
                    "method rejection message identifies rejection");
            check(methodClosed.await(3, TimeUnit.SECONDS),
                    "socket closed after SOCKS5 method rejection");
        } finally {
            methodTransport.close();
            methodServer.close();
        }
        methodServer.checkNoFailure();

        final CountDownLatch repClosed = new CountDownLatch(1);
        LocalServer repServer = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                byte[] greeting = readFully(in, 2);
                readFully(in, greeting[1] & 0xFF);
                send(out, 5, 0);
                readConnectRequest(in);
                send(out, 5, 5, 0, 1, 0, 0, 0, 0, 0, 0);
                awaitClientClosed(socket, in, repClosed);
            }
        });
        TorSocksTransport repTransport =
                new TorSocksTransport("127.0.0.1", repServer.port());
        try {
            IOException error = expectIOException(
                    () -> repTransport.dial(ep("tor", "example.onion", 443), 2000),
                    "SOCKS5 CONNECT rejection throws IOException");
            check(error.getMessage().contains("code 5"),
                    "CONNECT rejection includes reply code");
            check(repClosed.await(3, TimeUnit.SECONDS),
                    "socket closed after SOCKS5 CONNECT rejection");
        } finally {
            repTransport.close();
            repServer.close();
        }
        repServer.checkNoFailure();
    }

    static void torTimeoutAndCloseDuringHandshake() throws Exception {
        final CountDownLatch timeoutClosed = new CountDownLatch(1);
        LocalServer slowServer = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                byte[] greeting = readFully(in, 2);
                readFully(in, greeting[1] & 0xFF);
                awaitClientClosed(socket, in, timeoutClosed);
            }
        });
        TorSocksTransport timeoutTransport =
                new TorSocksTransport("127.0.0.1", slowServer.port());
        try {
            long started = System.nanoTime();
            IOException failure = expectIOException(
                    () -> timeoutTransport.dial(ep("tor", "slow.onion", 443), 250),
                    "stalled SOCKS5 handshake times out");
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            check(failure instanceof SocketTimeoutException,
                    "tor timeout is reported as SocketTimeoutException");
            check(elapsedMs < 3000,
                    "tor timeout returns promptly (elapsed=" + elapsedMs + "ms)");
            check(timeoutClosed.await(3, TimeUnit.SECONDS),
                    "socket closed after SOCKS5 handshake timeout");
        } finally {
            timeoutTransport.close();
            slowServer.close();
        }
        slowServer.checkNoFailure();

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch closeObserved = new CountDownLatch(1);
        LocalServer stallServer = new LocalServer(new StreamHandler() {
            @Override
            public void handle(Socket socket) throws Exception {
                InputStream in = socket.getInputStream();
                byte[] greeting = readFully(in, 2);
                readFully(in, greeting[1] & 0xFF);
                entered.countDown();
                awaitClientClosed(socket, in, closeObserved);
            }
        });
        final TorSocksTransport transport =
                new TorSocksTransport("127.0.0.1", stallServer.port());
        final AtomicReference<Throwable> dialResult = new AtomicReference<>();
        final CountDownLatch dialDone = new CountDownLatch(1);
        Thread dialThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Socket socket = transport.dial(
                            ep("tor", "stall.onion", 443), 10000);
                    closeQuietly(socket);
                } catch (Throwable t) {
                    dialResult.set(t);
                } finally {
                    dialDone.countDown();
                }
            }
        }, "tor-close-race-test");
        dialThread.setDaemon(true);
        dialThread.start();
        try {
            check(entered.await(3, TimeUnit.SECONDS),
                    "stalled tor handshake reached mock server");
            long started = System.nanoTime();
            transport.close();
            boolean finished = dialDone.await(3, TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            check(finished, "transport.close() unblocks in-flight tor dial");
            check(dialResult.get() instanceof IOException,
                    "close during handshake fails tor dial with IOException");
            check(elapsedMs < 2500,
                    "close unblocks tor dial promptly (elapsed=" + elapsedMs + "ms)");
            check(closeObserved.await(3, TimeUnit.SECONDS),
                    "transport.close() closes in-flight tor socket");
        } finally {
            transport.close();
            stallServer.close();
            dialThread.interrupt();
        }
        stallServer.checkNoFailure();
    }

    static void i2pSeamAndCloseRace() throws Exception {
        expectIllegalArgument(
                () -> new I2pSamTransport((I2pSam) null),
                "i2p transport rejects null I2pSam");
        expectIllegalArgument(
                () -> new I2pSamTransport((I2pSamTransport.SamDialer) null),
                "i2p transport rejects null dialer");

        final AtomicReference<String> seenDestination = new AtomicReference<>();
        final AtomicInteger seenTimeout = new AtomicInteger(-1);
        final Socket connectorSocket = new Socket();
        final I2pSamTransport transport =
                new I2pSamTransport(new I2pSamTransport.SamDialer() {
                    @Override
                    public Socket connect(String destination, int timeoutMs) {
                        seenDestination.set(destination);
                        seenTimeout.set(timeoutMs);
                        return connectorSocket;
                    }
                });
        try {
            check("i2p".equals(transport.transportId()),
                    "i2p exposes transportId 'i2p'");
            check(transport.canDial(), "i2p canDial is true");
            check(!transport.canListen(), "i2p canListen is false");
            Socket returned = transport.dial(ep("i2p", "peer.i2p", 4242), 1234);
            check(returned == connectorSocket,
                    "i2p dial returns connector socket");
            check("peer.i2p".equals(seenDestination.get()),
                    "i2p passes endpoint address as destination");
            check(seenTimeout.get() == 1234,
                    "i2p passes timeout through to SAM connector");
            expectIllegalArgument(() -> transport.dial(null, 10),
                    "i2p rejects null endpoint");
            expectIllegalArgument(() -> transport.dial(ep("tor", "peer.i2p", 0), 10),
                    "i2p rejects foreign transportId");
            expectIllegalArgument(() -> transport.dial(ep("i2p", "peer.i2p", 0), -1),
                    "i2p rejects negative timeout");
        } finally {
            transport.close();
            connectorSocket.close();
        }
        IOException closedError = expectIOException(
                () -> transport.dial(ep("i2p", "peer.i2p", 0), 10),
                "closed i2p transport rejects dial");
        check(closedError.getMessage().contains("closed"),
                "closed i2p error explains state");

        I2pSamTransport timeoutTransport =
                new I2pSamTransport(new I2pSamTransport.SamDialer() {
                    @Override
                    public Socket connect(String destination, int timeoutMs)
                            throws Exception {
                        throw new SocketTimeoutException("simulated SAM timeout");
                    }
                });
        IOException timeoutError = expectIOException(
                () -> timeoutTransport.dial(ep("i2p", "peer.i2p", 0), 10),
                "SAM timeout becomes IOException");
        check(timeoutError instanceof SocketTimeoutException,
                "SAM timeout subtype is preserved");
        timeoutTransport.close();

        final Exception samFailure = new Exception("SAM boom");
        I2pSamTransport failingTransport =
                new I2pSamTransport(new I2pSamTransport.SamDialer() {
                    @Override
                    public Socket connect(String destination, int timeoutMs)
                            throws Exception {
                        throw samFailure;
                    }
                });
        IOException wrapped = expectIOException(
                () -> failingTransport.dial(ep("i2p", "peer.i2p", 0), 10),
                "SAM checked exception becomes IOException");
        check(wrapped.getCause() == samFailure,
                "SAM checked exception is preserved as cause");
        check(wrapped.getMessage().contains("SAM boom"),
                "SAM checked exception message is included");
        failingTransport.close();

        I2pSamTransport nullTransport =
                new I2pSamTransport(new I2pSamTransport.SamDialer() {
                    @Override
                    public Socket connect(String destination, int timeoutMs) {
                        return null;
                    }
                });
        expectIOException(
                () -> nullTransport.dial(ep("i2p", "peer.i2p", 0), 10),
                "null SAM socket is rejected");
        nullTransport.close();

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Socket lateSocket = new Socket();
        final I2pSamTransport racing =
                new I2pSamTransport(new I2pSamTransport.SamDialer() {
                    @Override
                    public Socket connect(String destination, int timeoutMs)
                            throws Exception {
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("test release timeout");
                        }
                        return lateSocket;
                    }
                });
        final AtomicReference<Throwable> raceResult = new AtomicReference<>();
        final CountDownLatch raceDone = new CountDownLatch(1);
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Socket socket = racing.dial(ep("i2p", "peer.i2p", 0), 5000);
                    closeQuietly(socket);
                } catch (Throwable t) {
                    raceResult.set(t);
                } finally {
                    raceDone.countDown();
                }
            }
        }, "i2p-close-race-test");
        worker.setDaemon(true);
        worker.start();
        try {
            check(entered.await(3, TimeUnit.SECONDS),
                    "fake SAM dial entered");
            racing.close();
            release.countDown();
            check(raceDone.await(3, TimeUnit.SECONDS),
                    "close race dial completed");
            check(raceResult.get() instanceof IOException,
                    "dial racing with close throws IOException");
            check(lateSocket.isClosed(),
                    "socket returned after close is closed immediately");
        } finally {
            release.countDown();
            racing.close();
            lateSocket.close();
            worker.interrupt();
        }
    }

    static void i2pSamMockIntegration() throws Exception {
        File destFile = File.createTempFile("burrow-i2p-dest-", ".txt");
        SamMockServer samServer = new SamMockServer();
        I2pSam sam = new I2pSam("127.0.0.1", samServer.port(), destFile);
        I2pSamTransport transport = null;
        I2pSamTransport second = null;
        try {
            sam.start();
            String destination = sam.destination();
            check(destination.length() >= 300,
                    "mock SAM generated a destination usable by I2pSam");

            transport = new I2pSamTransport(sam);
            final I2pSamTransport validatedTransport = transport;
            check("i2p".equals(transport.transportId()),
                    "real I2pSam adapter keeps transportId 'i2p'");
            check(transport.canDial(), "real I2pSam adapter canDial");
            check(!transport.canListen(), "real I2pSam adapter canListen is false");

            Endpoint target = new Endpoint("i2p", destination, 4242, 7, 0L);
            Socket socket = transport.dial(target, 2500);
            check(socket != null && !socket.isClosed(),
                    "real I2pSam dial returns an open socket");
            check(destination.equals(samServer.lastDestination),
                    "endpoint address is used as the SAM STREAM destination");
            byte[] payload = "i2p-stream-ping".getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();
            byte[] echoed = readFully(socket.getInputStream(), payload.length);
            check(Arrays.equals(payload, echoed),
                    "I2P SAM stream carries echoed payload");
            socket.close();

            expectIllegalArgument(() -> validatedTransport.dial(null, 100),
                    "i2p real adapter rejects null endpoint");
            expectIllegalArgument(
                    () -> validatedTransport.dial(ep("tor", destination, 443), 100),
                    "i2p real adapter rejects foreign transportId");
            expectIllegalArgument(() -> validatedTransport.dial(target, -1),
                    "i2p real adapter rejects negative timeout");
            IOException invalidDestination = expectIOException(
                    () -> validatedTransport.dial(
                            ep("i2p", "short-destination", 0), 100),
                    "I2pSam destination validation failure becomes IOException");
            check(invalidDestination.getMessage() != null,
                    "invalid destination failure includes a message");

            samServer.failConnect = true;
            IOException samFailure = expectIOException(
                    () -> validatedTransport.dial(target, 2500),
                    "SAM STREAM CONNECT failure becomes IOException");
            check(samFailure.getCause() != null,
                    "SAM STREAM CONNECT failure preserves cause");
            check(samFailure.getMessage().contains("CANT_REACH_PEER"),
                    "SAM STREAM CONNECT failure message is preserved");
            samServer.failConnect = false;

            transport.close();
            transport.close();
            checks++;
            IOException closedError = expectIOException(
                    () -> validatedTransport.dial(target, 100),
                    "closed real I2pSam transport rejects dial");
            check(closedError.getMessage().contains("closed"),
                    "closed I2P adapter error explains state");

            second = new I2pSamTransport(sam);
            Socket secondSocket = second.dial(target, 2500);
            check(secondSocket != null && !secondSocket.isClosed(),
                    "injected SAM remains usable after transport.close()");
            secondSocket.close();
        } finally {
            if (transport != null) {
                transport.close();
            }
            if (second != null) {
                second.close();
            }
            sam.close();
            samServer.close();
            if (!destFile.delete()) {
                destFile.deleteOnExit();
            }
        }
        samServer.checkNoFailure();
    }

    // ---------------------------------------------------------------------
    // 共享测试工具
    // ---------------------------------------------------------------------

    interface StreamHandler {
        void handle(Socket socket) throws Exception;
    }

    static final class LocalServer implements Closeable {
        private final ServerSocket server;
        private final Thread acceptThread;
        private final List<Socket> clients =
                Collections.synchronizedList(new ArrayList<Socket>());
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private volatile boolean closed;

        LocalServer(final StreamHandler handler) throws IOException {
            server = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(200);
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!closed) {
                        final Socket client;
                        try {
                            client = server.accept();
                        } catch (SocketTimeoutException e) {
                            continue;
                        } catch (IOException e) {
                            if (!closed) {
                                failure.compareAndSet(null, e);
                            }
                            break;
                        }
                        clients.add(client);
                        Thread worker = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    handler.handle(client);
                                } catch (Throwable t) {
                                    if (!closed
                                            && !(t instanceof EOFException)
                                            && !(t instanceof SocketException)) {
                                        failure.compareAndSet(null, t);
                                    }
                                } finally {
                                    closeQuietly(client);
                                }
                            }
                        }, "transport-test-client");
                        worker.setDaemon(true);
                        worker.start();
                    }
                }
            }, "transport-test-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        void checkNoFailure() {
            Throwable t = failure.get();
            if (t != null) {
                throw new AssertionError("local test server failed", t);
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                server.close();
            } catch (IOException ignored) {
                // 测试清理
            }
            synchronized (clients) {
                for (Socket client : clients) {
                    closeQuietly(client);
                }
            }
            try {
                acceptThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static final class SocksRequest {
        final String host;
        final int port;

        SocksRequest(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    static SocksRequest readConnectRequest(InputStream in) throws IOException {
        byte[] head = readFully(in, 4);
        if ((head[0] & 0xFF) != 5) {
            throw new AssertionError("unexpected SOCKS5 request version");
        }
        if ((head[1] & 0xFF) != 1) {
            throw new AssertionError("expected SOCKS5 CONNECT command");
        }
        if ((head[2] & 0xFF) != 0) {
            throw new AssertionError("expected zero SOCKS5 reserved byte");
        }
        if ((head[3] & 0xFF) != 3) {
            throw new AssertionError("expected SOCKS5 DOMAINNAME address");
        }
        int length = readFully(in, 1)[0] & 0xFF;
        String host = new String(readFully(in, length), StandardCharsets.UTF_8);
        byte[] portBytes = readFully(in, 2);
        int port = ((portBytes[0] & 0xFF) << 8) | (portBytes[1] & 0xFF);
        return new SocksRequest(host, port);
    }

    /**
     * 完成 SOCKS5 用户名/密码协商。authStatus 非 0 时发送失败状态并返回 null；
     * 成功时随后读取 CONNECT 请求并返回。
     */
    static SocksRequest serveUserPass(InputStream in, OutputStream out,
                                      String expectedUser, String expectedPass,
                                      int authStatus) throws IOException {
        byte[] greeting = readFully(in, 2);
        if ((greeting[0] & 0xFF) != 5 || (greeting[1] & 0xFF) != 1) {
            throw new AssertionError("unexpected SOCKS5 greeting header");
        }
        byte[] methods = readFully(in, 1);
        if ((methods[0] & 0xFF) != 2) {
            throw new AssertionError(
                    "authenticated transport should offer username/password only");
        }
        send(out, 5, 2);

        byte[] authHead = readFully(in, 2);
        if ((authHead[0] & 0xFF) != 1) {
            throw new AssertionError("unexpected RFC 1929 auth version");
        }
        String user = new String(readFully(in, authHead[1] & 0xFF),
                StandardCharsets.UTF_8);
        int passwordLength = readFully(in, 1)[0] & 0xFF;
        String pass = new String(readFully(in, passwordLength),
                StandardCharsets.UTF_8);
        if (!expectedUser.equals(user) || !expectedPass.equals(pass)) {
            throw new AssertionError("unexpected SOCKS5 credentials");
        }
        send(out, 1, authStatus);
        if (authStatus != 0) {
            return null;
        }
        return readConnectRequest(in);
    }

    static void echoUntilClosed(InputStream in, OutputStream out,
                                CountDownLatch sessionClosed) throws IOException {
        try {
            byte[] buffer = new byte[256];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            }
        } catch (SocketException e) {
            // 对端突然关闭同样表示测试会话结束
        } finally {
            if (sessionClosed != null) {
                sessionClosed.countDown();
            }
        }
    }

    static void awaitClientClosed(Socket socket, InputStream in,
                                  CountDownLatch closedLatch) throws IOException {
        try {
            socket.setSoTimeout(3000);
            int b = in.read();
            if (b >= 0) {
                throw new AssertionError("client sent unexpected data after terminal reply");
            }
        } catch (SocketTimeoutException e) {
            throw new AssertionError("client socket was not closed in time");
        } catch (SocketException e) {
            // 对端关闭时未读完的应答可能触发 RST，同样视为已关闭
        } finally {
            closedLatch.countDown();
        }
    }

    static final class SamMockServer implements Closeable {
        final String publicDestination = repeat('A', 380) + "==";
        final String privateDestination = repeat('B', 380) + "==";
        final LocalServer server;
        volatile boolean failConnect;
        volatile String lastDestination;
        volatile String lastStreamConnectLine;

        SamMockServer() throws IOException {
            server = new LocalServer(new StreamHandler() {
                @Override
                public void handle(Socket socket) throws Exception {
                    SamMockServer.this.handleSam(socket);
                }
            });
        }

        int port() {
            return server.port();
        }

        void handleSam(Socket socket) throws Exception {
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = socket.getOutputStream();
            String line;
            while ((line = readLine(in)) != null) {
                if (line.startsWith("HELLO ")) {
                    sendLine(out, "SAM HELLO RESULT=OK VERSION=3.3");
                } else if (line.startsWith("DEST GENERATE")) {
                    sendLine(out, "DEST REPLY PUB=" + publicDestination
                            + " PRIV=" + privateDestination);
                } else if (line.startsWith("SESSION CREATE")) {
                    sendLine(out, "SESSION STATUS RESULT=OK");
                } else if (line.startsWith("STREAM CONNECT")) {
                    lastStreamConnectLine = line;
                    lastDestination = destinationFrom(line);
                    if (failConnect) {
                        sendLine(out, "STREAM STATUS RESULT=CANT_REACH_PEER");
                        return;
                    }
                    sendLine(out, "STREAM STATUS RESULT=OK");
                    byte[] buffer = new byte[1024];
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        if (read > 0) {
                            out.write(buffer, 0, read);
                            out.flush();
                        }
                    }
                    return;
                } else {
                    sendLine(out, "RESULT=FAIL");
                }
            }
        }

        static String destinationFrom(String line) {
            String marker = " DESTINATION=";
            int start = line.indexOf(marker);
            if (start < 0) {
                return null;
            }
            start += marker.length();
            int end = line.indexOf(' ', start);
            if (end < 0) {
                end = line.length();
            }
            return line.substring(start, end);
        }

        void checkNoFailure() {
            server.checkNoFailure();
        }

        @Override
        public void close() {
            server.close();
        }
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                if (buffer.size() >= 65536) {
                    throw new IOException("line too long");
                }
                buffer.write(b);
            }
        }
        if (b < 0 && buffer.size() == 0) {
            return null;
        }
        return buffer.toString("UTF-8");
    }

    static void sendLine(OutputStream out, String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static void send(OutputStream out, int... values) throws IOException {
        for (int value : values) {
            out.write(value & 0xFF);
        }
        out.flush();
    }

    static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) {
                throw new EOFException("unexpected EOF after " + offset + " bytes");
            }
            offset += read;
        }
        return data;
    }

    static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // 测试清理
        }
    }
}
