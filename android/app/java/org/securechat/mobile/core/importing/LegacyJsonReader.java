package org.securechat.mobile.core.importing;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.securechat.mobile.core.security.JsonFileCodec;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 读取 GroupController 的四个旧 JSON 文件，产出只读 LegacySnapshot。
 *
 * 只识别 GroupController 实际写出的字段：
 * - group_role.json: role, name, useBridge, onion(可选), fpr(可选)
 * - group_host.json: name, members[{id,name,onion,avatar}],
 *   history[{kind,from,fromId,text,ts,id,read}], dms[{from,fromId,toId,text,ts}]
 * - private_contacts.json: contacts[{id,name,onion,avatar,i2p}]
 * - dm_local.json: msgs[{peer,dir,from,fromId,text,ts,id,read}], outbox[{peer,text,ts}]
 *
 * 不写数据库、不改 GroupController。缺失文件视为没有该部分；空文件记录 BLANK_SOURCE；
 * 整体 JSON 损坏抛 LegacyImportException，避免静默丢数据。未知字段原样收集在
 * unmappedFields，且每个对象/整份来源的原始 JSON 都保留在模型里。
 */
public final class LegacyJsonReader {
    public static final String ROLE_FILE = "group_role.json";
    public static final String HOST_FILE = "group_host.json";
    public static final String CONTACTS_FILE = "private_contacts.json";
    public static final String DM_FILE = "dm_local.json";

    private static final Set<String> ROLE_KEYS = keys("role", "name", "useBridge", "onion", "fpr");
    private static final Set<String> HOST_KEYS = keys("name", "members", "history", "dms");
    private static final Set<String> MEMBER_KEYS = keys("id", "name", "onion", "avatar");
    private static final Set<String> HISTORY_KEYS =
            keys("kind", "from", "fromId", "text", "ts", "id", "read");
    private static final Set<String> HOST_DM_KEYS = keys("from", "fromId", "toId", "text", "ts");
    private static final Set<String> CONTACTS_ROOT_KEYS = keys("contacts");
    private static final Set<String> CONTACT_KEYS = keys("id", "name", "onion", "avatar", "i2p");
    private static final Set<String> DM_ROOT_KEYS = keys("msgs", "outbox");
    private static final Set<String> DM_MSG_KEYS =
            keys("peer", "dir", "from", "fromId", "text", "ts", "id", "read");
    private static final Set<String> OUTBOX_KEYS = keys("peer", "text", "ts");

    private LegacyJsonReader() {}

    public static LegacySnapshot readSnapshot(File filesDir, String selfId, String selfName)
            throws IOException, LegacyImportException {
        return readSnapshot(filesDir, selfId, selfName, "");
    }

    /**
     * @param groupKeyOverride 可选的旧群会话 key（"group:<群主指纹>"）；空串表示按 selfId 推导。
     *                         group_host.json 只由本机 host 模式写入，所以它的群主就是 selfId；
     *                         join 模式 role.fpr 是所加入群的群主，不是这个本地文件的群主。
     */
    public static LegacySnapshot readSnapshot(File filesDir, String selfId, String selfName,
                                              String groupKeyOverride)
            throws IOException, LegacyImportException {
        if (filesDir == null) throw new IOException("filesDir is null");
        String roleJson = readIfExists(new File(filesDir, ROLE_FILE));
        String hostJson = readIfExists(new File(filesDir, HOST_FILE));
        String contactsJson = readIfExists(new File(filesDir, CONTACTS_FILE));
        String dmJson = readIfExists(new File(filesDir, DM_FILE));
        return readSnapshot(roleJson, hostJson, contactsJson, dmJson, selfId, selfName, groupKeyOverride);
    }

