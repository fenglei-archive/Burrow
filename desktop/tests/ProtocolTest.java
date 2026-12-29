package org.securechat.desktop.crypto;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** 桌面 JVM 测试：Python 测试向量 + Java 自会话测试。 */
public class ProtocolTest {
    static int checks = 0;
    static final HexFormat HEX = HexFormat.of();

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    static byte[] hex(String s) { return HEX.parseHex(s); }

    static JSONObject load(String path) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        JSONObject v = load(args[0]);

        JSONObject x = v.getJSONObject("x25519");
        byte[] privA = hex(x.getString("privA"));
        byte[] pubA = hex(x.getString("pubA"));
        byte[] privB = hex(x.getString("privB"));
        byte[] pubB = hex(x.getString("pubB"));
        check(Arrays.equals(Primitives.x25519Public(privA), pubA), "x25519 pubA");
        check(Arrays.equals(Primitives.x25519Public(privB), pubB), "x25519 pubB");
        check(Arrays.equals(Primitives.x25519Dh(privA, pubB), hex(x.getString("shared"))), "x25519 shared");

        JSONObject e = v.getJSONObject("ed25519");
        byte[] seed = hex(e.getString("seed"));
        byte[] ep = Primitives.ed25519Public(seed);
        check(Arrays.equals(ep, hex(e.getString("pub"))), "ed25519 pub");
        byte[] emsg = hex(e.getString("msg"));
        byte[] esig = Primitives.ed25519Sign(seed, emsg);
        check(Arrays.equals(esig, hex(e.getString("sig"))), "ed25519 sign");
        check(Primitives.ed25519Verify(ep, emsg, esig), "ed25519 verify");
        check(!Primitives.ed25519Verify(ep, "other".getBytes(StandardCharsets.UTF_8), esig), "ed25519 verify negative");

        JSONObject k = v.getJSONObject("hkdf");
        byte[] hk = Primitives.hkdfSha256(
                hex(k.getString("ikm")), hex(k.getString("salt")),
                hex(k.getString("info")), k.getInt("len"));
        check(Arrays.equals(hk, hex(k.getString("out"))), "hkdf");

        JSONObject a = v.getJSONObject("aead");
        byte[] key = hex(a.getString("key"));
        byte[] nonce = hex(a.getString("nonce"));
        byte[] pt = hex(a.getString("pt"));
        byte[] ad = hex(a.getString("ad"));
        byte[] act = Primitives.aeadEncrypt(key, nonce, pt, ad);
        check(Arrays.equals(act, hex(a.getString("ct"))), "aead encrypt");
        check(Arrays.equals(Primitives.aeadDecrypt(key, nonce, act, ad), pt), "aead decrypt");
        boolean tamperRejected = false;
        try {
            Primitives.aeadDecrypt(key, nonce, act, "bad".getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException ok) {
            tamperRejected = true;
        }
        check(tamperRejected, "aead tamper rejected");

        JSONObject m = v.getJSONObject("msgkey");
        byte[][] kn = Primitives.deriveMessageKey(hex(m.getString("mk")));
        check(Arrays.equals(kn[0], hex(m.getString("key"))), "msgkey key");
        check(Arrays.equals(kn[1], hex(m.getString("nonce"))), "msgkey nonce");

        JSONObject p = v.getJSONObject("pad");
        byte[] pin = hex(p.getString("input"));
        byte[] ppadded = hex(p.getString("padded"));
        check(Arrays.equals(Primitives.pad(pin), ppadded), "pad");
        check(Arrays.equals(Primitives.unpad(ppadded), pin), "unpad");

        JSONObject ha = v.getJSONObject("header_ad");
        JSONObject header = ha.getJSONObject("header");
        String canon = "{\"dh\":\"" + header.getString("dh") + "\",\"n\":"
                + header.getInt("n") + ",\"pn\":" + header.getInt("pn") + "}";
        byte[] got = Primitives.concat(
                canon.getBytes(StandardCharsets.UTF_8), new byte[]{'|'}, hex(ha.getString("ad")));
        check(Arrays.equals(got, hex(ha.getString("out"))), "header ad");

        JSONObject sf = v.getJSONObject("safety");
        String sn = sf.getString("number");
        check(Primitives.safetyNumber(hex(sf.getString("edA")), hex(sf.getString("edB"))).equals(sn), "safety");
        check(Primitives.safetyNumber(hex(sf.getString("edB")), hex(sf.getString("edA"))).equals(sn), "safety order");
        JSONObject f1 = v.getJSONObject("fingerprint");
        check(Primitives.fingerprint(hex(f1.getString("ed"))).equals(f1.getString("fpr")), "fpr A");
        JSONObject f2 = v.getJSONObject("fingerprintB");
        check(Primitives.fingerprint(hex(f2.getString("ed"))).equals(f2.getString("fpr")), "fpr B");

        sessionTests();
        System.out.println("JAVA PROTOCOL TESTS OK: " + checks);
    }

