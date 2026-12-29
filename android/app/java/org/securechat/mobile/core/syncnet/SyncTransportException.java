package org.securechat.mobile.core.syncnet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.securechat.mobile.core.transport.Endpoint;

/**
 * 一次 {@link TransportSyncRuntime#pullFromPeer} 在所有候选端点都失败后抛出。
 *
 * <p>{@link #getAttempts()} 按实际尝试顺序记录每个端点的失败阶段和原因；
 * 未知传输、不可拨号、拨号失败、连接超时、对端关闭、协议错误都属于端点失败。
 * 本地参数错误、游标群归属错误和事件校验失败不会触发回退，也不包装进本异常，
 * 而是分别以 {@link IllegalArgumentException}、{@link EventValidationException}
 * 原样抛出。</p>
 */
public final class SyncTransportException extends IOException {
    private static final long serialVersionUID = 1L;

    private final String sourceId;
    private final String groupId;
    private final List<Attempt> attempts;

    SyncTransportException(String sourceId, String groupId, List<Attempt> attempts,
                           Throwable lastCause) {
        super(buildMessage(sourceId, groupId, attempts), lastCause);
        this.sourceId = sourceId;
        this.groupId = groupId;
        this.attempts = Collections.unmodifiableList(new ArrayList<>(attempts));
    }

    public String getSourceId() {
        return sourceId;
    }

    public String getGroupId() {
        return groupId;
    }

    /** 实际尝试过的端点失败记录；全部端点过期/重复时为 empty。 */
    public List<Attempt> getAttempts() {
        return attempts;
    }

    /**
     * 单个端点的失败记录。phase 取值：
     * {@code "transport"}（无传输、不可拨号、transportId 不一致）、
     * {@code "dial"}（拨号异常/返回无效 socket）、{@code "auth"}（启用握手认证后
     * 群密钥缺失/非法、对端拒绝、proof 不匹配、握手格式错误/超时/EOF）、
     * {@code "pull"}（连接建立后超时、EOF、协议或分页错误）。
     */
    public static final class Attempt {
        public final Endpoint endpoint;
        public final String phase;
        public final boolean transportFound;
        public final String message;
        public final Throwable cause;

        Attempt(Endpoint endpoint, String phase, boolean transportFound, String message,
                Throwable cause) {
            this.endpoint = endpoint;
            this.phase = phase;
            this.transportFound = transportFound;
            this.message = message == null ? "" : message;
            this.cause = cause;
        }

        @Override
        public String toString() {
            return "{endpoint=" + endpoint
                    + ", phase=" + phase
                    + ", transportFound=" + transportFound
                    + ", error=" + message + '}';
        }
    }

    private static String buildMessage(String sourceId, String groupId,
                                       List<Attempt> attempts) {
        StringBuilder message = new StringBuilder();
        message.append("sync pull failed for sourceId='").append(sourceId)
                .append("' groupId='").append(groupId).append("'");
        if (attempts.isEmpty()) {
            message.append(": no usable endpoints (missing, expired, or duplicate)");
            return message.toString();
        }
        message.append(" after ").append(attempts.size()).append(" attempt(s): ");
        for (int i = 0; i < attempts.size(); i++) {
            if (i > 0) message.append("; ");
            Attempt attempt = attempts.get(i);
            message.append('[').append(attempt.endpoint.transportId).append(' ')
                    .append(attempt.endpoint.address).append(':')
                    .append(attempt.endpoint.port).append("] ")
                    .append(attempt.message);
        }
        return message.toString();
    }
}
