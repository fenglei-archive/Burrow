package org.securechat.mobile.core.syncnet;

import org.securechat.mobile.core.Event;
import org.securechat.mobile.crypto.Primitives;

/**
 * 使用现有 {@link Primitives#ed25519Verify(byte[], byte[], byte[])} 校验事件签名。
 *
 * <p>签名原文是 {@link Event#signingMaterial()}。作者公钥由
 * {@link AuthorKeyProvider} 提供；未知作者、非 32 字节公钥、空签名或非 64 字节
 * 签名、验签失败都会抛出 {@link EventValidationException}。验签前会先做
 * {@link StructuralEventValidator} 的群归属和字段检查。</p>
 *
 * <p>本类只验证单条事件的作者签名，不验证 prevHash 作者链、authorSeq 连续性、
 * 成员资格变化或密钥轮换策略；这些需要更上层的同步/成员策略配合。</p>
 */
public final class Ed25519EventValidator implements EventValidator {
    private final AuthorKeyProvider keys;
    private final StructuralEventValidator structural = new StructuralEventValidator();

    public Ed25519EventValidator(AuthorKeyProvider keys) {
        if (keys == null) throw new IllegalArgumentException("keys");
        this.keys = keys;
    }

    @Override
    public void validate(String expectedGroupId, Event event) {
        structural.validate(expectedGroupId, event);
        byte[] publicKey;
        try {
            publicKey = keys.publicKeyFor(expectedGroupId, event.authorId);
        } catch (RuntimeException e) {
            throw new EventValidationException("failed to resolve author key for "
                    + event.authorId, e);
        }
        if (publicKey == null || publicKey.length != 32) {
            throw new EventValidationException("unknown or invalid Ed25519 key for author "
                    + event.authorId);
        }
        if (event.signature.length != 64) {
            throw new EventValidationException("event " + event.id
                    + " has no 64-byte Ed25519 signature");
        }
        if (!Primitives.ed25519Verify(publicKey, event.signingMaterial(), event.signature)) {
            throw new EventValidationException("invalid Ed25519 signature on event "
                    + event.id);
        }
    }
}
