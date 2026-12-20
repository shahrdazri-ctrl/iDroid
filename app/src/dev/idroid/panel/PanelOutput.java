// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Outgoing hostlink records. PanelLink holds its lock except while writing a detached batch. */
final class PanelOutput {
    private static final int TIME = 0x4D544449;  // 'IDTM'
    private static final int MAX_SAMPLE = 48;    // 'IDDM'

    static final class Batch {
        private final ByteBuffer data = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        private int records;
        private PanelOutbox.Text text = PanelOutbox.Text.NONE;
        private Batch next;

        void writeTo(OutputStream out) throws IOException {
            out.write(data.array(), 0, data.position());
        }
    }

    private Batch first, last;
    // One filling while the other is in write(). Don't retain a burst's high-water mark.
    private final Batch[] free = new Batch[2];
    private int available;
    private int records;
    private int textPending;
    private long sampleTime;
    private int motion = -1;  // start of a trailing, independently timestamped move
    private static final int BACKLOG = 64;

    // Under pressure retain the newest complete multi-contact sample, plus
    // the sample being built. Never merge across a batch, edge or other source.
    private int previousGroup = -1, group = -1;
    private void finishGroup() {
        if (group < 0 || last == null) return;
        ByteBuffer b = last.data;
        int length = b.position() - group;
        if (previousGroup >= 0 && length >= 60 && group - previousGroup == length) {
            for (int i = 20; i < length; i += 20) {
                if (b.getLong(previousGroup + i) != b.getLong(group + i)
                        || b.getInt(previousGroup + i + 8) != b.getInt(group + i + 8)) {
                    previousGroup = group;
                    return;
                }
            }
            System.arraycopy(b.array(), group, b.array(), previousGroup, length);
            b.position(group);
            records -= length / 20;
            last.records -= length / 20;
        } else previousGroup = group;
    }

    // Keep full precision during normal input, including historical samples.
    // If the guest stops reading, a long drag should not queue seconds of stale
    // coordinates ahead of the release. A shared timestamp, another finger or
    // any intervening event ends the run. Stylus pressure and trackpads stay exact.
    void touchMove(long nanos, int magic, int finger, int phase, float x, float y) {
        if (records >= BACKLOG && motion >= 0 && last != null && nanos > sampleTime) {
            ByteBuffer b = last.data;
            if (b.getInt(motion) == magic && b.getInt(motion + 4) == finger
                    && b.getInt(motion + 8) == phase) {
                b.putLong(motion - 16, nanos);
                b.putFloat(motion + 12, x);
                b.putFloat(motion + 16, y);
                sampleTime = nanos;
                return;
            }
        }
        boolean stamped = nanos > 0 && nanos != sampleTime;
        if (stamped && nanos > sampleTime && records >= BACKLOG) finishGroup();
        int prev = previousGroup, active = group;
        Batch tail = last;
        ByteBuffer b = sample(nanos, magic);
        if (stamped) motion = b.position() - 4;
        if (records >= BACKLOG && nanos > 0) {
            if (tail == last) previousGroup = prev;
            if (stamped) group = b.position() - 24;
            else if (tail == last) group = active;
        }
        b.putInt(finger).putInt(phase).putFloat(x).putFloat(y);
    }

    void mouse(long nanos, int magic, int slot, int buttons, float dx, float dy, float sx, float sy) {
        // Preserve normal sample cadence. Under backpressure only combine adjacent
        // travel, never cross another device, button edge, wheel or shared IDTM.
        boolean travel = sx == 0 && sy == 0 && (dx != 0 || dy != 0);
        if (travel && records >= BACKLOG && motion >= 0 && last != null) {
            ByteBuffer b = last.data;
            if (b.getInt(motion) == magic && b.getInt(motion + 4) == slot && b.getInt(motion + 8) == buttons) {
                b.putLong(motion - 16, nanos);
                b.putFloat(motion + 12, b.getFloat(motion + 12) + dx);
                b.putFloat(motion + 16, b.getFloat(motion + 16) + dy);
                sampleTime = nanos;
                return;
            }
        }
        boolean stamped = nanos != sampleTime;
        ByteBuffer b = sample(nanos, magic);
        if (travel && stamped) motion = b.position() - 4;
        b.putInt(slot).putInt(buttons).putFloat(dx).putFloat(dy).putFloat(sx).putFloat(sy).putInt(0);
    }

    /** Count wire records, including timestamps, for the sensor backlog limit. */
    int size() { return records; }

    // Another queue wrote to the same stream. Its timestamp is now in effect.
    void requireTime() { sampleTime = Long.MIN_VALUE; previousGroup = group = motion = -1; }

    void add(byte[] packet) {
        reserve(packet.length).put(packet);
    }

    /**
     * A Mac character's key records, including its Option release. It is a write of its own:
     * WebKit forwards key events asynchronously, so finish the chord before anything follows.
     */
    void text(byte[] payload, boolean chord) {
        Batch batch = append();
        batch.text = chord ? PanelOutbox.Text.CHORD : PanelOutbox.Text.KEY;
        batch.data.put(payload);
        ++batch.records;
        ++records;
        ++textPending;
        motion = -1;
    }

    int textPending() { return textPending; }

    PanelOutbox.Text nextText() { return first == null ? PanelOutbox.Text.NONE : first.text; }

    /** Drop queued characters. Keep every other record, such as a hardware key-up. */
    void cancelText() {
        if (textPending == 0) return;
        Batch kept = null;
        for (Batch b = first; b != null;) {
            Batch next = b.next;
            if (b.text == PanelOutbox.Text.NONE) {
                kept = b;
            } else {
                if (kept == null) first = next;
                else kept.next = next;
                records -= b.records;
                b.next = null;
                recycle(b);
            }
            b = next;
        }
        last = kept;
        textPending = 0;
    }

    /** Append the payload immediately, before releasing the lock. */
    ByteBuffer sample(long nanos, int magic) {
        if (nanos != sampleTime) time(nanos);
        return packet(magic);
    }

    ByteBuffer packet(int magic) {
        return reserve(MAX_SAMPLE).putInt(magic);
    }

    private void time(long nanos) {
        // Keep IDTM and its sample in the same socket write even at a batch boundary.
        reserve(20 + MAX_SAMPLE).putInt(TIME).putLong(nanos).putLong(0);
        sampleTime = nanos;
    }

    private ByteBuffer reserve(int bytes) {
        previousGroup = group = motion = -1;
        if (last == null || last.text != PanelOutbox.Text.NONE || last.data.remaining() < bytes) append();
        ++records;
        ++last.records;
        return last.data;
    }

    private Batch append() {
        previousGroup = group = -1;
        Batch batch;
        if (available == 0) {
            batch = new Batch();
        } else {
            batch = free[--available];
            free[available] = null;
        }
        if (last == null) first = batch;
        else last.next = batch;
        last = batch;
        return batch;
    }

    Batch removeFirst() {
        Batch batch = first;
        first = batch.next;
        if (first == null) {
            last = null;
            previousGroup = group = motion = -1;
        }
        batch.next = null;
        records -= batch.records;
        if (batch.text != PanelOutbox.Text.NONE) --textPending;
        return batch;
    }

    void recycle(Batch batch) {
        if (available == free.length) return;
        batch.data.clear();
        batch.records = 0;
        batch.text = PanelOutbox.Text.NONE;
        free[available++] = batch;
    }

    void clear() {
        first = last = null;
        previousGroup = group = motion = -1;
        records = 0;
        textPending = 0;
        sampleTime = 0;  // a new server has no time for the samples yet
    }
}
