package org.securechat.mobile.core.importing;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * 纯 JVM 测试：不依赖 Android，不写 SQLite。验证 LegacyJsonReader 对
 * group_role.json / group_host.json / private_contacts.json / dm_local.json
 * 的真实写入格式（字段来自 GroupController）的解析、稳定 ID、方向、关系与保留字段。
 */
public final class LegacyImportTest {
    static int checks = 0;

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static void eq(Object expected, Object actual, String label) {
        check(expected == null ? actual == null : expected.equals(actual),
                label + " expected=" + expected + " actual=" + actual);
    }

    static String join(String... lines) {
        return String.join("\n", lines);
    }

    static boolean hasIssue(LegacySnapshot s, String code) {
        for (LegacyIssue i : s.issues) if (code.equals(i.code)) return true;
        return false;
    }

    static int countIssues(LegacySnapshot s, String code) {
        int n = 0;
        for (LegacyIssue i : s.issues) if (code.equals(i.code)) n++;
        return n;
    }

    static boolean hasUnmapped(LegacySnapshot s, String path) {
        for (LegacyField f : s.unmappedFields) if (path.equals(f.path)) return true;
        return false;
    }

    static boolean hasLocalUnmapped(List<LegacyField> fields, String path) {
        for (LegacyField f : fields) if (path.equals(f.path)) return true;
        return false;
    }

    static LegacyMessage byOriginalId(List<LegacyMessage> list, String id) {
        for (LegacyMessage m : list) if (id.equals(m.originalId)) return m;
        throw new AssertionError("message with originalId not found: " + id);
    }

    static LegacyMessage byText(List<LegacyMessage> list, String text, int occurrence) {
        int n = 0;
        for (LegacyMessage m : list) {
            if (text.equals(m.text)) {
                if (n == occurrence) return m;
                n++;
            }
        }
        throw new AssertionError("message with text not found: " + text + " #" + occurrence);
    }

    public static void main(String[] args) throws Exception {
        hostSnapshot();
        joinSnapshot();
        soloSnapshot();
        missingRoleSnapshot();
        duplicateIdsAndBadShapes();
        fileSnapshotAndMalformed();
        groupKeyOverride();
        check(LegacySnapshot.databaseV1Gaps().size() >= 10,
                "database column gap notes exposed for next migration phase");
        System.out.println("LEGACY_IMPORT_TEST_OK checks=" + checks);
    }

    // ---- 1. host：群成员、群历史、群主中转 DM、联系人、本地私聊、outbox ----

