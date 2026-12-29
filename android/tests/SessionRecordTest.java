package org.securechat.mobile.core.session;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/** 纯 JVM 测试：SessionRecord 的不可变性、默认值与字段常量，不依赖 Android。 */
public final class SessionRecordTest {
    static int checks = 0;

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static SessionRecord record(String id, String kind, boolean active) {
        return new SessionRecord(id, kind, "群聊", "group:fpr1", "onion1", "fpr1",
                active, "{\"role\":\"host\",\"useBridge\":true}", 100L, 200L, 300L);
    }

    public static void main(String[] args) {
        check(SessionRecord.KIND_HOST.equals("host"), "kind host");
        check(SessionRecord.KIND_JOIN.equals("join"), "kind join");
        check(SessionRecord.KIND_SOLO.equals("solo"), "kind solo");
        check(SessionRecord.KIND_COMMUNITY.equals("community"), "kind community");

        SessionRecord r = record("s1", SessionRecord.KIND_HOST, true);
        check(r.id.equals("s1"), "id");
        check(r.kind.equals("host"), "kind");
        check(r.title.equals("群聊"), "title");
        check(r.groupKey.equals("group:fpr1"), "groupKey");
        check(r.hostOnion.equals("onion1"), "hostOnion");
        check(r.hostFpr.equals("fpr1"), "hostFpr");
        check(r.active, "active");
        check(r.configJson.equals("{\"role\":\"host\",\"useBridge\":true}"), "configJson");
        check(r.createdAt == 100L && r.updatedAt == 200L && r.lastActiveAt == 300L, "times");

        SessionRecord nulls = new SessionRecord("s2", "solo", null, null, null, null,
                false, null, 0L, 0L, 0L);
        check(nulls.title.equals("") && nulls.groupKey.equals("")
                        && nulls.hostOnion.equals("") && nulls.hostFpr.equals("")
                        && nulls.configJson.equals(""), "null strings become empty");
        check(!nulls.active, "inactive");

        boolean rejectedId = false;
        try {
            record("  ", "solo", false);
        } catch (IllegalArgumentException expected) {
            rejectedId = true;
        }
        check(rejectedId, "blank id rejected");

        boolean rejectedKind = false;
        try {
            record("s3", null, false);
        } catch (IllegalArgumentException expected) {
            rejectedKind = true;
        }
        check(rejectedKind, "null kind rejected");

        SessionRecord same = record("s1", SessionRecord.KIND_HOST, true);
        check(r.equals(same) && r.hashCode() == same.hashCode(), "value equality");
        SessionRecord diff = record("s1", SessionRecord.KIND_HOST, false);
        check(!r.equals(diff), "active participates in equality");
        check(r.toString().contains("s1"), "toString includes id");

        check(SessionRecord.class.getModifiers() != 0
                && Modifier.isFinal(SessionRecord.class.getModifiers()), "class final");
        for (Field f : SessionRecord.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            check(Modifier.isFinal(f.getModifiers()), "field final: " + f.getName());
            check(f.getType() == String.class || f.getType() == boolean.class
                    || f.getType() == long.class, "immutable field type: " + f.getName());
        }
        System.out.println("SESSION_RECORD_TEST_OK checks=" + checks);
    }
}
