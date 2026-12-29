package org.securechat.mobile.core.community;

/**
 * 群聊消息元数据，对应 {@code GroupController.Message} 中需要进入事件日志的字段。
 *
 * <p>这是不可变值对象。构造时即校验字段：字符串按严格 UTF-8 检查、字段大小受限；
 * 非系统消息必须带消息 id、发送者 id 和发送者名称；系统消息允许 fromId/from 为空。
 * 消息正文只接受非空文本，null/空串都不会被静默修正。</p>
 */
public final class GroupMessage {
    public static final String DIR_IN = "in";
    public static final String DIR_OUT = "out";
    public static final String DIR_SYS = "sys";

    public final String msgId;
    public final String dir;
    public final String fromId;
    public final String from;
    public final String text;
    public final long ts;
    public final boolean read;

    public GroupMessage(String msgId, String dir, String fromId, String from,
                        String text, long ts, boolean read) {
        this.msgId = msgId;
        this.dir = dir;
        this.fromId = fromId;
        this.from = from;
        this.text = text;
        this.ts = ts;
        this.read = read;
        GroupMessageCrypto.validateMessage(this);
    }
}