    static void hostSnapshot() throws Exception {
        String roleJson = join(
                "{",
                "  \"role\":\"host\",",
                "  \"name\":\"Alice\",",
                "  \"useBridge\":false",
                "}");
        String hostJson = join(
                "{",
                "  \"name\":\"Alice\",",
                "  \"members\":[",
                "    {\"id\":\"host-1\",\"name\":\"Alice\",\"onion\":\"host.onion\",\"avatar\":\"e:1\"},",
                "    {\"id\":\"bob-1\",\"name\":\"Bob\",\"onion\":\"bob.onion\",\"avatar\":\"\"},",
                "    {\"id\":\"carol-1\",\"name\":\"Carol\",\"onion\":\"\",\"avatar\":\"\"},",
                "    {\"id\":\"carol-1\",\"name\":\"Carol2\",\"onion\":\"carol.onion\",\"avatar\":\"\"},",
                "    {\"id\":\"dave-1\",\"name\":\"Dave\",\"onion\":\"\",\"avatar\":\"\",\"future\":\"keep-me\"}",
                "  ],",
                "  \"history\":[",
                "    {\"kind\":\"chat\",\"from\":\"Bob\",\"fromId\":\"bob-1\",\"text\":\"hello group\",\"ts\":1700000000001,\"id\":\"h-in\",\"read\":false},",
                "    {\"kind\":\"chat\",\"from\":\"Alice\",\"fromId\":\"host-1\",\"text\":\"hello bob\",\"ts\":1700000000002,\"id\":\"\",\"read\":true},",
                "    {\"kind\":\"sys\",\"from\":\"\",\"fromId\":\"\",\"text\":\"Bob joined\",\"ts\":1700000000003,\"id\":\"h-sys\",\"read\":true},",
                "    {\"kind\":\"chat\",\"from\":\"Bob\",\"fromId\":\"bob-1\",\"text\":\"no id msg\",\"ts\":1700000000004,\"read\":true,\"extra\":\"hist-extra\"}",
                "  ],",
                "  \"dms\":[",
                "    {\"from\":\"Bob\",\"fromId\":\"bob-1\",\"toId\":\"carol-1\",\"text\":\"secret to carol\",\"ts\":1700000000010},",
                "    {\"from\":\"Bob\",\"fromId\":\"bob-1\",\"toId\":\"host-1\",\"text\":\"hi alice\",\"ts\":1700000000011},",
                "    {\"from\":\"Bob\",\"fromId\":\"bob-1\",\"toId\":\"host-1\",\"text\":\"hi alice\",\"ts\":1700000000011}",
                "  ],",
                "  \"topExtra\":\"host-top\"",
                "}");
        String contactsJson = join(
                "{",
                "  \"contacts\":[",
                "    {\"id\":\"bob-1\",\"name\":\"Bob Contact\",\"onion\":\"bob.onion\",\"avatar\":\"i:abc\",\"i2p\":\"i2p-bob\",\"extra\":\"c-extra\"},",
                "    {\"id\":\"erin-1\",\"name\":\"Erin\",\"onion\":\"erin.onion\",\"avatar\":\"\",\"i2p\":\"\"}",
                "  ]",
                "}");
        String dmJson = join(
                "{",
                "  \"msgs\":[",
                "    {\"peer\":\"bob-1\",\"dir\":\"out\",\"from\":\"Alice\",\"fromId\":\"host-1\",\"text\":\"hello bob\",\"ts\":1700000000020,\"id\":\"m-out-1\",\"read\":true},",
                "    {\"peer\":\"bob-1\",\"dir\":\"in\",\"from\":\"Bob\",\"fromId\":\"bob-1\",\"text\":\"hi alice\",\"ts\":1700000000011,\"id\":\"m-in-1\",\"read\":false},",
                "    {\"peer\":\"carol-1\",\"dir\":\"in\",\"from\":\"Carol\",\"fromId\":\"carol-1\",\"text\":\"no id dm\",\"ts\":1700000000030,\"read\":true,\"future\":\"dm-extra\"}",
                "  ],",
                "  \"outbox\":[",
                "    {\"peer\":\"bob-1\",\"text\":\"hello bob\",\"ts\":1700000000020},",
                "    {\"peer\":\"erin-1\",\"text\":\"pending to erin\",\"ts\":1700000000040}",
                "  ],",
                "  \"dmRootExtra\":123",
                "}");

        LegacySnapshot s = LegacyJsonReader.readSnapshot(roleJson, hostJson, contactsJson, dmJson,
                "host-1", "Alice", "");

        // group_role.json
        check(s.hasRole(), "host role parsed");
        eq("host", s.role.role, "role field");
        eq("Alice", s.role.name, "role name");
        check(!s.role.useBridge, "useBridge false");
        eq("", s.role.onion, "role onion absent");
        eq("", s.role.fpr, "role fpr absent");
        check(s.role.unmappedFields.isEmpty(), "role has no unknown fields");
        check(s.presentSources().contains("group_role.json"), "role in presentSources");

        // group_host.json
        check(s.group != null, "host group present");
        eq("group:host-1", s.group.key, "host group key from selfId");
        eq("host-1", s.group.hostId, "host id");
        eq("Alice", s.group.name, "group name");
        eq(5, s.group.members.size(), "member rows preserved incl duplicate id");
        eq(4, s.group.history.size(), "history count");
        eq(3, s.group.relayDms.size(), "relay dm count");
        check(hasLocalUnmapped(s.group.unmappedFields, "topExtra"), "group root unknown field kept");
        check(hasLocalUnmapped(s.group.members.get(4).unmappedFields, "future"),
                "member unknown field kept");
        check(s.group.rawJson.contains("topExtra"), "group rawJson preserved");
        check(hasIssue(s, LegacyIssue.DUPLICATE_MEMBER_ID), "duplicate member id reported");
        check(!hasIssue(s, LegacyIssue.ROLE_MISSING), "role file present, not missing");

        LegacyMessage hIn = byOriginalId(s.group.history, "h-in");
        eq("legacy:group-history:group:host-1:id:h-in", hIn.legacyId, "history provided id namespaced");
        eq("in", hIn.direction, "history inbound direction");
        eq("bob-1", hIn.authorId, "history author id");
        eq("Bob", hIn.authorName, "history author name");
        eq("", hIn.recipientId, "history has no per-recipient");
        eq("group:host-1", hIn.groupId, "history group id");
        eq("chat", hIn.kind, "history kind");
        eq(1700000000001L, hIn.timestamp, "history timestamp");
        eq(Boolean.FALSE, hIn.read, "history read false preserved");
        eq(LegacyMessage.SOURCE_GROUP_HISTORY, hIn.source, "history source");

        LegacyMessage hOut = byText(s.group.history, "hello bob", 0);
        check(hOut.originalId == null, "empty history id treated as missing");
        check(hOut.legacyId.startsWith("legacy:group-history:group:host-1:h:"),
                "missing history id hashed");
        eq("out", hOut.direction, "history outbound direction from selfId");
        eq("host-1", hOut.authorId, "history outbound author");
        eq("chat", hOut.kind, "history chat kind");

        LegacyMessage hSys = byOriginalId(s.group.history, "h-sys");
        eq("sys", hSys.direction, "system history direction");
        eq("sys", hSys.kind, "system history kind");
        eq("", hSys.authorId, "system history has no author");

        LegacyMessage hNoId = byText(s.group.history, "no id msg", 0);
        check(hNoId.originalId == null, "history no id");
        check(hNoId.legacyId.startsWith("legacy:group-history:group:host-1:h:"),
                "history no id hashed namespace");
        eq("in", hNoId.direction, "history no id inbound");
        eq(Boolean.TRUE, hNoId.read, "history read default true");
        check(hasLocalUnmapped(hNoId.unmappedFields, "extra"), "history extra field kept");

        // 相同输入快照的哈希 ID 稳定
        LegacySnapshot again = LegacyJsonReader.readSnapshot(roleJson, hostJson, contactsJson, dmJson,
                "host-1", "Alice", "");
        eq(hNoId.legacyId, byText(again.group.history, "no id msg", 0).legacyId,
                "missing-id history hash stable across parses");
        eq(hOut.legacyId, byText(again.group.history, "hello bob", 0).legacyId,
                "second missing-id history hash stable across parses");

        // group_host.json dms（群主中转）
        LegacyMessage relay = byText(s.group.relayDms, "secret to carol", 0);
        eq("relay", relay.direction, "relay between other members");
        eq("", relay.peerId, "third-party relay has no self peer");
        eq("bob-1", relay.authorId, "relay author id");
        eq("carol-1", relay.recipientId, "relay recipient id");
        eq("group:host-1", relay.groupId, "relay group id");
        eq("relay:bob-1|carol-1", relay.conversationKey, "relay pair conversation key");
        eq(LegacyMessage.CONVERSATION_RELAY_DM, relay.conversationType, "relay conversation type");
        eq(LegacyMessage.KIND_DM, relay.kind, "relay kind dm");
        check(relay.read == null, "relay has no read field");
        check(relay.legacyId.startsWith("legacy:group-relay-dm:group:host-1:h:"),
                "relay no id hashed");

        LegacyMessage relayToSelf = byText(s.group.relayDms, "hi alice", 0);
        LegacyMessage relayToSelfDup = byText(s.group.relayDms, "hi alice", 1);
        eq("in", relayToSelf.direction, "relay to self inbound");
        eq("bob-1", relayToSelf.peerId, "relay to self peer");
        eq("host-1", relayToSelf.recipientId, "relay to self recipient");
        eq(relayToSelf.legacyId + "#2", relayToSelfDup.legacyId,
                "identical relay dm gets deterministic suffix");

        // private_contacts.json
        eq(2, s.contacts.size(), "contacts count");
        eq("bob-1", s.contacts.get(0).id, "contact id");
        eq("Bob Contact", s.contacts.get(0).name, "contact name");
        eq("bob.onion", s.contacts.get(0).onion, "contact onion");
        eq("i:abc", s.contacts.get(0).avatar, "contact avatar");
        eq("i2p-bob", s.contacts.get(0).i2p, "contact i2p");
        eq(LegacyContact.RELATION_EXTRA_CONTACT, s.contacts.get(0).relationship,
                "host-mode contact is extra contact");
        eq(LegacyContact.RELATION_EXTRA_CONTACT, s.contacts.get(1).relationship,
                "second host-mode contact is extra contact");
        check(hasLocalUnmapped(s.contacts.get(0).unmappedFields, "extra"),
                "contact unknown field kept");

        // dm_local.json msgs
        eq(3, s.localDmMessages.size(), "local dm count");
        LegacyMessage mOut = byOriginalId(s.localDmMessages, "m-out-1");
        eq("legacy:local-dm:bob-1:id:m-out-1", mOut.legacyId, "local dm id namespaced");
        eq("out", mOut.direction, "local dm out dir");
        eq("bob-1", mOut.peerId, "local dm peer");
        eq("bob-1", mOut.recipientId, "local dm out recipient is peer");
        eq("host-1", mOut.authorId, "local dm out author");
        eq("Alice", mOut.authorName, "local dm out author name");
        eq("", mOut.groupId, "local dm has no group");
        eq("bob-1", mOut.conversationKey, "local dm conversation key");
        eq(Boolean.TRUE, mOut.read, "local dm read");
        eq(1700000000020L, mOut.timestamp, "local dm ts");

        LegacyMessage mIn = byOriginalId(s.localDmMessages, "m-in-1");
        eq("in", mIn.direction, "local dm in dir");
        eq("bob-1", mIn.authorId, "local dm in author");
        eq("host-1", mIn.recipientId, "local dm in recipient is selfId");
        eq(Boolean.FALSE, mIn.read, "local dm read false preserved");

        LegacyMessage mCarol = byText(s.localDmMessages, "no id dm", 0);
        check(mCarol.originalId == null, "local dm missing id");
        check(mCarol.legacyId.startsWith("legacy:local-dm:carol-1:h:"),
                "local dm missing id hashed");
        eq("carol-1", mCarol.authorId, "local dm author id");
        eq("host-1", mCarol.recipientId, "local dm inbound recipient");
        check(hasLocalUnmapped(mCarol.unmappedFields, "future"),
                "local dm unknown field kept");

        // dm_local.json outbox
        eq(2, s.outbox.size(), "outbox count");
        LegacyOutbox ob0 = s.outbox.get(0);
        check(ob0.legacyId.startsWith("legacy:local-outbox:h:"), "outbox hashed id");
        eq("bob-1", ob0.peerId, "outbox peer");
        eq("hello bob", ob0.text, "outbox text");
        eq(1700000000020L, ob0.timestamp, "outbox ts");
        eq(mOut.legacyId, ob0.linkedMessageLegacyId, "outbox linked to local outbound message");
        LegacyOutbox ob1 = s.outbox.get(1);
        eq("erin-1", ob1.peerId, "second outbox peer");
        check(ob1.linkedMessageLegacyId == null, "outbox without matching message keeps null link");
        check(ob0.unmappedFields.isEmpty(), "outbox has no unknown fields");

        // 会话聚合
        eq(4, s.conversations.size(), "group + bob + carol + erin conversations");
        LegacyConversation groupConv = s.conversation("group:host-1");
        check(groupConv != null, "group conversation present");
        eq(LegacyConversation.TYPE_GROUP, groupConv.type, "group conversation type");
        eq(4, groupConv.messages.size(), "group conversation messages");
        eq("Alice", groupConv.title, "group title from file name");
        LegacyConversation bobConv = s.conversation("bob-1");
        check(bobConv != null, "bob conversation present");
        eq(LegacyConversation.TYPE_DM, bobConv.type, "bob conversation type");
        eq(2, bobConv.messages.size(), "bob dm messages");
        eq(1, bobConv.outbox.size(), "bob outbox");
        eq("Bob", bobConv.title, "member name takes precedence over contact name");
        LegacyConversation carolConv = s.conversation("carol-1");
        eq(1, carolConv.messages.size(), "carol dm messages");
        eq("Carol2", carolConv.title, "duplicate member id last name wins like GroupController map");
        LegacyConversation erinConv = s.conversation("erin-1");
        check(erinConv != null, "outbox-only conversation present");
        eq(0, erinConv.messages.size(), "outbox-only conversation has no messages");
        eq(1, erinConv.outbox.size(), "outbox-only conversation has outbox");
        eq("Erin", erinConv.title, "outbox-only title from contact");
        eq(2, s.messagesForConversation("bob-1").size(), "messagesForConversation");
        eq(10, s.messages().size(), "group history 4 + relay 3 + local 3");

        // 跨来源重复：群主中转给 host 的 dm 与 dm_local 入站消息配对
        eq(1, s.duplicates.size(), "one cross-source duplicate pair");
        eq(relayToSelf.legacyId, s.duplicates.get(0).first.legacyId, "duplicate first is relay");
        eq(mIn.legacyId, s.duplicates.get(0).second.legacyId, "duplicate second is local dm");
        check(s.duplicates.get(0).reason.contains("dm_local.json"), "duplicate reason mentions source");

        // 未知字段聚合（带文件/索引前缀）
        check(hasUnmapped(s, "group_host.topExtra"), "aggregate host root extra");
        check(hasUnmapped(s, "group_host.members[4].future"), "aggregate member extra");
        check(hasUnmapped(s, "group_host.history[3].extra"), "aggregate history extra");
        check(hasUnmapped(s, "private_contacts.contacts[0].extra"), "aggregate contact extra");
        check(hasUnmapped(s, "dm_local.msgs[2].future"), "aggregate local dm extra");
        check(hasUnmapped(s, "dm_local.dmRootExtra"), "aggregate dm root extra");

        // 原始来源保留
        eq(4, s.rawSources.size(), "all four raw sources kept");
        check(s.rawSources.get("dm_local.json").contains("dmRootExtra"), "raw dm file kept");
        check(s.rawSources.get("private_contacts.json").contains("i2p-bob"), "raw contacts kept");
    }

