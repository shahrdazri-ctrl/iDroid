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
        check(AudioProgress.firstReadFrames(480, 576, 2880, true) == 1056, "room for an iPhone mix");
        check(AudioProgress.firstReadFrames(480, 576, 2111, true) == 480, "small route keeps short read");
        check(AudioProgress.firstReadFrames(480, 1200, 5760, false) == 480, "unchanged system audio");
        check(AudioProgress.leadingFrames(576, 480, 1024) == 32, "1024-frame mix reduces silence");
        check(AudioProgress.leadingFrames(576, 480, 1056) == 0, "full first read has no additional silence");
        check(AudioProgress.leadingFrames(576, 480, 1) == 576, "one frame still primes the track");
        check(AudioProgress.activeReadFrames(480, 1056, 2880, 1200, 1600) == 1056, "room for current mix");
        check(AudioProgress.activeReadFrames(480, 1056, 2880, 1200, 1824) == 1056, "exact fit");
        check(AudioProgress.activeReadFrames(480, 1056, 2880, 1200, 1825) == 480, "crowded track");
        check(AudioProgress.activeReadFrames(480, 1056, 2200, 1100, 0) == 1056, "recovery fits");
        check(AudioProgress.activeReadFrames(480, 1056, 2100, 1050, 0) == 480, "recovery would not fit");
        check(AudioProgress.activeReadFrames(480, 480, 2880, 1200, 0) == 480, "normal and recovered");
        check(AudioProgress.activeReadFrames(480, 1056, 2880, 1200, 1L << 35) == 480, "long stream");
        long written = 1L << 34;
        for (int frame : new int[]{2, 4, 8}) {
            long limit = 5760 * frame;
            for (int ready : new int[]{0, 1, 480, 5759, 5760, 19200}) {
                for (int queued = 0; queued <= 24000; queued += 13) {
                    long estimate = AudioProgress.backlogBytes(written, written - queued, frame, ready * frame);
                    long actual = AudioProgress.backlogBytes(written, written - queued + 480, frame, ready * frame);
                    check(estimate == (queued + ready) * frame, "full queue size after long playback");
                    check(estimate >= actual && actual >= ready * frame, "playback cannot add to the backlog");
                    if (estimate <= limit) check(actual <= limit, "no missed catch-up on a short queue");
                }
            }
        }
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
                int packet = rate / 100;
                int maximum = AudioProgress.firstReadFrames(packet, prime, size, true);
                for (int queued = -1; queued < size * 2; queued += 7) {
                    int read = AudioProgress.activeReadFrames(packet, maximum, size, recovery, queued);
                    check(read == maximum || read == packet, "bounded socket read");
                    if (read > packet) {
                        check(queued + read <= size, "mix fits before playback advances");
                        check(recovery + read <= size, "mix fits after possible underrun");
                    }
                }
                for (int count = 1; count <= maximum; count++) {
                    int leading = AudioProgress.leadingFrames(prime, packet, count);
                    check(leading >= 0 && leading <= prime, "bounded leading silence");
                    check(leading + count == prime + Math.min(packet, count), "same queue depth on a partial read");
                    check((count > packet ? leading + count : leading) <= size / 2, "bounded before play");
                }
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
