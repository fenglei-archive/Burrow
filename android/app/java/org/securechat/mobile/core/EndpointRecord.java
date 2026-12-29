package org.securechat.mobile.core;

/**
 * 设备的一个可替换传输端点，对应 endpoints 表一行。
 *
 * 身份由 deviceId（密钥身份）决定，transport/address/port 只是可替换的传输地址。
 * expiresAt == 0 表示该端点未设置过期时间；大于 0 时表示绝对过期时间戳（毫秒）。
 */
public final class EndpointRecord {
    public final String deviceId;
    public final String transport;
    public final String address;
    public final int port;
    public final int priority;
    public final long expiresAt;
    public final byte[] signature;
    public final long updatedAt;

    public EndpointRecord(String deviceId, String transport, String address, int port,
                          long expiresAt, byte[] signature, long updatedAt) {
        this(deviceId, transport, address, port, 0, expiresAt, signature, updatedAt);
    }

    public EndpointRecord(String deviceId, String transport, String address, int port,
                          int priority, long expiresAt, byte[] signature, long updatedAt) {
        if (deviceId == null || deviceId.trim().isEmpty()) {
            throw new IllegalArgumentException("device id");
        }
        if (transport == null || transport.trim().isEmpty()) {
            throw new IllegalArgumentException("transport");
        }
        if (address == null || address.trim().isEmpty()) {
            throw new IllegalArgumentException("address");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port");
        }
        this.deviceId = deviceId;
        this.transport = transport;
        this.address = address;
        this.port = port;
        this.priority = priority;
        this.expiresAt = expiresAt;
        this.signature = signature == null ? new byte[0] : signature.clone();
        this.updatedAt = updatedAt;
    }

    /** expiresAt == 0 视为永不过期。 */
    public boolean isExpired(long now) {
        return expiresAt > 0L && expiresAt <= now;
    }
}
