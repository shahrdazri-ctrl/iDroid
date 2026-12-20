// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Host JVM; no Android classes needed. */
public final class PanelOutputTest {
    private static final int MOUSE = 0x524D4449, KEY = 0x4B4B4449;
    private static final long START = 0x123456789ABCDEL;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void mouse(PanelOutput out, long time, int buttons) {
        out.mouse(time, MOUSE, 3, buttons, -1.5f, 2, 0, -1);
    }

    private static void timestamp(ByteBuffer b, long nanos) {
        check(b.getInt() == 0x4D544449 && b.getLong() == nanos && b.getLong() == 0, "wrong IDTM");
    }

    private static void report(ByteBuffer b, int buttons) {
        check(b.getInt() == MOUSE && b.getInt() == 3 && b.getInt() == buttons
                && b.getFloat() == -1.5f && b.getFloat() == 2 && b.getFloat() == 0
                && b.getFloat() == -1 && b.getInt() == 0, "misordered or corrupted IDMR");
    }

    private static ByteBuffer write(PanelOutput.Batch batch) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream() {
            @Override public void write(byte[] b, int offset, int length) {
                check(size() == 0, "batch split over multiple writes");
                super.write(b, offset, length);
            }
        };
        batch.writeTo(bytes);
        return ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void burst() throws IOException {
        PanelOutput out = new PanelOutput();
        for (int i = 0; i < 200; ++i) mouse(out, START + i, i);
        check(out.size() == 400, "sensor backlog must count records, not writes");
        int i = 0, writes = 0;
        while (out.size() != 0) {
            PanelOutput.Batch batch = out.removeFirst();
            ByteBuffer b = write(batch);
            check(b.remaining() % 52 == 0, "timestamp split from sample");
            while (b.hasRemaining()) {
                timestamp(b, START + i);
                report(b, i++);
            }
            ++writes;
            out.recycle(batch);
        }
        check(i == 200 && writes < i, "burst was lost or not batched");

        // Reuse after a full batch: the time survives a write, its bytes do not.
        byte[] device = new byte[188];
        device[0] = 'I';
        device[187] = 7;
        out.add(device);
        out.sample(START + 199, KEY).putInt(1).putInt(7).putInt(4).putInt(0);
        mouse(out, 0, 0);
        ByteBuffer b = write(out.removeFirst());
        check(Arrays.equals(device, Arrays.copyOf(b.array(), 188)), "device order or padding");
        b.position(188);
        check(b.getInt() == KEY && b.getInt() == 1 && b.getInt() == 7 && b.getInt() == 4
                && b.getInt() == 0, "repeated timestamp or misplaced keyboard event");
        timestamp(b, 0);
        report(b, 0);
        check(!b.hasRemaining() && out.size() == 0, "stale bytes after reuse");
    }

    private static void stalledPointer() throws IOException {
        PanelOutput out = new PanelOutput();
        for (int i = 0; i < 4096; ++i) out.mouse(START + i, MOUSE, 2, 1, 1, -2, 0, 0);
        out.mouse(START + 4096, MOUSE, 2, 0, 0, 0, 0, 0);
        out.mouse(START + 4097, MOUSE, 2, 0, 3, 4, 0, 0);
        check(out.size() < 100, "motion backlog grew with poll rate");
        long time = 0;
        int distance = 0, releases = 0;
        while (out.size() != 0) {
            ByteBuffer b = write(out.removeFirst());
            while (b.hasRemaining()) {
                check(b.getInt() == 0x4D544449, "missing timestamp");
                long next = b.getLong();
                check(next > time && b.getLong() == 0, "timestamp went backwards");
                time = next;
                check(b.getInt() == MOUSE && b.getInt() == 2, "wrong device");
                int buttons = b.getInt();
                float x = b.getFloat(), y = b.getFloat();
                if (buttons == 1) {
                    distance += (int)x;
                    check(y == -2 * x && time == START + distance - 1, "lost travel or timestamp");
                } else if (++releases == 1) check(x == 0 && y == 0 && distance == 4096, "lost release");
                else check(x == 3 && y == 4, "movement crossed release");
                check(b.getLong() == 0 && b.getInt() == 0, "spurious scroll");
            }
        }
        check(releases == 2, "missing post-release sample");
    }

