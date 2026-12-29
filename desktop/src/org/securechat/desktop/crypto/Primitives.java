package org.securechat.desktop.crypto;

import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.math.ec.rfc7748.X25519;
import org.bouncycastle.math.ec.rfc8032.Ed25519;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/** 与 Python 原型逐字节兼容的密码学原语（BouncyCastle 轻量级 API）。 */
public final class Primitives {
    public static final SecureRandom RNG = new SecureRandom();
    public static final int PAD_BLOCK = 256;
    public static final int MAX_PLAINTEXT = 0xFFFF;
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

    private Primitives() {}

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    public static String b64e(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    public static byte[] b64d(String s) {
        return Base64.getDecoder().decode(s);
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            if (p != null) out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    public static byte[] u32(int n) {
        return new byte[]{
                (byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n
        };
    }

    public static byte[] x25519Public(byte[] priv) {
        byte[] pub = new byte[32];
        X25519.generatePublicKey(priv, 0, pub, 0);
        return pub;
    }

    public static byte[] x25519Dh(byte[] priv, byte[] pub) {
        if (pub == null || pub.length != 32) {
            throw new IllegalArgumentException("bad X25519 public key length");
        }
        byte[] out = new byte[32];
        if (!X25519.calculateAgreement(priv, 0, pub, 0, out, 0)) {
            throw new IllegalArgumentException("X25519 agreement failed");
        }
        return out;
    }

    public static byte[] ed25519Public(byte[] seed) {
        byte[] pub = new byte[32];
        Ed25519.generatePublicKey(seed, 0, pub, 0);
        return pub;
    }

    public static byte[] ed25519Sign(byte[] seed, byte[] msg) {
        byte[] sig = new byte[64];
        Ed25519.sign(seed, 0, msg, 0, msg.length, sig, 0);
        return sig;
    }

    public static boolean ed25519Verify(byte[] pub, byte[] msg, byte[] sig) {
        if (pub == null || sig == null || pub.length != 32 || sig.length != 64) return false;
        try {
            return Ed25519.verify(sig, 0, pub, 0, msg, 0, msg.length);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) {
        if (salt == null || salt.length == 0) salt = new byte[32];
        byte[] prk = hmacSha256(salt, ikm);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] t = new byte[0];
        int counter = 1;
        while (out.size() < length) {
            t = hmacSha256(prk, concat(t, info, new byte[]{(byte) counter}));
            out.write(t, 0, t.length);
            counter++;
        }
        return Arrays.copyOf(out.toByteArray(), length);
    }

    public static byte[] aeadEncrypt(byte[] key, byte[] nonce, byte[] plaintext, byte[] ad) {
        ChaCha20Poly1305 aead = new ChaCha20Poly1305();
        aead.init(true, new AEADParameters(new KeyParameter(key), 128, nonce, ad));
        byte[] out = new byte[plaintext.length + 64];
        int n = aead.processBytes(plaintext, 0, plaintext.length, out, 0);
        try {
            n += aead.doFinal(out, n);
        } catch (Exception e) {
            throw new IllegalStateException("AEAD encrypt failed", e);
        }
        return Arrays.copyOf(out, n);
    }

    public static byte[] aeadDecrypt(byte[] key, byte[] nonce, byte[] ciphertext, byte[] ad) {
        ChaCha20Poly1305 aead = new ChaCha20Poly1305();
        aead.init(false, new AEADParameters(new KeyParameter(key), 128, nonce, ad));
        byte[] out = new byte[ciphertext.length + 64];
        try {
            int n = aead.processBytes(ciphertext, 0, ciphertext.length, out, 0);
            n += aead.doFinal(out, n);
            return Arrays.copyOf(out, n);
        } catch (Exception e) {
            throw new IllegalArgumentException("AEAD authentication failed", e);
        }
    }

    /** 返回 {key(32), nonce(12)} */
    public static byte[][] deriveMessageKey(byte[] mk) {
        byte[] material = hkdfSha256(
                mk, new byte[0], "SC-MSG-v1".getBytes(StandardCharsets.UTF_8), 44
        );
        return new byte[][]{
                Arrays.copyOfRange(material, 0, 32),
                Arrays.copyOfRange(material, 32, 44)
        };
    }

    public static byte[] pad(byte[] plaintext) {
        if (plaintext.length > MAX_PLAINTEXT) throw new IllegalArgumentException("plaintext too long");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((plaintext.length >>> 8) & 0xFF);
        out.write(plaintext.length & 0xFF);
        out.write(plaintext, 0, plaintext.length);
        int padLen = (PAD_BLOCK - (out.size() % PAD_BLOCK)) % PAD_BLOCK;
        if (padLen > 0) out.write(new byte[padLen], 0, padLen);
        return out.toByteArray();
    }

    public static byte[] unpad(byte[] data) {
        if (data.length < PAD_BLOCK || data.length % PAD_BLOCK != 0) {
            throw new IllegalArgumentException("invalid padded length");
        }
        int n = ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
        if (2 + n > data.length) throw new IllegalArgumentException("invalid padded length");
        for (int i = 2 + n; i < data.length; i++) {
            if (data[i] != 0) throw new IllegalArgumentException("invalid padding bytes");
        }
        return Arrays.copyOfRange(data, 2, 2 + n);
    }

    public static String base32Lower(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                sb.append(BASE32[(buffer >>> (bitsLeft - 5)) & 31]);
                bitsLeft -= 5;
            }
        }
        if (bitsLeft > 0) sb.append(BASE32[(buffer << (5 - bitsLeft)) & 31]);
        return sb.toString();
    }

    public static String fingerprint(byte[] edPub) {
        byte[] digest = sha256(concat("SC-FPR-v1".getBytes(StandardCharsets.UTF_8), edPub));
        String s = base32Lower(Arrays.copyOfRange(digest, 0, 10));
        return s.substring(0, 4) + "-" + s.substring(4, 8) + "-"
                + s.substring(8, 12) + "-" + s.substring(12, 16);
    }

    public static int compareUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF;
            int y = b[i] & 0xFF;
            if (x != y) return x - y;
        }
        return a.length - b.length;
    }

    public static String safetyNumber(byte[] edA, byte[] edB) {
        byte[] a = edA;
        byte[] b = edB;
        if (compareUnsigned(edA, edB) > 0) {
            a = edB;
            b = edA;
        }
        byte[] digest = sha256(concat(
                "SC-SAFETY-v1".getBytes(StandardCharsets.UTF_8), a, b
        ));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i += 4) {
            long v = ((long) (digest[i] & 0xFF) << 24)
                    | ((long) (digest[i + 1] & 0xFF) << 16)
                    | ((long) (digest[i + 2] & 0xFF) << 8)
                    | (digest[i + 3] & 0xFF);
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.ROOT, "%05d", v % 100000));
        }
        return sb.toString();
    }
}