    /** 字符串版本：任意参数为 null 表示该文件不存在。 */
    public static LegacySnapshot readSnapshot(String roleJson, String hostJson, String contactsJson,
                                              String dmLocalJson, String selfId, String selfName,
                                              String groupKeyOverride)
            throws LegacyImportException {
        List<LegacyIssue> issues = new ArrayList<>();
        List<LegacyField> unmapped = new ArrayList<>();
        Map<String, String> rawSources = new LinkedHashMap<>();
        String sid = trimToEmpty(selfId);
        String sname = trimToEmpty(selfName);

        String roleText = normalizeSource(ROLE_FILE, roleJson, rawSources, issues);
        String hostText = normalizeSource(HOST_FILE, hostJson, rawSources, issues);
        String contactsText = normalizeSource(CONTACTS_FILE, contactsJson, rawSources, issues);
        String dmText = normalizeSource(DM_FILE, dmLocalJson, rawSources, issues);

        LegacyRole role = null;
        if (roleText != null) {
            role = parseRole(parseObject(ROLE_FILE, roleText), unmapped);
            if (!role.hasRole()) {
                issues.add(new LegacyIssue(LegacyIssue.ROLE_VALUE_MISSING, ROLE_FILE,
                        "role is missing or empty"));
            }
        }
        if (role == null && (hostText != null || contactsText != null || dmText != null)) {
            issues.add(new LegacyIssue(LegacyIssue.ROLE_MISSING, ROLE_FILE,
                    "role file absent or blank; mode-dependent fields are ambiguous"));
        }

        String key = trimToEmpty(groupKeyOverride);
        String hostId = hostIdFromKey(key);
        if (hostId.isEmpty() && !sid.isEmpty()) hostId = sid;
        if (key.isEmpty() && !sid.isEmpty()) key = "group:" + sid;

        LegacyGroup group = null;
        if (hostText != null) {
            JSONObject hostObject = parseObject(HOST_FILE, hostText);
            if (role == null || !role.isHost()) {
                issues.add(new LegacyIssue(LegacyIssue.HOST_STATE_WITHOUT_HOST_ROLE, HOST_FILE,
                        "node role=" + (role == null ? "<missing>" : role.role)
                                + "; host file is local host-mode state (keyed by selfId),"
                                + " possibly stale from an earlier hosted group"));
            }
            group = parseGroup(hostObject, key, hostId, sid, unmapped, issues);
        }

        List<LegacyContact> contacts = new ArrayList<>();
        if (contactsText != null) {
            String relationship;
            if (role != null && (role.isHost() || role.isJoin())) {
                relationship = LegacyContact.RELATION_EXTRA_CONTACT;
            } else if (role != null && role.isSolo()) {
                relationship = LegacyContact.RELATION_SOLO_CONTACT;
            } else {
                relationship = LegacyContact.RELATION_UNKNOWN;
            }
            contacts = parseContacts(parseObject(CONTACTS_FILE, contactsText),
                    relationship, unmapped, issues);
        }

        List<LegacyMessage> localMessages = new ArrayList<>();
        List<LegacyOutbox> outbox = new ArrayList<>();
        if (dmText != null) {
            DmState ds = parseDmLocal(parseObject(DM_FILE, dmText), sid, unmapped, issues);
            localMessages = ds.messages;
            outbox = ds.outbox;
        }

        List<LegacyConversation> conversations =
                buildConversations(group, contacts, localMessages, outbox, sid, sname);
        List<LegacyDuplicate> duplicates = findDuplicates(group, sid, localMessages);

        return new LegacySnapshot(role, group, contacts, conversations, localMessages, outbox,
                issues, unmapped, duplicates, rawSources);
    }

    // ---- 各文件解析 ----

    private static LegacyRole parseRole(JSONObject o, List<LegacyField> aggregate) {
        List<LegacyField> local = new ArrayList<>();
        collectUnknown(o, ROLE_KEYS, "", local);
        appendPrefixed(aggregate, "group_role.", local);
        return new LegacyRole(
                text(o, "role", ""),
                text(o, "name", ""),
                bool(o, "useBridge", true),
                text(o, "onion", ""),
                text(o, "fpr", ""),
                o.toString(),
                local);
    }

