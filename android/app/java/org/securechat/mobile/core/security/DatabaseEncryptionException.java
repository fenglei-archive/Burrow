package org.securechat.mobile.core.security;

/**
 * 社区数据库加密层错误：原生库加载失败、Keystore 不可用、密钥丢失或迁移失败。
 *
 * <p>抛出该类型时调用方不得回退到明文数据库；旧明文库与现有加密库都应保持原样，
 * 以便修复 Keystore/存储问题后重试或人工回滚。</p>
 */
public final class DatabaseEncryptionException extends RuntimeException {
    public DatabaseEncryptionException(String message) {
        super(message);
    }

    public DatabaseEncryptionException(String message, Throwable cause) {
        super(message, cause);
    }
}
