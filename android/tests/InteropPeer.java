package org.securechat.mobile.crypto;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Java 作为发起方，通过文件与 Python 端完成一次真实握手与双向收发。 */
public class InteropPeer {
    static JSONObject read(File f) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
    }

    static void write(File f, String s) throws Exception {
        Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
    }

    static void waitFor(File f, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (!f.exists()) {
            if (System.currentTimeMillis() > end) {
                throw new RuntimeException("timeout waiting for " + f);
            }
            Thread.sleep(50);
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        JSONObject bundle = read(new File(dir, "bundle.json"));
        byte[] dh = new byte[32];
        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) {
            dh[i] = (byte) i;
            seed[i] = (byte) (32 + i);
        }
        Identity alice = new Identity(dh, seed);
        Session.InitResult ir = Session.buildInit(
                alice, bundle, "hello from java".getBytes(StandardCharsets.UTF_8));
        write(new File(dir, "init.json"), ir.initMessage.toString());
        write(new File(dir, "safety_java.txt"), ir.session.safetyNumber);

        File reply = new File(dir, "reply.json");
        waitFor(reply, 30000);
        String decrypted = ir.session.decryptText(read(reply));
        write(new File(dir, "decrypted_reply.txt"), decrypted);
        write(new File(dir, "msg2.json"),
                ir.session.encryptText("second from java").toString());

        File fin = new File(dir, "final.json");
        waitFor(fin, 30000);
        write(new File(dir, "final_plain.txt"), ir.session.decryptText(read(fin)));
        System.out.println("JAVA INTEROP DONE");
    }
}
