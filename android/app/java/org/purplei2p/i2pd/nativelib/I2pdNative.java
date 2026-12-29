package org.purplei2p.i2pd.nativelib;

/**
 * 与官方 i2pd Android 3.0.0 的 libi2pd.so JNI 表对接。
 *
 * 注意：类名、包名、方法签名必须与官方 native/jni/jni_bridge.cpp 的 RegisterNatives 保持一致。
 * 这些方法只应在独立 :i2p 进程中由 I2pRouterService 调用。
 */
public final class I2pdNative {
    static {
        System.loadLibrary("i2pd");
    }

    private I2pdNative() {}

    public static native String version();
    public static native String abi();
    public static native void setFatalHandler(FatalHandler handler);

    /** 解析配置并初始化；返回 null 表示成功，否则是错误文本。每个进程只能调用一次。 */
    public static native String init(String dataDir, String[] args, String language);

    /** 启动路由；返回 null 表示成功。 */
    public static native String start();

    /** 停止路由，阻塞。 */
    public static native void stop();

    public static native boolean status(long[] out);
    public static native void setAcceptsTransit(boolean accept);
    public static native void reloadTunnels();
    public static native void setOnline(boolean online);
    public static native String option(String name);
    public static native String[] readLog(long sinceSeq, int max, long[] outFirstSeq);
    public static native String describeOptions();

    /** 与 native/jni/jni_bridge.cpp 中的 StatusIndex 保持一致。 */
    public static final class Status {
        public static final int STATUS_V4 = 0;
        public static final int STATUS_V6 = 1;
        public static final int ERROR_V4 = 2;
        public static final int ERROR_V6 = 3;
        public static final int TESTING_V4 = 4;
        public static final int TESTING_V6 = 5;
        public static final int UPTIME = 6;
        public static final int ACCEPTS_TRANSIT = 7;
        public static final int FLOODFILL = 8;
        public static final int BANDWIDTH_IN = 9;
        public static final int BANDWIDTH_OUT = 10;
        public static final int BANDWIDTH_TRANSIT = 11;
        public static final int TOTAL_RECEIVED = 12;
        public static final int TOTAL_SENT = 13;
        public static final int TOTAL_TRANSIT = 14;
        public static final int TUNNELS_IN = 15;
        public static final int TUNNELS_OUT = 16;
        public static final int TUNNELS_TRANSIT = 17;
        public static final int TUNNEL_SUCCESS_RATE = 18;
        public static final int ROUTERS = 19;
        public static final int FLOODFILLS = 20;
        public static final int LEASE_SETS = 21;
        public static final int SERVICES = 22;
        public static final int NET_ID = 23;
        public static final int SIZE = 24;

        public static final long SERVICE_HTTP_PROXY = 1L;
        public static final long SERVICE_SOCKS_PROXY = 1L << 1;
        public static final long SERVICE_SAM = 1L << 2;
        public static final long SERVICE_BOB = 1L << 3;
        public static final long SERVICE_I2CP = 1L << 4;
        public static final long SERVICE_WEB_CONSOLE = 1L << 5;

        private Status() {}
    }
}
