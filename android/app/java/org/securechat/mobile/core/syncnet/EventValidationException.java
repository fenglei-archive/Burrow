package org.securechat.mobile.core.syncnet;

/** 远端事件未通过结构或签名校验。失败页不得并入本地存储，也不得推进来源游标。 */
public final class EventValidationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public EventValidationException(String message) {
        super(message);
    }

    public EventValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
