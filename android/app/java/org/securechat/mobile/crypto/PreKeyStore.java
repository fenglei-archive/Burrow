package org.securechat.mobile.crypto;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

public class PreKeyStore {
    public static final int OPK_POOL = 8;
    private static final long OPK_RESERVATION_MS = 120000L;

    public final Identity identity;
    public int spkId;
    public byte[] spkPriv;
    public byte[] spkPub;
    public byte[] spkSig;
    public final LinkedHashMap<Integer, byte[]> opks = new LinkedHashMap<>();
    /** 已经放进 bundle 但握手尚未完成的 OPK，短时间不再重复发给其他连接。 */
    private final LinkedHashMap<Integer, Long> reservedOpks = new LinkedHashMap<>();

    public static class ParsedBundle {
        public byte[] ikDh;
        public byte[] ikEd;
        public byte[] spkPub;
        public byte[] opkPub;
        public int spkId;
        public Integer opkId;
    }

    public PreKeyStore(Identity identity) {
        this.identity = identity;
        this.spkId = newId();
        this.spkPriv = Primitives.randomBytes(32);
        restoreSpk(this.spkId, this.spkPriv);
        for (int i = 0; i < OPK_POOL; i++) newOpk();
    }

    private static int newId() {
        return Primitives.RNG.nextInt() & 0x7FFFFFFF;
    }

    public int newOpk() {
        int id;
        do {
            id = newId();
        } while (opks.containsKey(id));
        opks.put(id, Primitives.randomBytes(32));
        return id;
    }

    public void restoreSpk(int spkId, byte[] spkPriv) {
        this.spkId = spkId;
        this.spkPriv = spkPriv;
        this.spkPub = Primitives.x25519Public(spkPriv);
        this.spkSig = Primitives.ed25519Sign(
                identity.edSeed,
                Primitives.concat(Identity.CTX_SPK, Primitives.u32(spkId), this.spkPub)
        );
    }

    private static byte[] bundleBytes(byte[] ikDh, byte[] ikEd, int spkId,
                                      byte[] spkPub, Integer opkId, byte[] opkPub) {
        return Primitives.concat(
                Identity.CTX_BUNDLE, ikEd, ikDh,
                Primitives.u32(spkId), spkPub,
                Primitives.u32(opkId == null ? 0xFFFFFFFF : opkId),
                opkId == null ? null : opkPub
        );
    }

    public synchronized JSONObject bundle() throws Exception {
        if (opks.isEmpty()) newOpk();
        long now = System.currentTimeMillis();
        reservedOpks.entrySet().removeIf(e -> e.getValue() < now);
        Map.Entry<Integer, byte[]> first = null;
        for (Map.Entry<Integer, byte[]> e : opks.entrySet()) {
            if (!reservedOpks.containsKey(e.getKey())) {
                first = e;
                break;
            }
        }
        if (first == null) {
            newOpk();
            Integer newest = null;
            for (Integer id : opks.keySet()) {
                if (!reservedOpks.containsKey(id)) newest = id;
            }
            if (newest != null) first = new java.util.AbstractMap.SimpleImmutableEntry<>(newest, opks.get(newest));
        }
        if (first == null) throw new Exception("OPK pool exhausted");
        reservedOpks.put(first.getKey(), now + OPK_RESERVATION_MS);
        int opkId = first.getKey();
        byte[] opkPub = Primitives.x25519Public(first.getValue());

        JSONObject b = new JSONObject();
        b.put("identity", identity.publicJson());
        JSONObject spk = new JSONObject();
        spk.put("id", spkId);
        spk.put("pub", Primitives.b64e(spkPub));
        spk.put("sig", Primitives.b64e(spkSig));
        b.put("spk", spk);
        JSONObject opk = new JSONObject();
        opk.put("id", opkId);
        opk.put("pub", Primitives.b64e(opkPub));
        b.put("opk", opk);
        byte[] data = bundleBytes(identity.dhPub, identity.edPub, spkId, spkPub, opkId, opkPub);
        b.put("sig", Primitives.b64e(Primitives.ed25519Sign(identity.edSeed, data)));
        return b;
    }

    /** 握手使用某个 bundle 时，跳过已被其他并发握手预留的 OPK。 */
    public synchronized byte[] opkForAccept(int opkId) {
        long now = System.currentTimeMillis();
        reservedOpks.entrySet().removeIf(e -> e.getValue() < now);
        return opks.get(opkId);
    }

    public synchronized void consumeOpk(int opkId) {
        opks.remove(opkId);
        reservedOpks.remove(opkId);
    }

    public static ParsedBundle verifyBundle(JSONObject b) throws ProtocolException {
        try {
            byte[][] ik = Identity.parsePublic(b.getJSONObject("identity"));
            JSONObject spk = b.getJSONObject("spk");
            int spkId = spk.getInt("id");
            byte[] spkPub = Primitives.b64d(spk.getString("pub"));
            byte[] spkSig = Primitives.b64d(spk.getString("sig"));
            if (spkPub.length != 32) throw new ProtocolException("bad SPK length");
            if (!Primitives.ed25519Verify(
                    ik[1],
                    Primitives.concat(Identity.CTX_SPK, Primitives.u32(spkId), spkPub),
                    spkSig)) {
                throw new ProtocolException("SPK signature invalid");
            }
            Integer opkId = null;
            byte[] opkPub = null;
            JSONObject opk = b.optJSONObject("opk");
            if (opk != null) {
                opkId = opk.getInt("id");
                opkPub = Primitives.b64d(opk.getString("pub"));
                if (opkPub.length != 32) throw new ProtocolException("bad OPK length");
            }
            byte[] data = bundleBytes(ik[0], ik[1], spkId, spkPub, opkId, opkPub);
            if (!Primitives.ed25519Verify(ik[1], data, Primitives.b64d(b.getString("sig")))) {
                throw new ProtocolException("bundle signature invalid");
            }
            ParsedBundle p = new ParsedBundle();
            p.ikDh = ik[0];
            p.ikEd = ik[1];
            p.spkId = spkId;
            p.spkPub = spkPub;
            p.opkId = opkId;
            p.opkPub = opkPub;
            return p;
        } catch (ProtocolException e) {
            throw e;
        } catch (Exception e) {
            throw new ProtocolException("bad bundle", e);
        }
    }
}
