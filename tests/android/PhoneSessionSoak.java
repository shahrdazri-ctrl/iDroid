// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;

/** Optional real-time, synthetic JVM test. No Android services or app data. */
public final class PhoneSessionSoak {
    private static final int TOUCH = 0x43544449, TIME = 0x4D544449, SENSOR = 0x4E534449;
    private static final long MIB = 1L << 20, SECOND = 1_000_000_000L;
    private final PanelOutbox queue = new PanelOutbox();
    private final PhonePerformance performance = new PhonePerformance();
    private final AudioProgress mic = new AudioProgress();
    private final MotionAxes.RateGate gate = new MotionAxes.RateGate();
    private final ByteBuffer pcm = ByteBuffer.allocateDirect(3840);
    private final byte[] audio = new byte[3840];
    private final ByteArrayOutputStream batch = new ByteArrayOutputStream(1024);
    private long bytes, packets, lastTouch, lastSensor, moves, gestures, high, limited, hot;
    private int pressed, sent, calls;
    private final AudioProgress.Sink route = data -> {
        if (++calls % 701 == 0) return 0;
        int n = Math.min(512, data.remaining());
        for (int i = 0; i < n; i++) check(data.get() == audio[sent++], "audio changed");
        return n;
    };

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private void drain() throws IOException {
        while (!queue.isEmpty()) {
            PanelOutput source = queue.next();
            PanelOutput.Batch ready = source.removeFirst();
            batch.reset();
            ready.writeTo(batch);
            source.recycle(ready);
            ByteBuffer b = ByteBuffer.wrap(batch.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
            while (b.hasRemaining()) {
                check(b.getInt() == TIME, "missing time");
                long time = b.getLong();
                check(b.getLong() == 0, "timestamp padding");
                int type = b.getInt();
                if (type == SENSOR) {
                    check(b.getInt() == 1 && time > lastSensor, "sensor order");
                    lastSensor = time;
                    b.position(b.position() + 12);
                } else {
                    check(type == TOUCH && time > lastTouch && b.getInt() == 0, "touch order");
                    lastTouch = time;
                    int phase = b.getInt();
                    float x = b.getFloat(), y = b.getFloat();
                    check(x == -y, "coordinates");
                    if (phase == 0) check(pressed++ == 0, "double down");
                    else if (phase == 1) check(pressed == 1, "orphan move");
                    else {
                        check((phase == 2 || phase == 3) && pressed-- == 1, "orphan release");
                        gestures++;
                    }
                }
            }
        }
    }

    private void second(int s, long start) throws IOException {
        long base = (s + 1L) * SECOND;
        int cycle = s % 90;
        if (s % 5 == 0) {
            long total = (s / 90 % 2 == 0 ? 7500 : 11000) * MIB;
            long available = (cycle >= 10 && cycle < 30 ? 1024 : 2600) * MIB;
            performance.sampleMemory(total, available, 500 * MIB, false);
        }
        int limit = performance.runtimeLimit(cycle >= 50 && cycle < 55 ? 3 : 0,
                cycle >= 75 && cycle < 80, s * 1000L);
        int hz = PhonePerformance.cap(120, limit);
        boolean throttle = cycle >= 15 && cycle < 40 || cycle >= 55 && cycle < 70
                || cycle >= 75 && cycle < 80;
        check(hz == (cycle >= 50 && cycle < 55 ? 30 : throttle ? 60 : 120), "unexpected recovery");
        if (hz == 120) high++;
        else if (hz == 60) limited++;
        else hot++;
        boolean stall = s % 7 == 0;
        queue.input.sample(base, TOUCH).putInt(0).putInt(0).putFloat(0).putFloat(0);
        int moved = 0;
        for (int t = 0; t < 100; ++t) {
            long at = base + t * SECOND / 100;
            while (moved < (t + 1) * 240 / 100) {
                ++moved;
                ++moves;
                queue.input.touchMove(base + moved * SECOND / 241, TOUCH, 0, 1, moved, -moved);
            }
            if (gate.accept(at, stall ? 200000 : 10000)) queue.reading(at, 1, 0, 0, 1);
            check(queue.input.size() <= 64, "unbounded drag");
            if (!stall) drain();

            int len = (s & 1) == 0 ? 1920 : 3840;
            sent = 0;
            audio[0] = (byte)t;
            audio[len - 1] = (byte)s;
            AudioProgress.write(route, pcm, audio, len);
            check(sent == len && !mic.stalled(at / 1000000, 480), "audio continuity");
            bytes += sent;
            ++packets;
            long left = start + s * SECOND + (t + 1) * SECOND / 100 - System.nanoTime();
            if (left > 0) LockSupport.parkNanos(left);
        }
        queue.input.sample(base + SECOND - 1, TOUCH).putInt(0).putInt(s % 11 == 0 ? 3 : 2)
                .putFloat(240).putFloat(-240);
        drain();
        check(gestures == s + 1L && pressed == 0, "stuck contact");
    }

    private void run(int seconds) throws IOException {
        check(seconds > 0, "supply duration in seconds");
        long start = System.nanoTime();
        mic.recording(0);
        for (int s = 0; s < seconds; ++s) {
            second(s, start);
            if ((s + 1) % 300 == 0 || s + 1 == seconds)
                System.out.printf("gestures=%d moves=%d packets=%d bytes=%d policySeconds(120/60/30)=%d/%d/%d%n",
                        gestures, moves, packets, bytes, high, limited, hot);
        }
        System.out.println("PhoneSessionSoak OK");
    }

    public static void main(String[] args) throws IOException {
        new PhoneSessionSoak().run(Integer.parseInt(args[0]));
    }
}