    // ---- 2. join：role.fpr 是所加入群的群主；遗留 host 文件仍归属本机 selfId 并标记可能过期 ----

    static void joinSnapshot() throws Exception {
        String roleJson = "{\"role\":\"join\",\"name\":\"Joiner\",\"useBridge\":true,"
                + "\"onion\":\"host.onion\",\"fpr\":\"host-9\"}";
        String hostJson = join(
                "{",
                "  \"name\":\"Host\",",
                "  \"members\":[{\"id\":\"host-9\",\"name\":\"Host\"},{\"id\":\"me-1\",\"name\":\"Me\"}],",
                "  \"history\":[{\"kind\":\"chat\",\"from\":\"Me\",\"fromId\":\"me-1\",\"text\":\"mine\",\"ts\":5,\"id\":\"j1\"}],",
                "  \"dms\":[]",
                "}");
        LegacySnapshot s = LegacyJsonReader.readSnapshot(roleJson, hostJson, null, null,
                "me-1", "Me", "");
        check(s.role.isJoin(), "join role");
        eq("host.onion", s.role.onion, "join role onion kept");
        eq("host-9", s.role.fpr, "join role fpr kept");
        check(s.group != null, "join snapshot still exposes host file content");
        eq("group:me-1", s.group.key, "local host file keyed by selfId, not join role.fpr");
        eq("me-1", s.group.hostId, "local host id from selfId, not join role.fpr");
        eq("out", s.group.history.get(0).direction, "join history direction from selfId");
        eq("legacy:group-history:group:me-1:id:j1", s.group.history.get(0).legacyId,
                "legacy host history id uses local selfId group key");
        check(hasIssue(s, LegacyIssue.HOST_STATE_WITHOUT_HOST_ROLE),
                "host file with join role flagged");
        check(s.contacts.isEmpty(), "no contacts");
        eq(1, s.conversations.size(), "group conversation only");
        eq(1, s.conversations.get(0).messages.size(), "group history in conversation");
        eq("Host", s.conversations.get(0).title, "group title");
    }

