package org.securechat.mobile;

import android.graphics.Bitmap;
import android.graphics.Color;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.Map;

/** ZXing 的二维码生成/识别工具，供名片、群邀请和扫码页共用。 */
public final class QrUtils {
    private QrUtils() {}

    public static Bitmap encode(String text, int size) throws Exception {
        Map<com.google.zxing.EncodeHintType, Object> hints =
                new EnumMap<>(com.google.zxing.EncodeHintType.class);
        hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
        hints.put(com.google.zxing.EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(com.google.zxing.EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints);
        int w = m.getWidth();
        int h = m.getHeight();
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            int off = y * w;
            for (int x = 0; x < w; x++) {
                px[off + x] = m.get(x, y) ? Color.BLACK : Color.WHITE;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return bmp;
    }

    private static Map<DecodeHintType, Object> decodeHints() {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        return hints;
    }

    public static String decodeBitmap(Bitmap bmp) {
        if (bmp == null) return null;
        MultiFormatReader reader = new MultiFormatReader();
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int[] px = new int[w * h];
            bmp.getPixels(px, 0, w, 0, 0, w, h);
            RGBLuminanceSource src = new RGBLuminanceSource(w, h, px);
            Result r = reader.decode(new BinaryBitmap(new HybridBinarizer(src)), decodeHints());
            return r == null ? null : r.getText();
        } catch (Throwable e) {
            return null;
        } finally {
            reader.reset();
        }
    }

    public static String decodeYuv(byte[] data, int width, int height) {
        if (data == null || width <= 0 || height <= 0 || data.length < width * height) return null;
        MultiFormatReader reader = new MultiFormatReader();
        try {
            PlanarYUVLuminanceSource src =
                    new PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false);
            Result r = reader.decode(new BinaryBitmap(new HybridBinarizer(src)), decodeHints());
            return r == null ? null : r.getText();
        } catch (Throwable e) {
            return null;
        } finally {
            reader.reset();
        }
    }
}
