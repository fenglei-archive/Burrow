package org.securechat.mobile.core.syncnet;

/**
 * 为事件作者查询可信的 Ed25519 公钥（32 字节）。
 *
 * <p>实现必须从已认证的本地成员/身份记录中查表，未知作者返回 null；不要直接
 * 接受远端事件携带的“公钥”字段，否则验签无法绑定到群成员身份。</p>
 */
public interface AuthorKeyProvider {
    /**
     * @return 该作者在该群的 Ed25519 公钥；未知作者返回 null
     */
    byte[] publicKeyFor(String groupId, String authorId);
}