    // ---- 3. solo：联系人关系、缺 id 的稳定哈希与 outbox 关联 ----

    static void soloSnapshot() throws Exception {
        String roleJson = "{\"role\":\"solo\",\"name\":\"Solo\"}";
        String contactsJson = "{\"contacts\":[{\"id\":\"p1\",\"name\":\"P1\","
                + "\"onion\":\"p1.onion\",\"avatar\":\"\",\"i2p\":\"dest1\"}]}";
        String dmJson = join(
                "{",
                "  \"msgs\":[",
                "    {\"peer\":\"p1\",\"dir\":\"out\",\"from\":\"Solo\",\"fromId\":\"me\",\"text\":\"one\",\"ts\":100},",
                "    {\"peer\":\"p1\",\"dir\":\"out\",\"from\":\"Solo\",\"fromId\":\"me\",\"text\":\"one\",\"ts\":100}",
                "  ],",
                "  \"outbox\":[{\"peer\":\"p1\",\"text\":\"one\",\"ts\":100}]",
                "}");
        LegacySnapshot s = LegacyJsonReader.readSnapshot(roleJson, null, contactsJson, dmJson,
                "me", "Solo", "");
        check(s.role.isSolo(), "solo role");
        check(s.role.useBridge, "useBridge defaults to true when absent");
        check(s.group == null, "no group for solo");
        eq(1, s.contacts.size(), "solo contact count");
        eq(LegacyContact.RELATION_SOLO_CONTACT, s.contacts.get(0).relationship,
                "solo contact relationship");
        eq("dest1", s.contacts.get(0).i2p, "solo contact i2p kept");
        eq(2, s.localDmMessages.size(), "two local dm messages");
        LegacyMessage first = s.localDmMessages.get(0);
        LegacyMessage second = s.localDmMessages.get(1);
        check(first.originalId == null && second.originalId == null, "both ids missing");
        check(first.legacyId.startsWith("legacy:local-dm:p1:h:"), "solo missing id hashed");
        eq(first.legacyId + "#2", second.legacyId, "identical missing-id messages get #2");
        eq("out", first.direction, "solo outbound direction");
        eq("p1", first.recipientId, "solo outbound recipient");
        eq("me", first.authorId, "solo outbound author");
        eq(1, s.outbox.size(), "solo outbox count");
        eq(first.legacyId, s.outbox.get(0).linkedMessageLegacyId,
                "outbox links to first matching outbound message");
        eq(1, s.conversations.size(), "one dm conversation");
        LegacyConversation c = s.conversations.get(0);
        eq("p1", c.key, "dm conversation key");
        eq("P1", c.title, "dm conversation title from contact");
        eq(2, c.messages.size(), "dm conversation keeps duplicate rows");
        eq(1, c.outbox.size(), "dm conversation outbox");
        eq(2, s.messages().size(), "messages() has local dms");
        check(s.duplicates.isEmpty(), "no relay duplicate in solo");
        check(s.issues.isEmpty(), "solo fixture has no issues");
    }