    private static void reconnect() throws IOException {
        PanelOutput out = new PanelOutput();
        mouse(out, 0, 1);
        PanelOutput.Batch inFlight = out.removeFirst();
        mouse(out, START, 2);
        out.clear();
        mouse(out, START, 4);
        ByteBuffer old = write(inFlight);
        report(old, 1);
        check(!old.hasRemaining(), "old write included another connection's data");
        out.recycle(inFlight);
        ByteBuffer current = write(out.removeFirst());
        timestamp(current, START);
        report(current, 4);
        check(!current.hasRemaining() && out.size() == 0, "queued input crossed a reconnect");
    }

    private static final int TOUCH = 0x43544449;

    private static void contact(ByteBuffer b, int finger, int phase, float x) {
        check(b.getInt() == TOUCH && b.getInt() == finger && b.getInt() == phase
                && b.getFloat() == x && b.getFloat() == -x, "misordered contact");
    }

    private static void stalledTouch() throws IOException {
        PanelOutput out = new PanelOutput();
        out.sample(START, TOUCH).putInt(3).putInt(0).putFloat(0f).putFloat(-0f);
        for (int i = 1; i <= 100000; ++i)
            out.touchMove(START + i, TOUCH, 3, 1, i, -i);
        check(out.size() == 64, "single-finger drag grew during a blocked write");
        // Preserve contact boundaries and shared timestamps, even when full.
        out.sample(START+100001, TOUCH).putInt(3).putInt(2).putFloat(5f).putFloat(-5f);
        out.touchMove(START+100002, TOUCH, 1, 1, 6f, -6f);
        out.touchMove(START+100002, TOUCH, 2, 1, 7f, -7f);
        out.touchMove(START+100003, TOUCH, 2, 1, 8f, -8f);
        out.touchMove(START+100004, TOUCH, 3, 1, 9f, -9f);
        out.mouse(START+100005, MOUSE, 3, 1, 1, 2, 0, 0);
        out.touchMove(START+100006, TOUCH, 3, 1, 10f, -10f);
        out.sample(START+100007, TOUCH).putInt(3).putInt(3).putFloat(11f).putFloat(-11f);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (out.size() != 0) out.removeFirst().writeTo(bytes);
        ByteBuffer b = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        timestamp(b, START);
        contact(b, 3, 0, 0f);
        for (int i = 1; i <= 30; ++i) {
            timestamp(b, START+i);
            contact(b, 3, 1, i);
        }
        timestamp(b, START+100000);
        contact(b, 3, 1, 100000f);
        timestamp(b, START+100001);
        contact(b, 3, 2, 5f);
        timestamp(b, START+100002);
        contact(b, 1, 1, 6f);
        contact(b, 2, 1, 7f);
        timestamp(b, START+100003);
        contact(b, 2, 1, 8f);
        timestamp(b, START+100004);
        contact(b, 3, 1, 9f);
        timestamp(b, START+100005);
        check(b.getInt() == MOUSE, "mouse travel merged into touch");
        b.position(b.position() + 28);
        timestamp(b, START+100006);
        contact(b, 3, 1, 10f);
        timestamp(b, START+100007);
        contact(b, 3, 3, 11f);
        check(!b.hasRemaining(), "stale drag data");
    }

    public static void main(String[] args) throws IOException {
        burst();
        stalledPointer();
        stalledTouch();
        for (int contacts : new int[]{2, 5, 10}) {
            PanelOutput q = new PanelOutput();
            for (int i = 1; i <= 14400; i++)
                for (int f = 0; f < contacts; f++)
                    q.touchMove(START + i, TOUCH, f, 1, i + f, -i - f);
            check(q.size() < 128, "blocked pinch backlog");
            q.sample(START + 14401, TOUCH).putInt(0).putInt(3).putFloat(7).putFloat(-7);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            while (q.size() != 0) q.removeFirst().writeTo(data);
            ByteBuffer wire = ByteBuffer.wrap(data.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
            wire.position(wire.limit() - 40 - 20 * (contacts + 1));
            timestamp(wire, START + 14400);
            for (int f = 0; f < contacts; f++) contact(wire, f, 1, 14400 + f);
            timestamp(wire, START + 14401);
            contact(wire, 0, 3, 7);
        }
        reconnect();
        System.out.println("PanelOutputTest: ok");
    }
}
