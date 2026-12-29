package org.securechat.mobile.core.community;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.core.sync.EventHasher;
import org.securechat.mobile.crypto.Primitives;

/**
 * 单个作者在单个群内的事件链写入器（纯内存，不写数据库）。
 *
 * <p>状态只包含该 (groupId, authorId) 的作者链：最后 authorSeq、当前 lamport 逻辑
 * 时钟、对最后一条事件 {@link Event#signingMaterial()} 的 SHA-256（由
 * {@link EventHasher#hashEvent} 计算）以及最后事件。新事件始终在当前状态尾部追加，
 * 并用签名种子或回调产生 64 字节 Ed25519 签名；事件 id 不参与签名原文。收到其他
 * 作者的事件时可用 {@link #observeLamport(long)} 先抬高本地逻辑时钟。</p>
 *
 * <p>从 {@code lastEvent} 恢复时校验其 groupId/authorId 与链配置一致，authorSeq>=1、
 * lamport>=0，然后以 {@code EventHasher.hashEvent(lastEvent)} 作为下一条事件的
 * prevHash。恢复只信任调用方已认证的事件对象；本类不验证 lastEvent 的签名、
 * 作者链历史、成员资格或社区归属，这些应由同步校验层在恢复前完成。</p>
 *
 * <p>所有读写状态的方法使用同一实例锁；{@link #nextEvent} 的“计算序号 → 签名 →
 * 更新链尾”整体串行执行。签名回调应快速返回且不要重入同一实例的 nextEvent。</p>
 */
public final class HostEventChain {
    /** 事件签名回调；必须返回 64 字节 Ed25519 签名。 */
    public interface Signer {
        byte[] sign(byte[] signingMaterial);
    }

    private final String groupId;
    private final String authorId;
    private final Signer signer;

    /** 已分配的最后 authorSeq；空链为 0。 */
    private long authorSeq;
    /** 当前逻辑时钟（最后分配或 observeLamport 观察到的最大值）；空链为 0。 */
    private long lamport;
    /** 最后一条事件的 EventHasher 摘要；空链为空串。 */
    private String prevHash;
    private Event lastEvent;

    /**
     * 从空链开始，使用 32 字节 Ed25519 签名种子。
     */
    public HostEventChain(String groupId, String authorId, byte[] edSeed) {
        this(groupId, authorId, signerForSeed(edSeed), null);
    }

    /**
     * 从已存在的最后一条事件恢复，或 {@code lastEvent == null} 时从空链开始。
     */
    public HostEventChain(String groupId, String authorId, byte[] edSeed, Event lastEvent) {
        this(groupId, authorId, signerForSeed(edSeed), lastEvent);
    }

    /**
     * 从空链开始，使用外部签名回调（例如 Android Keystore/硬件签名封装）。
     */
    public HostEventChain(String groupId, String authorId, Signer signer) {
        this(groupId, authorId, signer, null);
    }

    /**
     * 恢复事件链或从空链开始，使用外部签名回调。
     */
    public HostEventChain(String groupId, String authorId, Signer signer, Event lastEvent) {
        requireText(groupId, "groupId");
        requireText(authorId, "authorId");
        if (signer == null) throw new IllegalArgumentException("signer");
        this.groupId = groupId;
        this.authorId = authorId;
        this.signer = signer;
        this.authorSeq = 0L;
        this.lamport = 0L;
        this.prevHash = "";
        this.lastEvent = null;
        if (lastEvent != null) {
            restore(lastEvent);
        }
    }

    /**
     * 追加一条签名事件并推进链尾。失败时链状态保持不变。
     *
     * @param id          事件 id（不参与签名原文，由调用方保证唯一）
     * @param communityId 社区 id；不能为 null，空串按 Event 语义表示无社区归属
     * @param timestamp   事件时间戳（毫秒），必须 >= 0；排序仍由 lamport 决定
     * @param type        事件类型，例如 {@link Event#TYPE_MESSAGE}
     * @param payload     上层 payload，例如 GroupMessageCrypto 产生的密文
     */
    public synchronized Event nextEvent(String id, String communityId, long timestamp,
                                        String type, byte[] payload) {
        requireText(id, "id");
        if (communityId == null) {
            throw new IllegalArgumentException("communityId");
        }
        if (timestamp < 0L) {
            throw new IllegalArgumentException("timestamp must be >= 0");
        }
        requireText(type, "type");
        if (payload == null) {
            throw new IllegalArgumentException("payload");
        }

        long nextSeq = increment(authorSeq, "authorSeq overflow");
        long nextLamport = increment(lamport, "lamport overflow");
        String nextPrevHash = prevHash;

        Event unsigned = new Event(id, communityId, groupId, authorId,
                nextSeq, nextLamport, timestamp, type, payload, nextPrevHash, new byte[0]);
        byte[] signature;
        try {
            signature = signer.sign(unsigned.signingMaterial());
        } catch (RuntimeException e) {
            throw new IllegalStateException("event signing failed", e);
        }
        if (signature == null || signature.length != 64) {
            throw new IllegalStateException(
                    "event signer must return a 64-byte Ed25519 signature");
        }
        Event signed = new Event(id, communityId, groupId, authorId,
                nextSeq, nextLamport, timestamp, type, payload, nextPrevHash, signature);

        authorSeq = nextSeq;
        lamport = nextLamport;
        prevHash = EventHasher.hashEvent(signed);
        lastEvent = signed;
        return copyEvent(signed);
    }