    // ---- 4. 缺少/空白 group_role.json：关系与方向必须显式降级，不能猜 ----

    static void missingRoleSnapshot() throws Exception {
        String hostJson = "{\"name\":\"H\",\"members\":[],\"history\":[{\"kind\":\"chat\","
                + "\"from\":\"X\",\"fromId\":\"x\",\"text\":\"t\",\"ts\":9,\"id\":\"x1\"}],\"dms\":[]}";
        String contactsJson = "{\"contacts\":[{\"id\":\"c1\",\"name\":\"C\"}]}";
        String dmJson = "{\"msgs\":[{\"peer\":\"c1\",\"dir\":\"in\",\"from\":\"C\","
                + "\"fromId\":\"c1\",\"text\":\"hey\",\"ts\":10,\"id\":\"d1\"}],\"outbox\":[]}";

        LegacySnapshot s = LegacyJsonReader.readSnapshot("   ", hostJson, contactsJson, dmJson,
                null, null, "");
        check(s.role == null, "blank role treated as absent");
        check(hasIssue(s, LegacyIssue.BLANK_SOURCE), "blank source reported");
        check(hasIssue(s, LegacyIssue.ROLE_MISSING), "missing role reported");
        check(hasIssue(s, LegacyIssue.HOST_STATE_WITHOUT_HOST_ROLE),
                "host file without role reported");
        eq(LegacyContact.RELATION_UNKNOWN, s.contacts.get(0).relationship,
                "contact relationship unknown without role");
        eq("", s.group.key, "group key unknown without role/selfId");
        eq("", s.group.hostId, "host id unknown without role/selfId");
        eq("unknown", s.group.history.get(0).direction, "history direction unknown without selfId");
        eq("legacy:group-history:unknown:id:x1", s.group.history.get(0).legacyId,
                "unknown group namespace still stable");
        eq("in", s.localDmMessages.get(0).direction, "local dm keeps stored dir without role");
        eq("", s.localDmMessages.get(0).recipientId, "local dm in recipient unknown without selfId");
        eq(2, s.conversations.size(), "unknown-key group conversation + dm conversation");
        eq("", s.conversations.get(0).key, "group conversation key remains empty");
        eq(1, s.conversations.get(0).messages.size(), "group conversation keeps its history");
        eq("c1", s.conversations.get(1).key, "dm conversation key");
        eq(1, s.conversations.get(1).messages.size(), "dm conversation keeps its message");
    }

