// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

public final class AudioProgressTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    public static void main(String[] args) throws Exception {
        AudioProgress mic = new AudioProgress();
        mic.recording(100);
        check(!mic.stalled(3099, 0) && mic.stalled(3100, 0), "recorder warmup");
        mic.recording(3200);
        for (int i = 0; i < 60000; i++)
            check(!mic.stalled(3200 + 10L*i, 480), "silence contains valid samples");
        check(!mic.stalled(604689, 0) && mic.stalled(604690, 0), "input stopped after route change");

        byte[] bytes = new byte[480 * 8];
        for (int i = 0; i < bytes.length; ++i) bytes[i] = (byte)i;
        ByteBuffer pcm = ByteBuffer.allocateDirect(bytes.length);
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        int[] calls = {0};
        int count = AudioProgress.write(buf -> {
            if (++calls[0] % 3 == 0) return 0;
            int n = Math.min(160, buf.remaining());
            for (int i = 0; i < n; i++) sent.write(buf.get());
            return n;
        }, pcm, bytes, bytes.length);
        check(count == bytes.length && Arrays.equals(sent.toByteArray(), bytes), "partial writes");
        try {
            AudioProgress.write(buf -> -6, pcm, bytes, 4);
            throw new AssertionError("dead output");
        } catch (IOException expected) {}
        calls[0] = 0;
        try {
            AudioProgress.write(buf -> { ++calls[0]; return 0; }, pcm, bytes, 8);
            throw new AssertionError("permanently full output");
        } catch (IOException expected) {
            check(calls[0] > 1 && calls[0] < 300, "stalled track busy loop");
        }
        try {
            AudioProgress.write(buf -> {
                java.util.concurrent.locks.LockSupport.parkNanos(100_000_000L);
                buf.get();
                return 1;
            }, pcm, bytes, 64);
            throw new AssertionError("trickle prevented audio recovery");
        } catch (IOException expected) {
            check(pcm.hasRemaining(), "deadline after completion");
        }
        Thread.currentThread().interrupt();
        try {
            AudioProgress.write(buf -> 0, pcm, bytes, 8);
            throw new AssertionError("shutdown ignored");
        } catch (InterruptedIOException expected) {
            check(Thread.interrupted(), "lost interruption");
        }
        System.out.println("AudioProgressTest OK");
    }
}
