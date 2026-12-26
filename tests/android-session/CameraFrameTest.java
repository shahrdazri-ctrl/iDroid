// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;

/** Compare the packed camera bytes with a full-frame Android Canvas reference. */
final class CameraFrameTest {
    private static final long STAMP = 0x1032547698abcdefL;

    private static byte[] reference(Bitmap src, int w, int h, int exif, int angle) {
        int degrees = (CameraYuv.exifRotationDegrees(exif) + angle) % 360;
        int width = src.getWidth(), height = src.getHeight();
        boolean swap = degrees % 180 != 0;
        float scale = Math.max((float) w / (swap ? height : width), (float) h / (swap ? width : height));
        Matrix m = new Matrix();
        m.setTranslate(-width * .5f, -height * .5f);
        if (CameraYuv.exifFlipHorizontal(exif)) m.postScale(-1f, 1f);
        m.postRotate(degrees);
        m.postScale(scale, scale);
        m.postTranslate(w * .5f, h * .5f);
        Bitmap dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            new Canvas(dst).drawBitmap(src, m, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
            byte[] result = new byte[9 + w * h * 3 / 2];
            ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).put((byte) 1).putLong(STAMP);
            int[] rows = new int[w * 2];
            for (int y = 0; y < h; y += 2) {
                dst.getPixels(rows, 0, w, 0, y, w, 2);
                CameraYuv.argbRowPairToNv12(rows, w, result, 9 + y * w, 9 + w * h + y * w / 2);
            }
            return result;
        } finally {
            dst.recycle();
        }
    }

    static int compare(Context context) throws Exception {
        // Both sides end in a partial strip. A non-symmetric test pattern
        // makes a missing row, mirror, or wrong chroma offset visible.
        Bitmap source = Bitmap.createBitmap(142, 86, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < source.getHeight(); ++y)
            for (int x = 0; x < source.getWidth(); ++x)
                source.setPixel(x, y, 0xff000000 | (x << 16) | (y << 8) | ((7 * x + 59 * y) & 255));
        int passed = 0;
        File file = File.createTempFile("camera-frame", ".jpg", context.getCacheDir());
        try {
            try (FileOutputStream out = new FileOutputStream(file)) {
                if (!source.compress(Bitmap.CompressFormat.JPEG, 97, out)) throw new AssertionError("test JPEG");
            }
            for (int exif = 1; exif <= 8; ++exif) {
                ExifInterface tags = new ExifInterface(file.getPath());
                tags.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(exif));
                tags.saveAttributes();
                byte[] jpeg = Files.readAllBytes(file.toPath());
                Bitmap decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                try {
                    for (int angle : new int[]{0, 90, 180, 270}) {
                        int w = angle % 180 == 0 ? 142 : 86, h = angle % 180 == 0 ? 86 : 142;
                        byte[] got = CameraJpeg.decodeToNv12Frame(jpeg, w, h, angle, STAMP);
                        if (!Arrays.equals(got, reference(decoded, w, h, exif, angle)))
                            throw new AssertionError("camera conversion orientation " + exif + " rotation " + angle);
                        ++passed;
                    }
                } finally {
                    decoded.recycle();
                }
            }
            return passed;
        } finally {
            source.recycle();
            file.delete();
        }
    }
}
