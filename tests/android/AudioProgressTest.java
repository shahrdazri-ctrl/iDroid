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
        check(AudioProgress.primeFrames(48000, 2880, true, false) == 576, "music attack");
        check(AudioProgress.primeFrames(48000, 2880, true, true) == 1200, "music recovery");
        check(AudioProgress.primeFrames(48000, 2880, false, false) == 1200, "ordinary playback");
        int rounded = AudioProgress.startFrames(2880, () -> 960);
        check(rounded == 960 && AudioProgress.shortClipPad(rounded, 576 + 128, 0) == 256, "short note");
        check(AudioProgress.shortClipPad(rounded, 960, 0) == 0, "no repeated padding");
        check(AudioProgress.shortClipPad(rounded, 704, 1) == 0, "route already playing");
        check(AudioProgress.shortClipPad(rounded, 1L << 33, 0) == 0, "long stream");
        check(AudioProgress.startFrames(512, () -> 960) == 512, "smaller device buffer");
        check(AudioProgress.startFrames(512, () -> -1) == 512, "invalid threshold");
        check(AudioProgress.startFrames(512, () -> { throw new UnsupportedOperationException(); }) == 512,
                "no threshold control");
        try {
            AudioProgress.startFrames(512, () -> { throw new IllegalStateException(); });
            throw new AssertionError("dead track swallowed");
        } catch (IllegalStateException expected) { }
        for (int rate : new int[]{8000, 44100, 48000, 192000}) {
            for (int size : new int[]{2, 127, 192, 512, 4096, 16384}) {
                int prime = AudioProgress.primeFrames(rate, size, true, false);
                int recovery = AudioProgress.primeFrames(rate, size, true, true);
                check(prime > 0 && prime <= recovery && recovery <= size / 2, "bounded cushion");
            }
        }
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
