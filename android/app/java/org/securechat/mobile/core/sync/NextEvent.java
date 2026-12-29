package org.securechat.mobile.core.sync;

import org.securechat.mobile.core.Event;

/**
 * {@link EventCreation#prepareNext} 计算出的下一条事件位置。不可变，不持有 EventLog。
 *
 * <p>它只是创建事件的快照；调用方仍需完成签名并把返回的事件加入本地日志。
 * 并发写入同一个 EventLog 时，调用方需要把“prepareNext + 签名 + append”串行化。</p>
 */
public final class NextEvent {
    public final String groupId;
    public final String authorId;
    public final long authorSeq;
    public final String prevHash;
    public final long lamport;

    NextEvent(String groupId, String authorId, long authorSeq, String prevHash, long lamport) {
        this.groupId = groupId;
        this.authorId = authorId;
        this.authorSeq = authorSeq;
        this.prevHash = prevHash;
        this.lamport = lamport;
    }

    /**
     * 使用本快照中的 authorSeq/prevHash/lamport 构造事件。
     *
     * <p>签名流程示例：先用空签名字节构造 unsigned，令签名层对
     * {@code unsigned.signingMaterial()} 签名，再用同样的字段和真实 signature
     * 调用本方法一次。Event 的签名原文不包含 id 和 signature。</p>
     */
    public Event toEvent(String id, String communityId, long timestamp, String type,
                         byte[] payload, byte[] signature) {
        return new Event(id, communityId, groupId, authorId, authorSeq, lamport,
                timestamp, type, payload, prevHash, signature);
    }

    @Override
    public String toString() {
        return "NextEvent{group=" + groupId + ", author=" + authorId
                + ", seq=" + authorSeq + ", lamport=" + lamport
                + ", prevHash=" + prevHash + "}";
    }
}
