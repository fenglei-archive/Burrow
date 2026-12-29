package org.securechat.desktop.crypto;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;

/** 身份与预密钥的本地持久化（应用私有目录）。 */
public final class ProfileStore {
    private ProfileStore() {}

    public static Identity loadOrCreateIdentity(File dir) throws Exception {
        dir.mkdirs();
        File f = new File(dir, "identity.json");
        if (f.exists()) {
            JSONObject o = new JSONObject(readText(f));
            return new Identity(
                    Primitives.b64d(o.getString("dh_priv")),
                    Primitives.b64d(o.getString("ed_seed"))
            );
        }
        Identity id = Identity.generate();
        JSONObject o = new JSONObject();
        o.put("dh_priv", Primitives.b64e(id.dhPriv));
        o.put("ed_seed", Primitives.b64e(id.edSeed));
        writeText(f, o.toString());
        return id;
    }

    public static PreKeyStore loadOrCreatePreKeys(File dir, Identity identity) throws Exception {
        dir.mkdirs();
        File f = new File(dir, "prekeys.json");
        PreKeyStore store = new PreKeyStore(identity);
        if (f.exists()) {
            JSONObject o = new JSONObject(readText(f));
            store.restoreSpk(o.getInt("spk_id"), Primitives.b64d(o.getString("spk_priv")));
            store.opks.clear();
            JSONObject opks = o.optJSONObject("opks");
            if (opks != null) {
                Iterator<String> it = opks.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    store.opks.put(Integer.parseInt(key), Primitives.b64d(opks.getString(key)));
                }
            }
        }
        if (store.opks.isEmpty()) {
            for (int i = 0; i < PreKeyStore.OPK_POOL; i++) store.newOpk();
        }
        savePreKeys(dir, store);
        return store;
    }

    public static void savePreKeys(File dir, PreKeyStore store) throws Exception {
        dir.mkdirs();
        JSONObject o = new JSONObject();
        o.put("spk_id", store.spkId);
        o.put("spk_priv", Primitives.b64e(store.spkPriv));
        JSONObject opks = new JSONObject();
        for (Map.Entry<Integer, byte[]> e : store.opks.entrySet()) {
            opks.put(String.valueOf(e.getKey()), Primitives.b64e(e.getValue()));
        }
        o.put("opks", opks);
        writeText(new File(dir, "prekeys.json"), o.toString());
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    private static void writeText(File f, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }
}
