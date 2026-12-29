package org.securechat.desktop.crypto;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;

/** Signal 风格 Double Ratchet，与 Python 实现逐字节互通。 */
public class DoubleRatchet {
    public static final int MAX_SKIP = 50;
    public static final int MAX_SKIPPED_KEYS = 500;

    private byte[] ad;
    private byte[] rk;
    private byte[] dhsPriv;
    private byte[] dhsPub;
    private byte[] dhr;
    private byte[] cks;
    private byte[] ckr;
    private int ns;
    private int nr;
    private int pn;
    private LinkedHashMap<String, byte[]> skipped = new LinkedHashMap<>();

    private DoubleRatchet() {}

    public static DoubleRatchet initiator(byte[] sk, byte[] remoteDhPub, byte[] ad) {
        DoubleRatchet r = new DoubleRatchet();
        r.ad = ad;
        r.rk = sk;
        r.dhsPriv = Primitives.randomBytes(32);
        r.dhsPub = Primitives.x25519Public(r.dhsPriv);
        r.dhr = remoteDhPub;
        byte[][] root = kdfRoot(r.rk, Primitives.x25519Dh(r.dhsPriv, r.dhr));
        r.rk = root[0];
        r.cks = root[1];
        return r;
    }

    public static DoubleRatchet responder(byte[] sk, byte[] ownDhsPriv, byte[] ad) {
        DoubleRatchet r = new DoubleRatchet();
        r.ad = ad;
        r.rk = sk;
        r.dhsPriv = ownDhsPriv;
        r.dhsPub = Primitives.x25519Public(ownDhsPriv);
        return r;
    }

    private static byte[][] kdfRoot(byte[] rk, byte[] dhOut) {
        byte[] out = Primitives.hkdfSha256(
                dhOut, rk, "SC-DR-RK-v1".getBytes(StandardCharsets.UTF_8), 64
        );
        return new byte[][]{
                Arrays.copyOfRange(out, 0, 32),
                Arrays.copyOfRange(out, 32, 64)
        };
    }

    private static byte[][] kdfChain(byte[] ck) {
        byte[] mk = Primitives.hmacSha256(ck, new byte[]{1});
        byte[] next = Primitives.hmacSha256(ck, new byte[]{2});
        return new byte[][]{next, mk};
    }

    private byte[] headerAd(JSONObject header) throws Exception {
        String dh = header.getString("dh");
        int n = header.getInt("n");
        int pnVal = header.getInt("pn");
        String canon = "{\"dh\":\"" + dh + "\",\"n\":" + n + ",\"pn\":" + pnVal + "}";
        return Primitives.concat(canon.getBytes(StandardCharsets.UTF_8), new byte[]{'|'}, ad);
    }

    public JSONObject encrypt(byte[] plaintext) throws Exception {
        if (cks == null) throw new IllegalStateException("sending chain is not initialized yet");
        byte[][] kc = kdfChain(cks);
        byte[] nextCk = kc[0];
        byte[] mk = kc[1];
        JSONObject header = new JSONObject();
        header.put("dh", Primitives.b64e(dhsPub));
        header.put("pn", pn);
        header.put("n", ns);
        byte[][] keyNonce = Primitives.deriveMessageKey(mk);
        byte[] ct = Primitives.aeadEncrypt(
                keyNonce[0], keyNonce[1], Primitives.pad(plaintext), headerAd(header)
        );
        cks = nextCk;
        ns++;
        JSONObject env = new JSONObject();
        env.put("header", header);
        env.put("ct", Primitives.b64e(ct));
        return env;
    }

    public byte[] decrypt(JSONObject envelope) throws Exception {
        byte[] oldRk = rk;
        byte[] oldDhsPriv = dhsPriv;
        byte[] oldDhsPub = dhsPub;
        byte[] oldDhr = dhr;
        byte[] oldCks = cks;
        byte[] oldCkr = ckr;
        int oldNs = ns;
        int oldNr = nr;
        int oldPn = pn;
        LinkedHashMap<String, byte[]> oldSkipped = new LinkedHashMap<>(skipped);
        try {
            JSONObject header = envelope.getJSONObject("header");
            byte[] ciphertext = Primitives.b64d(envelope.getString("ct"));
            String dhB64 = header.getString("dh");
            int n = header.getInt("n");
            int msgPn = header.getInt("pn");
            if (n < 0 || msgPn < 0) throw new ProtocolException("negative counter");
            byte[] newDhr = Primitives.b64d(dhB64);
            if (newDhr.length != 32) throw new ProtocolException("bad ratchet key length");

            String keyId = dhB64 + "|" + n;
            if (skipped.containsKey(keyId)) {
                byte[] mk = skipped.remove(keyId);
                return open(mk, header, ciphertext);
            }
            if (!Arrays.equals(newDhr, dhr)) {
                skipMessageKeys(msgPn);
                dhRatchet(newDhr);
            }
            skipMessageKeys(n);
            if (n != nr) throw new DuplicateMessageException("message key already used");
            if (ckr == null) throw new ProtocolException("receiving chain is not initialized");
            byte[][] kc = kdfChain(ckr);
            ckr = kc[0];
            byte[] mk = kc[1];
            nr++;
            return open(mk, header, ciphertext);
        } catch (Exception e) {
            rk = oldRk;
            dhsPriv = oldDhsPriv;
            dhsPub = oldDhsPub;
            dhr = oldDhr;
            cks = oldCks;
            ckr = oldCkr;
            ns = oldNs;
            nr = oldNr;
            pn = oldPn;
            skipped = oldSkipped;
            throw e;
        }
    }

    private byte[] open(byte[] mk, JSONObject header, byte[] ciphertext) throws Exception {
        byte[][] keyNonce = Primitives.deriveMessageKey(mk);
        return Primitives.unpad(Primitives.aeadDecrypt(
                keyNonce[0], keyNonce[1], ciphertext, headerAd(header)
        ));
    }

    private void skipMessageKeys(int until) throws Exception {
        if (until <= nr) return;
        if (until - nr > MAX_SKIP) throw new ProtocolException("too many skipped messages");
        if (ckr == null) throw new ProtocolException("no receiving chain to skip in");
        while (nr < until) {
            byte[][] kc = kdfChain(ckr);
            ckr = kc[0];
            byte[] mk = kc[1];
            skipped.put(Primitives.b64e(dhr) + "|" + nr, mk);
            nr++;
            if (skipped.size() > MAX_SKIPPED_KEYS) {
                throw new ProtocolException("skipped-key store full");
            }
        }
    }

    private void dhRatchet(byte[] newDhr) {
        pn = ns;
        ns = 0;
        nr = 0;
        dhr = newDhr;
        byte[][] root = kdfRoot(rk, Primitives.x25519Dh(dhsPriv, dhr));
        rk = root[0];
        ckr = root[1];
        dhsPriv = Primitives.randomBytes(32);
        dhsPub = Primitives.x25519Public(dhsPriv);
        root = kdfRoot(rk, Primitives.x25519Dh(dhsPriv, dhr));
        rk = root[0];
        cks = root[1];
    }
}