    // ---- 5. 重复旧 id、错误数组形状与非对象数组元素 ----

    static void duplicateIdsAndBadShapes() throws Exception {
        String roleJson = "{\"role\":\"host\",\"name\":\"H\"}";
        String hostJson = join(
                "{",
                "  \"name\":\"H\",",
                "  \"members\":\"oops\",",
                "  \"history\":[",
                "    {\"kind\":\"chat\",\"from\":\"A\",\"fromId\":\"host-1\",\"text\":\"a\",\"ts\":1,\"id\":\"dup\"},",
                "    {\"kind\":\"chat\",\"from\":\"A\",\"fromId\":\"host-1\",\"text\":\"b\",\"ts\":2,\"id\":\"dup\"},",
                "    \"bad\",",
                "    null",
                "  ],",
                "  \"dms\":[]",
                "}");
        LegacySnapshot s = LegacyJsonReader.readSnapshot(roleJson, hostJson, null, null,
                "host-1", "H", "");
        check(hasIssue(s, LegacyIssue.UNEXPECTED_TYPE), "non-array members reported");
        eq(2, countIssues(s, LegacyIssue.NON_OBJECT_ENTRY), "two bad history entries reported");
        check(s.group.members.isEmpty(), "non-array members does not invent members");
        eq(2, s.group.history.size(), "valid history rows still parsed");
        eq("legacy:group-history:group:host-1:id:dup",
                s.group.history.get(0).legacyId, "first duplicate original id unchanged");
        eq("legacy:group-history:group:host-1:id:dup#2",
                s.group.history.get(1).legacyId, "second duplicate original id suffixed");
        eq(1, countIssues(s, LegacyIssue.DUPLICATE_MESSAGE_ID),
                "duplicate original id reported once");
        eq("out", s.group.history.get(0).direction, "history direction still derived");
        eq("out", s.group.history.get(1).direction, "history direction for second");
    }

