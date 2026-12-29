package org.securechat.mobile.crypto;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** X3DH 握手 + 会话封装，与 Python 实现互通。 */
public class Session {
    private static final byte[] CTX_X3DH = "SC-X3DH-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CTX_AD = "SC-AD-v1".getBytes(StandardCharsets.UTF_8);

    public final DoubleRatchet ratchet;
    public final String safetyNumber;

    public Session(DoubleRatchet ratchet, String safetyNumber) {
        this.ratchet = ratchet;
        this.safetyNumber = safetyNumber;
    }

    public JSONObject encryptText(String text) throws Exception {
        JSONObject m = new JSONObject();
        m.put("type", "msg");
        m.put("dr", ratchet.encrypt(text.getBytes(StandardCharsets.UTF_8)));
        return m;
    }

    public String decryptText(JSONObject msg) throws Exception {
        if (msg == null || !"msg".equals(msg.optString("type"))) {
            throw new ProtocolException("not a message envelope");
        }
        return new String(
                ratchet.decrypt(msg.getJSONObject("dr")), StandardCharsets.UTF_8
        );
    }

    public static class InitResult {
        public Session session;
        public JSONObject initMessage;
    }

    public static class AcceptResult {
        public Session session;
        public byte[] firstPlaintext;
    }

    public static InitResult buildInit(Identity identity, JSONObject bundle, byte[] firstPlaintext)
            throws Exception {
        PreKeyStore.ParsedBundle parsed = PreKeyStore.verifyBundle(bundle);
        byte[] ekPriv = Primitives.randomBytes(32);
        byte[] ekPub = Primitives.x25519Public(ekPriv);
        byte[] dh1 = Primitives.x25519Dh(identity.dhPriv, parsed.spkPub);
        byte[] dh2 = Primitives.x25519Dh(ekPriv, parsed.ikDh);
        byte[] dh3 = Primitives.x25519Dh(ekPriv, parsed.spkPub);
        byte[] dh4 = parsed.opkPub == null ? null : Primitives.x25519Dh(ekPriv, parsed.opkPub);
        byte[] sk = deriveSk(dh1, dh2, dh3, dh4);
        byte[] ad = Primitives.concat(CTX_AD, identity.edPub, parsed.ikEd);
        DoubleRatchet ratchet = DoubleRatchet.initiator(sk, parsed.spkPub, ad);

        JSONObject msg = new JSONObject();
        msg.put("type", "init");
        msg.put("identity", identity.publicJson());
        msg.put("spk_id", parsed.spkId);
        msg.put("opk_id", parsed.opkId == null ? JSONObject.NULL : parsed.opkId);
        msg.put("ek", Primitives.b64e(ekPub));
        msg.put("dr", ratchet.encrypt(firstPlaintext));

        InitResult result = new InitResult();
        result.session = new Session(
                ratchet, Primitives.safetyNumber(identity.edPub, parsed.ikEd)
        );
        result.initMessage = msg;
        return result;
    }

    public static AcceptResult acceptInit(PreKeyStore store, JSONObject initMsg) throws Exception {
        if (initMsg == null || !"init".equals(initMsg.optString("type"))) {
            throw new ProtocolException("not an init message");
        }
        byte[][] ikA = Identity.parsePublic(initMsg.getJSONObject("identity"));
        int spkId = initMsg.getInt("spk_id");
        if (spkId != store.spkId) throw new ProtocolException("unknown signed prekey id");
        byte[] ekPub = Primitives.b64d(initMsg.getString("ek"));
        if (ekPub.length != 32) throw new ProtocolException("bad ephemeral key length");
        Integer opkId = initMsg.isNull("opk_id") ? null : initMsg.getInt("opk_id");
        byte[] opkPriv = null;
        if (opkId != null) {
            opkPriv = store.opkForAccept(opkId);
            if (opkPriv == null) throw new ProtocolException("unknown one-time prekey id");
        }
        byte[] dh1 = Primitives.x25519Dh(store.spkPriv, ikA[0]);
        byte[] dh2 = Primitives.x25519Dh(store.identity.dhPriv, ekPub);
        byte[] dh3 = Primitives.x25519Dh(store.spkPriv, ekPub);
        byte[] dh4 = opkPriv == null ? null : Primitives.x25519Dh(opkPriv, ekPub);
        byte[] sk = deriveSk(dh1, dh2, dh3, dh4);
        byte[] ad = Primitives.concat(CTX_AD, ikA[1], store.identity.edPub);
        DoubleRatchet ratchet = DoubleRatchet.responder(sk, store.spkPriv, ad);
        byte[] first;
        try {
            first = ratchet.decrypt(initMsg.getJSONObject("dr"));
        } catch (Exception e) {
            throw new ProtocolException("cannot decrypt first message", e);
        }
        if (opkId != null) store.consumeOpk(opkId);
        AcceptResult result = new AcceptResult();
        result.session = new Session(
                ratchet, Primitives.safetyNumber(ikA[1], store.identity.edPub)
        );
        result.firstPlaintext = first;
        return result;
    }

    private static byte[] deriveSk(byte[] dh1, byte[] dh2, byte[] dh3, byte[] dh4) {
        ByteArrayOutputStream ikm = new ByteArrayOutputStream();
        ikm.write(dh1, 0, dh1.length);
        ikm.write(dh2, 0, dh2.length);
        ikm.write(dh3, 0, dh3.length);
        if (dh4 != null) ikm.write(dh4, 0, dh4.length);
        return Primitives.hkdfSha256(ikm.toByteArray(), new byte[32], CTX_X3DH, 32);
    }
}
