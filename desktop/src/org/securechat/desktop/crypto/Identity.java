package org.securechat.desktop.crypto;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

public class Identity {
    public static final byte[] CTX_ID = "SC-ID-v1".getBytes(StandardCharsets.UTF_8);
    public static final byte[] CTX_SPK = "SC-SPK-v1".getBytes(StandardCharsets.UTF_8);
    public static final byte[] CTX_BUNDLE = "SC-BUNDLE-v1".getBytes(StandardCharsets.UTF_8);

    public final byte[] dhPriv;
    public final byte[] dhPub;
    public final byte[] edSeed;
    public final byte[] edPub;

    public Identity(byte[] dhPriv, byte[] edSeed) {
        if (dhPriv == null || edSeed == null || dhPriv.length != 32 || edSeed.length != 32) {
            throw new IllegalArgumentException("bad identity key length");
        }
        this.dhPriv = dhPriv;
        this.dhPub = Primitives.x25519Public(dhPriv);
        this.edSeed = edSeed;
        this.edPub = Primitives.ed25519Public(edSeed);
    }

    public static Identity generate() {
        return new Identity(Primitives.randomBytes(32), Primitives.randomBytes(32));
    }

    public JSONObject publicJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("dh", Primitives.b64e(dhPub));
        o.put("ed", Primitives.b64e(edPub));
        o.put("id_sig", Primitives.b64e(
                Primitives.ed25519Sign(edSeed, Primitives.concat(CTX_ID, dhPub))
        ));
        return o;
    }

    public String fingerprint() {
        return Primitives.fingerprint(edPub);
    }

    /** 校验身份公钥对象，返回 {dhPub, edPub}。 */
    public static byte[][] parsePublic(JSONObject pub) throws ProtocolException {
        try {
            byte[] dh = Primitives.b64d(pub.getString("dh"));
            byte[] ed = Primitives.b64d(pub.getString("ed"));
            byte[] sig = Primitives.b64d(pub.getString("id_sig"));
            if (dh.length != 32 || ed.length != 32) {
                throw new ProtocolException("bad identity key length");
            }
            if (!Primitives.ed25519Verify(ed, Primitives.concat(CTX_ID, dh), sig)) {
                throw new ProtocolException("identity self-signature invalid");
            }
            return new byte[][]{dh, ed};
        } catch (ProtocolException e) {
            throw e;
        } catch (Exception e) {
            throw new ProtocolException("bad identity object", e);
        }
    }
}
