package org.securechat.mobile.core.syncnet;

/**
 * 按 groupId 提供 32 字节群密钥（与 {@code GroupMessageCrypto} 使用的群密钥相同），
 * 供同步握手认证使用。
 *
 * <p>实现必须线程安全：服务端可能由多个连接线程并发调用；客户端运行时也可能
 * 由不同来源/群的拉取并发调用。返回 {@code null} 表示未知群或本端没有该群密钥，
 * 握手会拒绝该连接。返回数组长度不是 32 也按缺失/非法密钥处理。</p>
 *
 * <p>返回值只用于本地派生握手认证密钥，不会被写到线路上，也不会被本库修改或
 * 清零；调用方可返回内部缓存的副本。实现不应记录或打印返回值。</p>
 */
public interface SyncGroupKeyProvider {
    /**
     * @param groupId 非空群 id（与同步协议中的 groupId 一致）
     * @return 32 字节群密钥；未知群/无可密钥时返回 null
     */
    byte[] getGroupKey(String groupId);
}
