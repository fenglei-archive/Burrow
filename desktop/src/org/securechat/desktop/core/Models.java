package org.securechat.desktop.core;

import java.util.ArrayList;
import java.util.List;

/** Plain data objects shared by the core and the Swing UI. */
public final class Models {
    private Models() {}

    public static final String GROUP_KEY = "group";

    public static class Message {
        public String id = "";
        public String peer = "";
        public String dir = "in";        // in / out / sys
        public String from = "";
        public String fromId = "";
        public String text = "";
        public long ts = System.currentTimeMillis();
        public boolean read = true;
        public boolean pending = false;  // direct messages waiting for dm-ack

        public Message copy() {
            Message m = new Message();
            m.id = id; m.peer = peer; m.dir = dir; m.from = from; m.fromId = fromId;
            m.text = text; m.ts = ts; m.read = read; m.pending = pending;
            return m;
        }
    }

    public static class Contact {
        public String id = "";       // identity fingerprint
        public String name = "";
        public String onion = "";
        public String i2p = "";
        public int unread;

        public Contact copy() {
            Contact c = new Contact();
            c.id = id; c.name = name; c.onion = onion; c.i2p = i2p; c.unread = unread;
            return c;
        }
    }

    public static class GroupMember {
        public String id = "";
        public String name = "";
        public String onion = "";
        public String i2p = "";

        public GroupMember copy() {
            GroupMember m = new GroupMember();
            m.id = id; m.name = name; m.onion = onion; m.i2p = i2p;
            return m;
        }
    }

    /** Row in the conversation list. */
    public static class Conversation {
        public String key;          // "group" or "dm:<fpr>"
        public boolean group;
        public String peerId = "";
        public String name = "";
        public String preview = "";
        public long lastTime;
        public int unread;
        public String subtitle = "";
    }

    public static class Settings {
        public String nickname = "桌面用户";
        public String torExecutable = "";
        public String theme = "light";       // light / dark
        public String updateUrl = "https://github.com/fenglei-archive/Burrow/releases/latest";
        public String extraTorrc = "";
        public boolean i2pEnabled = true;
        public String i2pExecutable = "";
        public String i2pSamHost = "127.0.0.1";
        public int i2pSamPort = 17656;
        public boolean closeToTray = true;
        public boolean autoStartNode = true;
    }

    public static class OutboxEntry {
        public String peer = "";
        public String text = "";
        public long ts;
        public String id = "";
    }

    /** Mutable group data owned by BurrowCore. */
    public static class GroupState {
        public String role = "";            // "" / "join" / "host"
        public String hostOnion = "";
        public String hostI2p = "";
        public String hostFpr = "";
        public String myGroupName = "";
        public String hostName = "";
        public final List<GroupMember> members = new ArrayList<>();
        public final List<Message> messages = new ArrayList<>();
        public int unread;
    }
}