    private static LegacyGroup parseGroup(JSONObject o, String key, String hostId, String selfId,
                                          List<LegacyField> aggregate, List<LegacyIssue> issues) {
        List<LegacyField> local = new ArrayList<>();
        collectUnknown(o, HOST_KEYS, "", local);
        appendPrefixed(aggregate, "group_host.", local);
        String name = text(o, "name", "");

        List<LegacyMember> members = new ArrayList<>();
        JSONArray memberArray = arrayOrNull(o, "members", HOST_FILE, "group_host.members", issues);
        if (memberArray != null) {
            Set<String> seenIds = new HashSet<>();
            for (int i = 0; i < memberArray.length(); i++) {
                String path = "group_host.members[" + i + "]";
                JSONObject m = objectAt(memberArray, i, HOST_FILE, path, issues);
                if (m == null) continue;
                List<LegacyField> unknown = new ArrayList<>();
                collectUnknown(m, MEMBER_KEYS, "", unknown);
                appendPrefixed(aggregate, path + ".", unknown);
                String id = text(m, "id", "");
                if (!id.isEmpty() && !seenIds.add(id)) {
                    issues.add(new LegacyIssue(LegacyIssue.DUPLICATE_MEMBER_ID, HOST_FILE,
                            path + " duplicate member id " + id));
                }
                members.add(new LegacyMember(id, text(m, "name", ""), text(m, "onion", ""),
                        text(m, "avatar", ""), m.toString(), unknown));
            }
        }

        IdAllocator historyIds = new IdAllocator();
        List<LegacyMessage> history = new ArrayList<>();
        JSONArray historyArray = arrayOrNull(o, "history", HOST_FILE, "group_host.history", issues);
        if (historyArray != null) {
            for (int i = 0; i < historyArray.length(); i++) {
                String path = "group_host.history[" + i + "]";
                JSONObject h = objectAt(historyArray, i, HOST_FILE, path, issues);
                if (h == null) continue;
                List<LegacyField> unknown = new ArrayList<>();
                collectUnknown(h, HISTORY_KEYS, "", unknown);
                appendPrefixed(aggregate, path + ".", unknown);

                String kind = text(h, "kind", "chat");
                String from = text(h, "from", "");
                String fromId = text(h, "fromId", "");
                String messageText = text(h, "text", "");
                long ts = number(h, "ts", 0L);
                boolean read = bool(h, "read", true);
                String rawId = text(h, "id", "");
                String originalId = rawId.isEmpty() ? null : rawId;

                String direction;
                if ("sys".equals(kind)) {
                    direction = LegacyMessage.DIRECTION_SYS;
                } else if (selfId.isEmpty()) {
                    direction = LegacyMessage.DIRECTION_UNKNOWN;
                } else if (selfId.equals(fromId)) {
                    direction = LegacyMessage.DIRECTION_OUT;
                } else {
                    direction = LegacyMessage.DIRECTION_IN;
                }

                String namespace = key.isEmpty() ? "unknown" : key;
                String baseId;
                if (originalId != null) {
                    baseId = "legacy:group-history:" + namespace + ":id:" + originalId;
                } else {
                    baseId = "legacy:group-history:" + namespace + ":h:" + hashFields(
                            kind, from, fromId, messageText, Long.toString(ts));
                }
                String legacyId = historyIds.allocate(baseId);
                if (originalId != null && !legacyId.equals(baseId)) {
                    issues.add(new LegacyIssue(LegacyIssue.DUPLICATE_MESSAGE_ID, HOST_FILE,
                            path + " duplicate history id " + originalId));
                }
                history.add(new LegacyMessage(legacyId, originalId,
                        LegacyMessage.SOURCE_GROUP_HISTORY, LegacyMessage.CONVERSATION_GROUP,
                        key, key, "", kind, direction, from, fromId, "", messageText, ts,
                        Boolean.valueOf(read), h.toString(), unknown));
            }
        }

        IdAllocator relayIds = new IdAllocator();
        List<LegacyMessage> relayDms = new ArrayList<>();
        JSONArray dmArray = arrayOrNull(o, "dms", HOST_FILE, "group_host.dms", issues);
        if (dmArray != null) {
            for (int i = 0; i < dmArray.length(); i++) {
                String path = "group_host.dms[" + i + "]";
                JSONObject d = objectAt(dmArray, i, HOST_FILE, path, issues);
                if (d == null) continue;
                List<LegacyField> unknown = new ArrayList<>();
                collectUnknown(d, HOST_DM_KEYS, "", unknown);
                appendPrefixed(aggregate, path + ".", unknown);

                String from = text(d, "from", "");
                String fromId = text(d, "fromId", "");
                String toId = text(d, "toId", "");
                String messageText = text(d, "text", "");
                long ts = number(d, "ts", 0L);

                String direction;
                if (selfId.isEmpty()) {
                    direction = LegacyMessage.DIRECTION_UNKNOWN;
                } else if (toId.equals(selfId)) {
                    direction = LegacyMessage.DIRECTION_IN;
                } else if (fromId.equals(selfId)) {
                    direction = LegacyMessage.DIRECTION_OUT;
                } else {
                    direction = LegacyMessage.DIRECTION_RELAY;
                }
                String peerId = "";
                if (LegacyMessage.DIRECTION_IN.equals(direction)) peerId = fromId;
                else if (LegacyMessage.DIRECTION_OUT.equals(direction)) peerId = toId;

                String namespace = key.isEmpty() ? "unknown" : key;
                String baseId = "legacy:group-relay-dm:" + namespace + ":h:" + hashFields(
                        from, fromId, toId, messageText, Long.toString(ts));
                String legacyId = relayIds.allocate(baseId);
                relayDms.add(new LegacyMessage(legacyId, null,
                        LegacyMessage.SOURCE_GROUP_RELAY_DM, LegacyMessage.CONVERSATION_RELAY_DM,
                        "relay:" + pairKey(fromId, toId), key, peerId, LegacyMessage.KIND_DM, direction,
                        from, fromId, toId, messageText, ts, null, d.toString(), unknown));
            }
        }

        return new LegacyGroup(key, hostId, name, members, history, relayDms, o.toString(), local);
    }