    // ---- 6. 文件读取、缺文件、损坏 JSON ----

    static void fileSnapshotAndMalformed() throws Exception {
        File dir = Files.createTempDirectory("legacy-import-test").toFile();
        try {
            write(dir, LegacyJsonReader.ROLE_FILE, "{\"role\":\"solo\",\"name\":\"S\"}");
            LegacySnapshot s = LegacyJsonReader.readSnapshot(dir, "me", "S");
            check(s.role != null && s.role.isSolo(), "file role parsed");
            check(s.group == null, "missing host file -> no group");
            check(s.contacts.isEmpty(), "missing contacts file -> empty contacts");
            check(s.localDmMessages.isEmpty(), "missing dm file -> empty messages");
            eq(1, s.rawSources.size(), "only existing source kept");

            write(dir, LegacyJsonReader.CONTACTS_FILE,
                    "{\"contacts\":[{\"id\":\"p1\",\"name\":\"P1\",\"onion\":\"o\",\"avatar\":\"\",\"i2p\":\"\"}]}");
            write(dir, LegacyJsonReader.HOST_FILE, "{not json");
            boolean threw = false;
            try {
                LegacyJsonReader.readSnapshot(dir, "me", "S");
            } catch (LegacyImportException e) {
                threw = true;
                eq(LegacyJsonReader.HOST_FILE, e.source, "malformed source reported");
            }
            check(threw, "malformed host JSON throws instead of silently dropping data");

            write(dir, LegacyJsonReader.HOST_FILE, "{\"name\":\"S\",\"members\":[],"
                    + "\"history\":[{\"kind\":\"chat\",\"from\":\"Me\",\"fromId\":\"me\","
                    + "\"text\":\"file msg\",\"ts\":7,\"id\":\"f1\"}],\"dms\":[]}");
            write(dir, LegacyJsonReader.DM_FILE, "{\"msgs\":[{\"peer\":\"p1\",\"dir\":\"out\","
                    + "\"from\":\"S\",\"fromId\":\"me\",\"text\":\"dm file\",\"ts\":8,"
                    + "\"id\":\"df1\",\"read\":true}],\"outbox\":[]}");
            s = LegacyJsonReader.readSnapshot(dir, "me", "S");
            eq(1, s.contacts.size(), "file contacts parsed");
            eq(LegacyContact.RELATION_SOLO_CONTACT, s.contacts.get(0).relationship,
                    "solo role file gives solo contact relationship");
            eq(1, s.group.history.size(), "file history parsed");
            eq("out", s.group.history.get(0).direction, "file history direction");
            eq(1, s.localDmMessages.size(), "file dm parsed");
            eq(4, s.rawSources.size(), "four sources when all files exist");
            check(s.presentSources().contains(LegacyJsonReader.DM_FILE), "dm file recorded");
        } finally {
            deleteIfExists(new File(dir, LegacyJsonReader.ROLE_FILE));
            deleteIfExists(new File(dir, LegacyJsonReader.HOST_FILE));
            deleteIfExists(new File(dir, LegacyJsonReader.CONTACTS_FILE));
            deleteIfExists(new File(dir, LegacyJsonReader.DM_FILE));
            deleteIfExists(dir);
        }
    }

    // ---- 7. 显式 groupKeyOverride ----

    static void groupKeyOverride() throws Exception {
        String roleJson = "{\"role\":\"host\",\"name\":\"H\"}";
        String hostJson = "{\"name\":\"H\",\"members\":[],\"history\":[],\"dms\":[]}";
        LegacySnapshot s = LegacyJsonReader.readSnapshot(roleJson, hostJson, null, null,
                "", "H", "group:override-host");
        eq("group:override-host", s.group.key, "override group key");
        eq("override-host", s.group.hostId, "host id derived from override key");
    }

    static void write(File dir, String name, String content) throws Exception {
        Files.write(new File(dir, name).toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    static void deleteIfExists(File file) {
        if (file != null && file.exists()) file.delete();
    }
}
