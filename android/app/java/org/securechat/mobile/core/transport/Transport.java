package org.securechat.mobile.core.transport;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;

/**
 * 可插拔传输抽象。
 *
 * <p>实现只负责把某个 {@link Endpoint} 变成已连接 {@link Socket}，
 * 不负责事件协议、身份认证或地址发现。传输类型用稳定的字符串 ID 表示，
 * 必须与 {@link Endpoint#transportId} 匹配，例如 "tor"、"i2p" 或自定义中继类型。</p>
 *
 * <p>{@link #dial(Endpoint, int)} 是阻塞调用，成功时返回已连接的 Socket，
 * 失败时抛出 {@link IOException}，由调用方按 {@link EndpointBook} 的顺序尝试下一个端点。
 * {@code timeoutMs} 为非负毫秒数；0 表示不额外限制超时，具体实现可以设置自身上限。</p>
 */
public interface Transport extends Closeable {
    /** 稳定传输类型 ID，与端点记录的 transportId 对应。 */
    String transportId();

    /** 当前是否能主动连接对端。 */
    boolean canDial();

    /** 当前是否能监听入站连接；监听 API 留待后续阶段定义。 */
    boolean canListen();

    /**
     * 连接端点并返回可用 Socket。
     *
     * @param endpoint  要连接的端点，其 transportId 应与本传输一致
     * @param timeoutMs 连接超时毫秒数，必须 >= 0
     * @throws IOException 连接失败或超时
     */
    Socket dial(Endpoint endpoint, int timeoutMs) throws IOException;

    /** 释放传输持有的线程、套接字和其他资源。 */
    @Override
    void close() throws IOException;
}