    private static List<LegacyContact> parseContacts(JSONObject o, String relationship,
                                                     List<LegacyField> aggregate,
                                                     List<LegacyIssue> issues) {
        List<LegacyField> rootUnknown = new ArrayList<>();
        collectUnknown(o, CONTACTS_ROOT_KEYS, "", rootUnknown);
        appendPrefixed(aggregate, "private_contacts.", rootUnknown);

        List<LegacyContact> contacts = new ArrayList<>();
        JSONArray array = arrayOrNull(o, "contacts", CONTACTS_FILE, "private_contacts.contacts", issues);
        if (array == null) return contacts;
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            String path = "private_contacts.contacts[" + i + "]";
            JSONObject c = objectAt(array, i, CONTACTS_FILE, path, issues);
            if (c == null) continue;
            List<LegacyField> unknown = new ArrayList<>();
            collectUnknown(c, CONTACT_KEYS, "", unknown);
            appendPrefixed(aggregate, path + ".", unknown);
            String id = text(c, "id", "");
            if (id.isEmpty()) {
                issues.add(new LegacyIssue(LegacyIssue.CONTACT_WITHOUT_ID, CONTACTS_FILE,
                        path + " has empty id"));
            } else if (!seenIds.add(id)) {
                issues.add(new LegacyIssue(LegacyIssue.DUPLICATE_CONTACT_ID, CONTACTS_FILE,
                        path + " duplicate contact id " + id));
            }
            contacts.add(new LegacyContact(id, text(c, "name", ""), text(c, "onion", ""),
                    text(c, "avatar", ""), text(c, "i2p", ""), relationship, c.toString(), unknown));
        }
        return contacts;
    }

    private static DmState parseDmLocal(JSONObject o, String selfId,
                                        List<LegacyField> aggregate, List<LegacyIssue> issues) {
        List<LegacyField> rootUnknown = new ArrayList<>();
        collectUnknown(o, DM_ROOT_KEYS, "", rootUnknown);
        appendPrefixed(aggregate, "dm_local.", rootUnknown);

        DmState state = new DmState();
        IdAllocator messageIds = new IdAllocator();
        JSONArray msgArray = arrayOrNull(o, "msgs", DM_FILE, "dm_local.msgs", issues);
        if (msgArray != null) {
            for (int i = 0; i < msgArray.length(); i++) {
                String path = "dm_local.msgs[" + i + "]";
                JSONObject m = objectAt(msgArray, i, DM_FILE, path, issues);
                if (m == null) continue;
                List<LegacyField> unknown = new ArrayList<>();
                collectUnknown(m, DM_MSG_KEYS, "", unknown);
                appendPrefixed(aggregate, path + ".", unknown);

                String peer = text(m, "peer", "");
                String dir = text(m, "dir", "in");
                String from = text(m, "from", "");
                String fromId = text(m, "fromId", "");
                String messageText = text(m, "text", "");
                long ts = number(m, "ts", 0L);
                boolean read = bool(m, "read", true);
                String rawId = text(m, "id", "");
                String originalId = rawId.isEmpty() ? null : rawId;

                String recipientId;
                if (LegacyMessage.DIRECTION_OUT.equals(dir)) recipientId = peer;
                else if (LegacyMessage.DIRECTION_IN.equals(dir)) recipientId = selfId;
                else recipientId = "";

                String namespace = peer.isEmpty() ? "unknown" : peer;
                String baseId;
                if (originalId != null) {
                    baseId = "legacy:local-dm:" + namespace + ":id:" + originalId;
                } else {
                    baseId = "legacy:local-dm:" + namespace + ":h:" + hashFields(
                            peer, dir, from, fromId, messageText, Long.toString(ts));
                }
                String legacyId = messageIds.allocate(baseId);
                if (originalId != null && !legacyId.equals(baseId)) {
                    issues.add(new LegacyIssue(LegacyIssue.DUPLICATE_MESSAGE_ID, DM_FILE,
                            path + " duplicate local dm id " + originalId));
                }
                state.messages.add(new LegacyMessage(legacyId, originalId,
                        LegacyMessage.SOURCE_LOCAL_DM, LegacyMessage.CONVERSATION_DM, peer, "",
                        peer, LegacyMessage.KIND_DM, dir, from, fromId, recipientId,
                        messageText, ts, Boolean.valueOf(read), m.toString(), unknown));
            }
        }

        IdAllocator outboxIds = new IdAllocator();
        JSONArray outboxArray = arrayOrNull(o, "outbox", DM_FILE, "dm_local.outbox", issues);
        if (outboxArray != null) {
            Set<Integer> linkedMessageIndexes = new HashSet<>();
            for (int i = 0; i < outboxArray.length(); i++) {
                String path = "dm_local.outbox[" + i + "]";
                JSONObject b = objectAt(outboxArray, i, DM_FILE, path, issues);
                if (b == null) continue;
                List<LegacyField> unknown = new ArrayList<>();
                collectUnknown(b, OUTBOX_KEYS, "", unknown);
                appendPrefixed(aggregate, path + ".", unknown);

                String peer = text(b, "peer", "");
                String messageText = text(b, "text", "");
                long ts = number(b, "ts", 0L);
                String baseId = "legacy:local-outbox:h:" + hashFields(
                        peer, messageText, Long.toString(ts));
                String legacyId = outboxIds.allocate(baseId);

                String linkedId = null;
                for (int j = 0; j < state.messages.size(); j++) {
                    if (linkedMessageIndexes.contains(j)) continue;
                    LegacyMessage m = state.messages.get(j);
                    if (!LegacyMessage.DIRECTION_OUT.equals(m.direction)) continue;
                    if (!peer.equals(m.peerId) || !messageText.equals(m.text)
                            || ts != m.timestamp) continue;
                    linkedMessageIndexes.add(j);
                    linkedId = m.legacyId;
                    break;
                }
                state.outbox.add(new LegacyOutbox(legacyId, peer, messageText, ts,
                        linkedId, b.toString(), unknown));
            }
        }
        return state;
    }

    // ---- 会话与重复检测 ----

    private static List<LegacyConversation> buildConversations(LegacyGroup group,
                                                               List<LegacyContact> contacts,
                                                               List<LegacyMessage> localMessages,
                                                               List<LegacyOutbox> outbox,
                                                               String selfId, String selfName) {
        List<LegacyConversation> result = new ArrayList<>();
        if (group != null) {
            String title = !group.name.isEmpty() ? group.name
                    : (!group.key.isEmpty() ? group.key : "群聊");
            result.add(new LegacyConversation(group.key, LegacyConversation.TYPE_GROUP, "", title,
                    group.history, Collections.<LegacyOutbox>emptyList()));
        }

        Map<String, String> names = new LinkedHashMap<>();
        if (group != null) {
            for (LegacyMember m : group.members) {
                if (!m.id.isEmpty() && !m.name.isEmpty()) names.put(m.id, m.name);
            }
        }
        for (LegacyContact c : contacts) {
            if (!c.id.isEmpty() && !c.name.isEmpty() && !names.containsKey(c.id)) {
                names.put(c.id, c.name);
            }
        }

        Map<String, List<LegacyMessage>> messagesByPeer = new LinkedHashMap<>();
        for (LegacyMessage m : localMessages) {
            List<LegacyMessage> list = messagesByPeer.get(m.peerId);
            if (list == null) {
                list = new ArrayList<>();
                messagesByPeer.put(m.peerId, list);
            }
            list.add(m);
        }
        Map<String, List<LegacyOutbox>> outboxByPeer = new LinkedHashMap<>();
        for (LegacyOutbox b : outbox) {
            List<LegacyOutbox> list = outboxByPeer.get(b.peerId);
            if (list == null) {
                list = new ArrayList<>();
                outboxByPeer.put(b.peerId, list);
            }
            list.add(b);
        }

        Set<String> peers = new LinkedHashSet<>();
        peers.addAll(messagesByPeer.keySet());
        peers.addAll(outboxByPeer.keySet());
        for (String peer : peers) {
            List<LegacyMessage> msgs = messagesByPeer.get(peer);
            if (msgs == null) msgs = Collections.emptyList();
            List<LegacyOutbox> obs = outboxByPeer.get(peer);
            if (obs == null) obs = Collections.emptyList();
            String title = names.get(peer);
            if (title == null || title.isEmpty()) {
                if (!selfId.isEmpty() && selfId.equals(peer) && !selfName.isEmpty()) {
                    title = selfName;
                } else {
                    title = peer.isEmpty() ? "联系人" : peer;
                }
            }
            result.add(new LegacyConversation(peer, LegacyConversation.TYPE_DM, peer, title,
                    msgs, obs));
        }
        return result;
    }

    /**
     * 群主收到发给自己的中转 DM 时，同一消息会同时出现在 group_host.json dms 和
     * dm_local.json msgs（ts/text/fromId 相同，但 msgs 里是另一个随机 id）。这里只做配对提示。
     */
    private static List<LegacyDuplicate> findDuplicates(LegacyGroup group, String selfId,
                                                        List<LegacyMessage> localMessages) {
        List<LegacyDuplicate> result = new ArrayList<>();
        if (group == null || selfId.isEmpty()) return result;
        Map<String, List<LegacyMessage>> inboundLocal = new LinkedHashMap<>();
        for (LegacyMessage m : localMessages) {
            if (!LegacyMessage.DIRECTION_IN.equals(m.direction)) continue;
            if (!selfId.equals(m.recipientId)) continue;
            String k = duplicateKey(m.authorId, m.recipientId, m.timestamp, m.text);
            List<LegacyMessage> list = inboundLocal.get(k);
            if (list == null) {
                list = new ArrayList<>();
                inboundLocal.put(k, list);
            }
            list.add(m);
        }
        for (LegacyMessage relay : group.relayDms) {
            if (!LegacyMessage.DIRECTION_IN.equals(relay.direction)) continue;
            if (!selfId.equals(relay.recipientId)) continue;
            String k = duplicateKey(relay.authorId, relay.recipientId, relay.timestamp, relay.text);
            List<LegacyMessage> list = inboundLocal.get(k);
            if (list == null || list.isEmpty()) continue;
            LegacyMessage local = list.remove(0);
            result.add(new LegacyDuplicate(relay, local,
                    "host relayed DM to self also exists in dm_local.json with same fromId/text/ts"));
        }
        return result;
    }

    private static String duplicateKey(String fromId, String toId, long ts, String text) {
        return fromId + "\u0000" + toId + "\u0000" + ts + "\u0000" + text;
    }

    // ---- 解析小工具 ----

    private static JSONObject parseObject(String source, String json) throws LegacyImportException {
        try {
            return new JSONObject(json);
        } catch (JSONException e) {
            throw new LegacyImportException(source, "invalid JSON: " + e.getMessage(), e);
        }
    }

    private static String normalizeSource(String source, String json,
                                          Map<String, String> rawSources,
                                          List<LegacyIssue> issues) {
        if (json == null) return null;
        if (json.trim().isEmpty()) {
            issues.add(new LegacyIssue(LegacyIssue.BLANK_SOURCE, source,
                    "source is empty; treated as absent"));
            return null;
        }
        rawSources.put(source, json);
        return json;
    }

    private static String readIfExists(File file) throws IOException {
        if (!file.exists()) return null;
        if (!file.isFile()) throw new IOException("not a regular file: " + file);
        return JsonFileCodec.readText(file);
    }

    private static JSONArray arrayOrNull(JSONObject o, String name, String source, String path,
                                         List<LegacyIssue> issues) {
        if (!o.has(name) || o.isNull(name)) return null;
        Object value = o.opt(name);
        if (value instanceof JSONArray) return (JSONArray) value;
        issues.add(new LegacyIssue(LegacyIssue.UNEXPECTED_TYPE, source, path + " is not an array"));
        return null;
    }

    private static JSONObject objectAt(JSONArray array, int index, String source, String path,
                                       List<LegacyIssue> issues) {
        Object value = array.opt(index);
        if (value instanceof JSONObject) return (JSONObject) value;
        issues.add(new LegacyIssue(LegacyIssue.NON_OBJECT_ENTRY, source,
                path + " is not an object"));
        return null;
    }

    private static void collectUnknown(JSONObject o, Set<String> known, String prefix,
                                       List<LegacyField> out) {
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (known.contains(key)) continue;
            out.add(new LegacyField(prefix + key, LegacySupport.jsonText(o.opt(key))));
        }
    }

    private static void appendPrefixed(List<LegacyField> aggregate, String prefix,
                                       List<LegacyField> fields) {
        for (LegacyField f : fields) {
            aggregate.add(new LegacyField(prefix + f.path, f.jsonValue));
        }
    }

    private static String text(JSONObject o, String key, String fallback) {
        if (!o.has(key) || o.isNull(key)) return fallback;
        Object value = o.opt(key);
        if (value instanceof String) return (String) value;
        return String.valueOf(value);
    }

    private static long number(JSONObject o, String key, long fallback) {
        if (!o.has(key) || o.isNull(key)) return fallback;
        Object value = o.opt(key);
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try {
                return Long.parseLong(((String) value).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean bool(JSONObject o, String key, boolean fallback) {
        if (!o.has(key) || o.isNull(key)) return fallback;
        Object value = o.opt(key);
        if (value instanceof Boolean) return ((Boolean) value).booleanValue();
        if (value instanceof Number) return ((Number) value).doubleValue() != 0.0d;
        if (value instanceof String) return Boolean.parseBoolean((String) value);
        return fallback;
    }

    private static String hashFields(String... fields) {
        StringBuilder sb = new StringBuilder();
        for (String field : fields) {
            String value = field == null ? "" : field;
            sb.append(value.length()).append(':').append(value).append('\n');
        }
        return LegacySupport.sha256Hex(sb.toString());
    }

    private static String pairKey(String a, String b) {
        String x = a == null ? "" : a;
        String y = b == null ? "" : b;
        return x.compareTo(y) <= 0 ? x + "|" + y : y + "|" + x;
    }

    private static String hostIdFromKey(String key) {
        if (key == null || key.isEmpty()) return "";
        return key.startsWith("group:") ? key.substring("group:".length()) : "";
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static Set<String> keys(String... names) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(names)));
    }

    private static final class IdAllocator {
        private final Map<String, Integer> counts = new HashMap<>();

        String allocate(String base) {
            Integer count = counts.get(base);
            if (count == null) {
                counts.put(base, 1);
                return base;
            }
            int next = count + 1;
            counts.put(base, next);
            return base + "#" + next;
        }
    }

    private static final class DmState {
        final List<LegacyMessage> messages = new ArrayList<>();
        final List<LegacyOutbox> outbox = new ArrayList<>();
    }
}
