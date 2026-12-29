package org.securechat.mobile.core.syncnet;

import org.securechat.mobile.core.Event;

/**
 * 默认的结构校验器：只确认事件字段可用且属于预期群。
 *
 * <p>它不验证 Ed25519 签名、不验证 prevHash 作者链、不验证作者是否为群成员，
 * 因此不能防止伪造事件。它的用途是让纯协议/存储测试在不引入密码学依赖时拒绝
 * null、跨群和明显畸形的对象；生产环境必须替换为验签实现。</p>
 */
public final class StructuralEventValidator implements EventValidator {
    @Override
    public void validate(String expectedGroupId, Event event) {
        if (expectedGroupId == null || expectedGroupId.trim().isEmpty()) {
            throw new IllegalArgumentException("expectedGroupId");
        }
        if (event == null) throw new EventValidationException("event is null");
        if (event.id == null || event.id.trim().isEmpty()) {
            throw new EventValidationException("event id is empty");
        }
        if (event.groupId == null || event.groupId.trim().isEmpty()) {
            throw new EventValidationException("event group id is empty");
        }
        if (!expectedGroupId.equals(event.groupId)) {
            throw new EventValidationException("event " + event.id + " belongs to group "
                    + event.groupId + ", expected " + expectedGroupId);
        }
        if (event.authorId == null || event.authorId.trim().isEmpty()) {
            throw new EventValidationException("event author id is empty");
        }
        if (event.authorSeq < 1L) {
            throw new EventValidationException("event authorSeq must be >= 1");
        }
        if (event.lamport < 0L) {
            throw new EventValidationException("event lamport must be >= 0");
        }
        if (event.type == null || event.type.trim().isEmpty()) {
            throw new EventValidationException("event type is empty");
        }
        if (event.payload == null) {
            throw new EventValidationException("event payload is null");
        }
        if (event.prevHash == null) {
            throw new EventValidationException("event prevHash is null");
        }
        if (event.signature == null) {
            throw new EventValidationException("event signature is null");
        }
    }
}
