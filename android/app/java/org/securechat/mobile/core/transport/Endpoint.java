package org.securechat.mobile.core.transport;

import java.util.Arrays;

/**
 * 不可变传输端点记录。
 *
 * <p>端点身份（去重键）是 {@code (transportId, address, port)}；
 * {@code priority}、{@code expiresAt} 和 {@code signature} 是可刷新的元数据。
 * 端点不绑定任何具体传输实现，Tor、I2P、中继等都使用同一记录。</p>
 *
 * <ul>
 *   <li>{@code transportId}、{@code address} 去除首尾空白后不能为空；</li>
 *   <li>{@code port} 为 0 表示该传输不需要端口（例如匿名覆盖地址），
 *       否则必须在 1..65535；</li>
 *   <li>{@code priority} 越大越优先；</li>
 *   <li>{@code expiresAt} 是 UTC 毫秒时间戳，0 表示永不过期；</li>
 *   <li>{@code signature} 可选，构造和读取时都会复制。</li>
 * </ul>
 */
public final class Endpoint {
    public final String transportId;
    public final String address;
    public final int port;
    public final int priority;
    public final long expiresAt;
    private final byte[] signature;

    public Endpoint(String transportId, String address, int port, int priority,
                    long expiresAt, byte[] signature) {
        this.transportId = requireTransportId(transportId);
        this.address = requireAddress(address);
        this.port = requirePort(port);
        this.priority = priority;
        this.expiresAt = requireExpiresAt(expiresAt);
        this.signature = signature == null ? new byte[0] : signature.clone();
    }

    /** 无签名端点。 */
    public Endpoint(String transportId, String address, int port, int priority, long expiresAt) {
        this(transportId, address, port, priority, expiresAt, null);
    }

    /**
     * 到期时间严格不晚于 {@code now} 时视为过期；{@code expiresAt == 0} 永不过期。
     */
    public boolean isExpired(long now) {
        return expiresAt != 0L && now >= expiresAt;
    }

    /** 返回签名副本；无签名时返回空数组。 */
    public byte[] signature() {
        return signature.clone();
    }

    public boolean hasSignature() {
        return signature.length > 0;
    }

    /** 仅比较端点位置，忽略优先级、有效期和签名。 */
    public boolean sameLocation(Endpoint other) {
        return other != null
                && port == other.port
                && transportId.equals(other.transportId)
                && address.equals(other.address);
    }

    /** 完整值相等，包含优先级、有效期和签名内容。 */
    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof Endpoint)) return false;
        Endpoint that = (Endpoint) other;
        return port == that.port
                && priority == that.priority
                && expiresAt == that.expiresAt
                && transportId.equals(that.transportId)
                && address.equals(that.address)
                && Arrays.equals(signature, that.signature);
    }

    @Override
    public int hashCode() {
        int result = transportId.hashCode();
        result = 31 * result + address.hashCode();
        result = 31 * result + port;
        result = 31 * result + priority;
        result = 31 * result + (int) (expiresAt ^ (expiresAt >>> 32));
        result = 31 * result + Arrays.hashCode(signature);
        return result;
    }

    @Override
    public String toString() {
        return "Endpoint{"
                + "transportId='" + transportId + '\''
                + ", address='" + address + '\''
                + ", port=" + port
                + ", priority=" + priority
                + ", expiresAt=" + expiresAt
                + ", signatureBytes=" + signature.length
                + '}';
    }

    static String requireTransportId(String transportId) {
        if (transportId == null) {
            throw new IllegalArgumentException("transportId is required");
        }
        String normalized = transportId.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("transportId is required");
        }
        return normalized;
    }

    static String requireAddress(String address) {
        if (address == null) {
            throw new IllegalArgumentException("address is required");
        }
        String normalized = address.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("address is required");
        }
        return normalized;
    }

    static int requirePort(int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be 0..65535");
        }
        return port;
    }

    static long requireExpiresAt(long expiresAt) {
        if (expiresAt < 0L) {
            throw new IllegalArgumentException("expiresAt must be >= 0 (0 = never)");
        }
        return expiresAt;
    }
}
