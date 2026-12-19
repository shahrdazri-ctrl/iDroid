// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/**
 * A guest reads dimensions only once. If recovery needs a smaller Camera2
 * stream, keep its wire geometry by center-cropping the new NV12 frames.
 * Used only after a fallback. The ordinary path needs no extra copy.
 */
final class CameraScale {
    private final int width, height, srcWidth, srcHeight;
    private final int[] cols, rows;
    private final byte[] resized;

    CameraScale(int w, int h, int outW, int outH, int header) {
        srcWidth = w;
        srcHeight = h;
        width = outW;
        height = outH;
        int cropW = Math.max(2, Math.min(w, h * outW / outH) & ~1);
        int cropH = Math.max(2, Math.min(h, w * outH / outW) & ~1);
        cols = sample(w, cropW, outW);
        rows = sample(h, cropH, outH);
        resized = new byte[header + outW * outH * 3 / 2];
    }

    private static int[] sample(int input, int crop, int output) {
        int[] map = new int[output];
        int first = (input - crop) / 2 & ~1;
        for (int i = 0; i < output; ++i) map[i] = first + (i * 2 + 1) * crop / (output * 2);
        return map;
    }

    byte[] fit(byte[] in, int header) {
        System.arraycopy(in, 0, resized, 0, header);
        int dst = header;
        for (int y = 0; y < height; y++) {
            int base = header + rows[y] * srcWidth;
            for (int x = 0; x < width; x++) resized[dst++] = in[base + cols[x]];
        }
        for (int y = 0; y < height; y += 2) {
            int base = header + (srcHeight + rows[y] / 2) * srcWidth;
            for (int x = 0; x < width; x += 2) {
                int at = base + (cols[x] & ~1);
                resized[dst++] = in[at];
                resized[dst++] = in[at + 1];
            }
        }
        return resized;
    }
}
