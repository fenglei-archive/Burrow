package org.securechat.mobile.core.syncnet;

import java.io.IOException;

/**
 * 同步握手认证失败。包括：对端拒绝、proof 校验失败、握手消息格式/长度非法、
 * 超时、握手期 EOF 以及底层 socket 读写失败。异常消息只包含固定的阶段/原因
 * 描述，不包含群密钥、派生密钥或 proof 内容。
 *
 * <p>任何抛出本异常的握手路径都已关闭对应的 {@link java.net.Socket}。</p>
 */
public final class SyncAuthException extends IOException {
    private static final long serialVersionUID = 1L;

    public SyncAuthException(String message) {
        super(message);
    }

    public SyncAuthException(String message, Throwable cause) {
        super(message, cause);
    }
}
