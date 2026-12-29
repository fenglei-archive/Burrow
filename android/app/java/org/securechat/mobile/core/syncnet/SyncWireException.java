package org.securechat.mobile.core.syncnet;

import java.io.IOException;

/**
 * 复制同步线协议的明确错误。
 *
 * <p>status 取 {@code SyncWire.STATUS_*} 之一。recoverable 只供服务端内部使用：
 * 为 true 表示帧已经完整读入，可以回复错误响应后继续处理连接上的下一条请求；
 * 为 false 表示帧边界/版本/魔数已经不可信，或属于客户端本地解码错误，连接应关闭。</p>
 */
public final class SyncWireException extends IOException {
    private static final long serialVersionUID = 1L;

    private final int status;
    private final boolean recoverable;

    public SyncWireException(int status, String message) {
        this(status, message, false, null);
    }

    public SyncWireException(int status, String message, Throwable cause) {
        this(status, message, false, cause);
    }

    SyncWireException(int status, String message, boolean recoverable) {
        this(status, message, recoverable, null);
    }

    SyncWireException(int status, String message, boolean recoverable, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.recoverable = recoverable;
    }

    public int getStatus() {
        return status;
    }

    public boolean isRecoverable() {
        return recoverable;
    }
}
