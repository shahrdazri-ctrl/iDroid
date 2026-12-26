// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Decodes Camera2 ImageFormat.JPEG still captures into the guest provider's
 * [tag=1, timestamp, NV12] wire frame, applying EXIF orientation and software copyRotation.
 */
final class CameraJpeg {
    private static final int HEADER_BYTES = 1 + Long.BYTES;
    // Even so a chroma row never straddles two strips. At the largest
    // 4096 x 3072 input this needs 512 KiB instead of a 48 MiB bitmap.
    private static final int STRIP_ROWS = 32;

    private CameraJpeg() {}

    static byte[] decodeToNv12Frame(byte[] jpegBytes, int wireW, int wireH,
                                    int copyRotation, long timestampNs) {
        if (jpegBytes == null || jpegBytes.length == 0 || wireW <= 0 || wireH <= 0
                || ((wireW | wireH) & 1) != 0) return null;
        int exifOrientation = ExifInterface.ORIENTATION_NORMAL;
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(jpegBytes));
            exifOrientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException ignored) {}

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length, opts);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) return null;

        int exifDeg = CameraYuv.exifRotationDegrees(exifOrientation);
        boolean flipH = CameraYuv.exifFlipHorizontal(exifOrientation);
        int rot = ((copyRotation % 360) + 360) % 360;
        if (!flipH && exifDeg == 0 && rot == 0 && decoded.getWidth() == wireW && decoded.getHeight() == wireH) {
            try {
                return bitmapToNv12Frame(decoded, timestampNs);
            } finally {
                decoded.recycle();
            }
        }
        try {
            return transformedFrame(decoded, wireW, wireH, exifDeg, flipH, rot, timestampNs);
        } finally {
            decoded.recycle();
        }
    }

    private static byte[] transformedFrame(Bitmap src, int wireW, int wireH,
                                           int exifDeg, boolean flipH, int extraDeg, long timestampNs) {
        int srcW = src.getWidth(), srcH = src.getHeight();
        Matrix m = new Matrix();
        m.postTranslate(-srcW * 0.5f, -srcH * 0.5f);
        if (flipH) m.postScale(-1f, 1f);
        if (exifDeg != 0) m.postRotate(exifDeg);
        if (extraDeg != 0) m.postRotate(extraDeg);

        int totalDeg = (exifDeg + extraDeg) % 360;
        boolean swapped = (totalDeg == 90 || totalDeg == 270);
        float rotW = swapped ? srcH : srcW;
        float rotH = swapped ? srcW : srcH;
        float scale = Math.max(wireW / rotW, wireH / rotH);
        m.postScale(scale, scale);
        m.postTranslate(wireW * 0.5f, wireH * 0.5f);

        byte[] frame = newFrame(wireW, wireH, timestampNs);
        int[] twoRows = new int[wireW * 2];
        int rows = Math.min(STRIP_ROWS, wireH);
        Bitmap strip = Bitmap.createBitmap(wireW, rows, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(strip);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            for (int y = 0; y < wireH; y += rows) {
                // Clip the output only. Every strip shares the full image
                // transform and filtering still sees neighboring input pixels.
                int save = canvas.save();
                canvas.translate(0, -y);
                canvas.drawBitmap(src, m, paint);
                canvas.restoreToCount(save);
                copyRows(strip, twoRows, frame, y, Math.min(rows, wireH - y), wireH);
            }
            return frame;
        } finally {
            strip.recycle();
        }
    }

    private static byte[] newFrame(int w, int h, long timestampNs) {
        byte[] frame = new byte[HEADER_BYTES + w * h * 3 / 2];
        frame[0] = 1;
        ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).putLong(1, timestampNs);
        return frame;
    }

    private static byte[] bitmapToNv12Frame(Bitmap bitmap, long timestampNs) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        byte[] frame = newFrame(w, h, timestampNs);
        copyRows(bitmap, new int[w * 2], frame, 0, h, h);
        return frame;
    }

    private static void copyRows(Bitmap bitmap, int[] twoRows, byte[] frame, int first, int count, int height) {
        int w = bitmap.getWidth();
        int uvBase = HEADER_BYTES + w * height;
        for (int row = 0; row < count; row += 2) {
            bitmap.getPixels(twoRows, 0, w, 0, row, w, 2);
            int y = first + row;
            CameraYuv.argbRowPairToNv12(twoRows, w, frame, HEADER_BYTES + y * w, uvBase + (y / 2) * w);
        }
    }
}
