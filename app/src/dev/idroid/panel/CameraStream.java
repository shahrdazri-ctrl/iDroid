// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** One guest camera connection. Mutated only on the Camera2 callback thread. */
final class CameraStream {
    static final int DEFAULT = 0, SINGLE = 1, SMALL = 2, VGA = 3;
    private static final long START_MS = 5500, FRAME_MS = 3000, SHOT_MS = 5000;
    private static final int MAX_RETRIES = 5;
    private int failures, stableFrames;
    private long previewDue, stillDue;
    private int pending;
    private long lastTimestamp;
    private int blackFrames;
    private boolean warned, deferredAvailability;
    int profile;

    // Preview and still callbacks can each have a frame on the same writer.
    // A camera teardown retires ImageReaders, but it cannot retire bytes
    // already queued on this connection. Coalesce all reopen requests until
    // the last queued frame has been written.
    private int queuedWrites;
    private boolean reopenOnDrain;

    void queued() { queuedWrites++; }

    boolean deferOpen() {
        if (queuedWrites == 0) return false;
        reopenOnDrain = true;
        return true;
    }

    boolean written() {
        if (--queuedWrites != 0 || !reopenOnDrain) return false;
        reopenOnDrain = false;
        return true;
    }

    void opening(long now) {
        previewDue = now + START_MS;
        stillDue = 0;
        stableFrames = blackFrames = 0;
    }

    void resume() {
        failures = 0;
        deferredAvailability = false;
    }

    // At the retry limit the camera may become free just before the cooldown
    // expires. Preserve that signal once. Closing our own camera can also
    // produce an availability event, so repeated early callbacks must stop.
    long availabilityDelay(long remaining) {
        if (remaining <= 0) return 0;
        if (deferredAvailability) return -1;
        deferredAvailability = true;
        return remaining;
    }

    boolean useWideZoom() { return profile < SMALL; }

    // A camera-busy notification is not evidence against the current geometry.
    // Configuration errors and silence get a simpler stream on the next attempt.
    long failed(boolean simplify) {
        if (simplify && profile < VGA) profile++;
        stillDue = 0;
        if (failures >= MAX_RETRIES) return -1;
        return 300L << failures++;
    }

    // When the consumer blocks, Camera2 can still be producing valid frames.
    // Reopening the hardware in that case would pile up full frames on the writer.
    void received(long now) { previewDue = now + FRAME_MS; }

    void preview(long now) {
        received(now);
        if (stableFrames < 15 && ++stableFrames == 15) resume();
    }

    long nextTimeout(long now) {
        return Math.max(0, (stillDue == 0 ? previewDue : Math.min(previewDue, stillDue)) - now);
    }

    // Remember shutters arriving before the camera is ready or during recovery.
    // Only one hardware still at a time. The next reader retries an interrupted shot.
    void shutter() { if (pending < Integer.MAX_VALUE) pending++; }
    private boolean trimRequested;
    void requestTrim() { trimRequested = true; }

    boolean trimStill() {
        if (!trimRequested || queuedWrites != 0 || pending != 0 || stillDue != 0
                || profile != DEFAULT || !ready()) return false;
        trimRequested = false;
        profile = SINGLE;
        return true;
    }
    boolean wantsShot() { return pending > 0 && stillDue == 0; }
    boolean ready() { return stableFrames > 0; }
    void submitted(long now) { stillDue = now + SHOT_MS; }
    void delivered() {
        if (pending > 0) pending--;
        stillDue = 0;
    }

    // Sensor timestamps may restart at zero after a HAL restart. Re-anchor only
    // at a discontinuity, preserving real spacing between subsequent frames.
    private long offset, lastClock;
    long timestamp(long sensor, long nowNanos) {
        long time = sensor > 0 ? sensor + offset : nowNanos;
        if (lastTimestamp != 0 && (time <= lastTimestamp || time - lastTimestamp > 5_000_000_000L)) {
            // Sensor timestamps may use elapsedRealtime (includes suspend)
            // while nanoTime does not. Use only a delta across clock changes.
            time = lastTimestamp + Math.max(1, nowNanos - lastClock);
            if (sensor > 0) offset = time - sensor;
        }
        lastClock = nowNanos;
        lastTimestamp = time;
        return time;
    }

    // Android's camera privacy switch can deliver constant black in a healthy
    // stream. Never restart or try another source to get around that switch.
    boolean blackInput() { return blackFrames >= 60; }

    boolean warnBlack(byte[] frame, int start, int pixels) {
        int y = frame[start] & 255;
        boolean black = y == 0 || y == 16;
        for (int i = 1; black && i < 32; ++i) {
            int luma = pixels * i / 32;
            int uv = start + pixels + (luma / 4) * 2;
            black = (frame[start + luma] & 255) == y && (frame[uv] & 255) == 128
                    && (frame[uv + 1] & 255) == 128;
        }
        blackFrames = black ? Math.min(60, blackFrames + 1) : 0;
        if (!blackInput() || warned) return false;
        warned = true;
        return true;
    }
}
