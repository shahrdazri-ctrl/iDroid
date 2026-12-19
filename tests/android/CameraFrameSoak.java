// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.locks.LockSupport;

/**
 * Optional timed NV12 test for a desktop JVM. Change reader geometry and chroma
 * order as if switching lenses, reusing each reader for a run of 30 Hz frames.
 * Pass seconds as the argument. No camera, device, pictures or firmware required.
 */
public final class CameraFrameSoak {
    private static final int HEADER = 9;
    private static final long SECOND = 1_000_000_000L;
    private static final int[][] SIZES = {{1440,1080}, {1920,1080}, {1280,720},
            {960,720}, {640,480}, {1024,768}, {1280,960}, {720,480}};

    private static final class Plane {
        final ByteBuffer bytes;
        final int row, stride, first;
        Plane(ByteBuffer buf, int begin, int pitch, int step, int w, int h) {
            bytes = buf.asReadOnlyBuffer();
            bytes.limit(begin + (h - 1) * pitch + (w - 1) * step + 1);
            row = pitch;
            stride = step;
            first = begin;
        }
        ByteBuffer rewind() { bytes.position(first); return bytes; }
        int at(int x, int y) { return first + row * y + stride * x; }
    }

    private static ByteBuffer source(Random rng, int bytes) {
        byte[] data = new byte[bytes];
        rng.nextBytes(data);
        ByteBuffer buf = ByteBuffer.allocateDirect(bytes);
        buf.put(data);
        buf.flip();
        return buf;
    }

    // Independent reference, destination to source. Verify all bytes including padding guards.
    private static void expected(byte[] out, int start, int step, Plane p, int w, int h, int angle) {
        int k = start;
        boolean swap = angle == 90 || angle == 270;
        for (int y = 0; y < (swap ? w : h); ++y) {
            for (int x = 0; x < (swap ? h : w); ++x) {
                int sx = swap ? y : x, sy = swap ? x : y;
                if (angle == 180 || angle == 270) sx = w - 1 - sx;
                if (angle == 90 || angle == 180) sy = h - 1 - sy;
                out[k] = p.bytes.get(p.at(sx, sy));
                k += step;
            }
        }
    }

    public static void main(String[] args) {
        int seconds = Integer.parseInt(args[0]);
        if (seconds < 1) throw new IllegalArgumentException("positive duration required");
        Random rng = new Random(740);
        long started = System.nanoTime(), next = started;
        long frames = 0, total = 0;
        int opens = 0, stills = 0, resized = 0;
        while (System.nanoTime() - started < seconds * SECOND) {
            boolean still = opens % 19 == 18;
            int[] size = still ? new int[]{4032,3024} : SIZES[opens % SIZES.length];
            int w = size[0], h = size[1];
            int pad = rng.nextInt(9) * 16, order = rng.nextInt(3) - 1, pixel = order == 0 ? 1 : 2;
            int angle = rng.nextInt(4) * 90;
            int pitch = w / 2 * pixel + pad, yPitch = w + pad;
            ByteBuffer luma = source(rng, 8 + yPitch * h);
            Plane y = new Plane(luma, 7, yPitch, 1, w, h);
            ByteBuffer uv = source(rng, 8 + pitch * (h/2));
            Plane u = new Plane(uv, 3, pitch, pixel, w/2, h/2);
            Plane v = new Plane(order == 0 ? source(rng, uv.capacity()) : uv,
                    3 + order, pitch, pixel, w/2, h/2);
            CameraYuv converter = new CameraYuv(w, h, angle);
            byte[] frame = new byte[HEADER + w*h*3/2 + 13];
            Arrays.fill(frame, (byte) 91);
            byte[] ref = frame.clone();
            expected(ref, HEADER, 1, y, w, h, angle);
            expected(ref, HEADER + w*h, 2, u, w/2, h/2, angle);
            expected(ref, HEADER + w*h + 1, 2, v, w/2, h/2, angle);
            // Model a restarted stream that has fallen back to VGA or 960x720.
            // Both are 4:3. Test the full resampled buffer against a separate
            // calculation, including quarter turns and UV alignment.
            boolean fallback = !still && (w == 640 || w == 960);
            boolean swap = angle == 90 || angle == 270;
            int outW = swap ? 1080 : 1440, outH = swap ? 1440 : 1080;
            int inW = swap ? h : w, inH = swap ? w : h;
            CameraScale scale = fallback ? new CameraScale(inW, inH, outW, outH, HEADER) : null;
            byte[] wire = fallback ? new byte[HEADER + outW*outH*3/2] : null;
            if (fallback) {
                System.arraycopy(ref, 0, wire, 0, HEADER);
                for (int oy = 0; oy < outH; oy++) {
                    int iy = (int)((oy + 0.5) * inH / outH);
                    for (int ox = 0; ox < outW; ox++) {
                        int ix = (int)((ox + 0.5) * inW / outW);
                        wire[HEADER + oy*outW + ox] = ref[HEADER + iy*inW + ix];
                        if (((oy | ox) & 1) == 0) {
                            int at = HEADER + outW*outH + oy/2*outW + ox;
                            int src = HEADER + inW*inH + iy/2*inW + ix/2*2;
                            wire[at] = ref[src];
                            wire[at+1] = ref[src+1];
                        }
                    }
                }
            }
            for (int i = 0; i < (still ? 2 : 150) && System.nanoTime()-started < seconds*SECOND; ++i) {
                // Change the same source pixel on every frame to catch stale output.
                int x = angle == 180 || angle == 270 ? w-1 : 0;
                int sy = angle == 90 || angle == 180 ? h-1 : 0;
                luma.put(y.at(x, sy), ref[HEADER] = (byte)i);
                converter.copy(frame, HEADER, CameraYuv.cropped(y.rewind(), yPitch, 1, 0, 0, w, h), yPitch, 1,
                        CameraYuv.cropped(u.rewind(), pitch, pixel, 0, 0, w/2, h/2), pitch, pixel,
                        CameraYuv.cropped(v.rewind(), pitch, pixel, 0, 0, w/2, h/2), pitch, pixel);
                if (fallback) {
                    for (int oy = 0; (oy+0.5)*inH < outH; oy++)
                        for (int ox = 0; (ox+0.5)*inW < outW; ox++)
                            wire[HEADER + oy*outW + ox] = (byte)i;
                    if (!Arrays.equals(scale.fit(frame, HEADER), wire))
                        throw new AssertionError("wire data at open " + opens);
                    resized++;
                }
                if (!Arrays.equals(frame, ref)) throw new AssertionError("frame " + frames + " at open " + opens);
                if (still) stills++;
                frames++;
                total += w*h*3L/2;
                next = Math.max(System.nanoTime(), next + SECOND / 30);
                LockSupport.parkNanos(next - System.nanoTime());
            }
            if (++opens % 64 == 0) System.out.println("frames=" + frames + " opens=" + opens + " stills=" + stills + " resized=" + resized);
        }
        System.out.println("PASS seconds=" + seconds + " frames=" + frames + " bytes=" + total
                + " opens=" + opens + " stills=" + stills + " resized=" + resized);
    }
}
