// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.function.IntSupplier;

/** Progress is transfer of PCM bytes, including digital silence. */
final class AudioProgress {
    interface Sink { int write(ByteBuffer pcm); }

    // A blocking AudioTrack write can strand the worker across a route change.
    // In steady state a 10 ms packet fits immediately. Only wait on a full track.
    static int write(Sink sink, ByteBuffer pcm, byte[] samples, int length) throws IOException {
        pcm.clear();
        pcm.put(samples, 0, length);
        pcm.flip();
        // Even a route which accepts a few bytes every few hundred
        // milliseconds must finish a packet or allow the worker to reconnect.
        long start = System.nanoTime();
        long blocked = 0;
        while (pcm.hasRemaining()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Audio stopped");
            if (System.nanoTime() - start >= 750_000_000L)
                throw new IOException("AudioTrack packet deadline exceeded");
            int n = sink.write(pcm);
            if (n < 0) throw new IOException("AudioTrack write: " + n);
            if (n > 0) {
                blocked = 0;
                continue;
            }
            long now = System.nanoTime();
            if (blocked == 0) blocked = now;
            long waited = now - blocked;
            if (waited >= 500_000_000L) throw new IOException("AudioTrack stalled");
            try { Thread.sleep(waited < 20_000_000L ? 2 : 10); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Audio stopped");
            }
        }
        return length;
    }

    // The phone sends up to a 21.3 ms mix per cycle. Keep the usual
    // recovery cushion if scheduling cannot sustain the shorter attack.
    static int primeFrames(int rate, int capacity, boolean music, boolean recovery) {
        int ms = music && !recovery ? 12 : 25;
        return Math.min(rate * ms / 1000, Math.max(1, capacity / 2));
    }

    // A streaming track can round its start threshold or change it after
    // rerouting. With no threshold control the default is the full buffer.
    // Let IllegalStateException propagate so a lost track reconnects.
    static int startFrames(int buffer, IntSupplier threshold) {
        try {
            int actual = threshold.getAsInt();
            if (actual > 0) return Math.min(buffer, actual);
        } catch (IllegalArgumentException | UnsupportedOperationException rejected) {
            // The PCM format can still be playable.
        }
        return buffer;
    }

    static int shortClipPad(int threshold, long written, long played) {
        if (played > 0 || written >= threshold) return 0;
        return threshold - (int) written;
    }

    private long due;
    void recording(long nowMs) { due = nowMs + 3000; }

    boolean stalled(long nowMs, int count) {
        if (count > 0) due = nowMs + 1500;
        return count == 0 && nowMs >= due;
    }
}
