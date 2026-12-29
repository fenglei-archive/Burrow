package org.securechat.desktop.core;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.Base64;
import java.util.UUID;

/** Android 11.2.0 compatible image chunks carried over the encrypted text channel. */
public final class ImageCodec {
    public static final String PREFIX = "[[burrow-img:v1]]";
    public static final String PENDING_PREFIX = "[[burrow-img-pending:v1]]";
    public static final String CHUNK_PREFIX = "[[burrow-img-chunk:v1:";
    public static final int CHUNK_SIZE = 45000;

    private ImageCodec() {}

    /** {imageId, part, total, base64Data} or null. */
    public static String[] parseChunk(String text) {
        if (text == null) return null;
        int at = text.indexOf(CHUNK_PREFIX);
        if (at < 0) return null;
        int end = text.indexOf("]]", at);
        if (end < 0 || end + 2 >= text.length()) return null;
        String[] h = text.substring(at + CHUNK_PREFIX.length(), end).split(":");
        if (h.length != 3) return null;
        if (!h[0].matches("[A-Za-z0-9_-]{8,64}")) return null;
        try {
            int part = Integer.parseInt(h[1]);
            int total = Integer.parseInt(h[2]);
            if (total < 1 || total > 32 || part < 1 || part > total) return null;
            String data = text.substring(end + 2);
            if (data.isEmpty()) return null;
            return new String[]{h[0], h[1], h[2], data};
        } catch (Exception e) {
            return null;
        }
    }

    public static String displayText(String text) {
        if (text == null) return "";
        int at = -1;
        for (String p : new String[]{CHUNK_PREFIX, PREFIX, PENDING_PREFIX}) {
            int i = text.indexOf(p);
            if (i >= 0 && (at < 0 || i < at)) at = i;
        }
        return at < 0 ? text : (text.substring(0, at) + "[图片]");
    }

    public static String newImageId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /** Compresses an image to JPEG under 150 KB and returns base64, or null on failure. */
    public static String encode(File file) {
        try {
            BufferedImage src = ImageIO.read(file);
            if (src == null) return null;
            int w = src.getWidth();
            int h = src.getHeight();
            int side = Math.max(w, h);
            if (side > 1280) {
                double s = 1280.0 / side;
                w = Math.max(1, (int) Math.round(w * s));
                h = Math.max(1, (int) Math.round(h * s));
            }
            BufferedImage img = toRgb(src, w, h);
            int quality = 82;
            byte[] data = null;
            for (int i = 0; i < 8; i++) {
                data = jpeg(img, quality);
                if (data != null && data.length <= 150 * 1024) break;
                if (quality > 55) {
                    quality -= 10;
                    continue;
                }
                int ww = img.getWidth(), hh = img.getHeight();
                if (Math.max(ww, hh) <= 320) break;
                img = toRgb(img, Math.max(1, (int) Math.round(ww * 0.8)),
                        Math.max(1, (int) Math.round(hh * 0.8)));
                quality = 72;
            }
            return data == null ? null : Base64.getEncoder().encodeToString(data);
        } catch (Throwable e) {
            return null;
        }
    }

    private static BufferedImage toRgb(BufferedImage src, int w, int h) {
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static byte[] jpeg(BufferedImage img, int quality) {
        try {
            ImageWriter w = ImageIO.getImageWritersByFormatName("jpeg").next();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(bytes)) {
                w.setOutput(ios);
                ImageWriteParam p = w.getDefaultWriteParam();
                p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                p.setCompressionQuality(Math.max(0.1f, Math.min(1f, quality / 100f)));
                w.write(null, new IIOImage(img, null, null), p);
            } finally {
                w.dispose();
            }
            return bytes.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }
}
