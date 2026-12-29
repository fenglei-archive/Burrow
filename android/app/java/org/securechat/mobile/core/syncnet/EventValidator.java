package org.securechat.mobile.core.syncnet;

import org.securechat.mobile.core.Event;

/**
 * 远端事件校验钩子。{@link ReplicaSyncCoordinator} 在合并整页之前对页内每个事件
 * 依次调用；任意一个事件抛出 {@link EventValidationException} 时，整页不会 merge，
 * 来源游标也不会前进。
 *
 * <p>默认实现 {@link StructuralEventValidator} 只检查基本结构，不验证作者身份，
 * 不能作为生产环境的信任边界。生产接入必须使用基于已认证群成员公钥的验签实现
 * （例如 {@link Ed25519EventValidator}），并让 {@link AuthorKeyProvider} 返回的
 * 公钥来自可信的成员/身份记录，而不是事件自带或未认证的字段。</p>
 */
public interface EventValidator {
    /**
     * 校验一个属于 expectedGroupId 的远端事件。
     *
     * @throws EventValidationException 事件结构或签名不可接受
     * @throws IllegalArgumentException expectedGroupId 本身非法
     */
    void validate(String expectedGroupId, Event event);
}