    static class Pair {
        Session a, b;
    }

    static Pair makePair() throws Exception {
        Identity alice = Identity.generate();
        Identity bob = Identity.generate();
        PreKeyStore store = new PreKeyStore(bob);
        Session.InitResult ir = Session.buildInit(alice, store.bundle(), new byte[0]);
        Session.AcceptResult ar = Session.acceptInit(store, ir.initMessage);
        check(ar.firstPlaintext.length == 0, "empty first plaintext");
        check(ir.session.safetyNumber.equals(ar.session.safetyNumber), "safety number equal");
        Pair pair = new Pair();
        pair.a = ir.session;
        pair.b = ar.session;
        return pair;
    }

    static void sessionTests() throws Exception {
        Pair p = makePair();
        for (int i = 0; i < 20; i++) {
            String ping = "ping " + i;
            String pong = "pong " + i;
            check(p.b.decryptText(p.a.encryptText(ping)).equals(ping), "bidi a->b " + i);
            check(p.a.decryptText(p.b.encryptText(pong)).equals(pong), "bidi b->a " + i);
        }

        p = makePair();
        List<JSONObject> envs = new ArrayList<>();
        for (int i = 0; i < 5; i++) envs.add(p.a.encryptText("m" + i));
        for (int i = 4; i >= 0; i--) check(p.b.decryptText(envs.get(i)).equals("m" + i), "ooo b " + i);
        envs.clear();
        for (int i = 0; i < 4; i++) envs.add(p.b.encryptText("r" + i));
        int[] order = {2, 0, 3, 1};
        for (int i : order) check(p.a.decryptText(envs.get(i)).equals("r" + i), "ooo a " + i);

        p = makePair();
        JSONObject once = p.a.encryptText("once");
        check(p.b.decryptText(once).equals("once"), "once");
        boolean dupRejected = false;
        try {
            p.b.decryptText(once);
        } catch (DuplicateMessageException ex) {
            dupRejected = true;
        }
        check(dupRejected, "duplicate rejected");

        JSONObject badEnv = p.a.encryptText("secret");
        JSONObject dr = badEnv.getJSONObject("dr");
        String ct = dr.getString("ct");
        dr.put("ct", (ct.charAt(0) == 'A' ? 'B' : 'A') + ct.substring(1));
        boolean rejected = false;
        try {
            p.b.decryptText(badEnv);
        } catch (Exception ex) {
            rejected = true;
        }
        check(rejected, "tamper rejected");
        JSONObject goodEnv = p.a.encryptText("after tamper");
        check(p.b.decryptText(goodEnv).equals("after tamper"), "state restored after tamper");

        JSONObject env4 = p.a.encryptText("x");
        int ctLen = Base64.getDecoder().decode(env4.getJSONObject("dr").getString("ct")).length;
        check((ctLen - 16) % 256 == 0, "padded ciphertext length");

        File dir = Files.createTempDirectory("sc-profile").toFile();
        Identity id1 = ProfileStore.loadOrCreateIdentity(dir);
        Identity id2 = ProfileStore.loadOrCreateIdentity(dir);
        check(Arrays.equals(id1.edPub, id2.edPub) && Arrays.equals(id1.dhPriv, id2.dhPriv), "identity persisted");
        PreKeyStore st = ProfileStore.loadOrCreatePreKeys(dir, id1);
        int n0 = st.opks.size();
        Identity carol = Identity.generate();
        Session.InitResult ir = Session.buildInit(carol, st.bundle(), "hi".getBytes(StandardCharsets.UTF_8));
        Session.AcceptResult ar = Session.acceptInit(st, ir.initMessage);
        check(Arrays.equals(ar.firstPlaintext, "hi".getBytes(StandardCharsets.UTF_8)), "persisted handshake");
        ProfileStore.savePreKeys(dir, st);
        PreKeyStore st2 = ProfileStore.loadOrCreatePreKeys(dir, id1);
        check(st2.opks.size() == n0 - 1, "opk consumption persisted");
    }
}