    public String groupId() {
        return groupId;
    }

    public String authorId() {
        return authorId;
    }

    /** 已分配的最后 authorSeq；空链返回 0。 */
    public synchronized long authorSeq() {
        return authorSeq;
    }

    /** 当前逻辑时钟（最后分配或观察到的最大值）；空链返回 0。 */
    public synchronized long lamport() {
        return lamport;
    }

    /** 最后一条事件的 EventHasher 摘要；空链返回空串。 */
    public synchronized String prevHash() {
        return prevHash;
    }

    /** 下一条事件将使用的 authorSeq；空链为 1。溢出时抛出 IllegalStateException。 */
    public synchronized long nextAuthorSeq() {
        return increment(authorSeq, "authorSeq overflow");
    }

    /** 下一条事件将使用的 lamport；空链为 1。溢出时抛出 IllegalStateException。 */
    public synchronized long nextLamport() {
        return increment(lamport, "lamport overflow");
    }

    /**
     * 合并远端观察到的 Lamport 时钟：仅把本地时钟提高到 max(本地, observed)，
     * 不创建事件、不改变 authorSeq 或 prevHash。下一次 nextEvent 会从该值 +1。
     *
     * <p>用于跨作者同步：收到其他作者/其他群的事件后先调用本方法，避免新事件的
     * Lamport 小于已观察事件，从而保持 {@code EventOrdering} 的因果关系。传入较小
     * 值不会让时钟回退。</p>
     */
    public synchronized void observeLamport(long observed) {
        if (observed < 0L) {
            throw new IllegalArgumentException("observed lamport must be >= 0");
        }
        if (observed > lamport) {
            lamport = observed;
        }
    }

    /**
     * 最后一条已签名事件的防御性副本；空链返回 null。
     */
    public synchronized Event lastEvent() {
        return lastEvent == null ? null : copyEvent(lastEvent);
    }

    private void restore(Event event) {
        if (!groupId.equals(event.groupId)) {
            throw new IllegalArgumentException("last event groupId " + event.groupId
                    + " does not match chain groupId " + groupId);
        }
        if (!authorId.equals(event.authorId)) {
            throw new IllegalArgumentException("last event authorId " + event.authorId
                    + " does not match chain authorId " + authorId);
        }
        if (event.authorSeq < 1L) {
            throw new IllegalArgumentException("last event authorSeq must be >= 1");
        }
        if (event.lamport < 0L) {
            throw new IllegalArgumentException("last event lamport must be >= 0");
        }
        this.authorSeq = event.authorSeq;
        this.lamport = event.lamport;
        // 不信任事件自带 prevHash 作为链尾：恢复出的链尾摘要必须由事件内容重新计算。
        this.prevHash = EventHasher.hashEvent(event);
        this.lastEvent = copyEvent(event);
    }

    private static Signer signerForSeed(byte[] edSeed) {
        if (edSeed == null || edSeed.length != 32) {
            throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
        }
        final byte[] seed = edSeed.clone();
        return new Signer() {
            @Override
            public byte[] sign(byte[] signingMaterial) {
                return Primitives.ed25519Sign(seed, signingMaterial);
            }
        };
    }

    private static long increment(long value, String message) {
        if (value == Long.MAX_VALUE) throw new IllegalStateException(message);
        return value + 1L;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name);
        }
    }

    private static Event copyEvent(Event e) {
        return new Event(e.id, e.communityId, e.groupId, e.authorId,
                e.authorSeq, e.lamport, e.timestamp, e.type,
                e.payload, e.prevHash, e.signature);
    }
}
