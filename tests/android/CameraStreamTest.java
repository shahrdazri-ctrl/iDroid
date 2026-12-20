// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Arrays;

public final class CameraStreamTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void recovery() {
        CameraStream stream = new CameraStream();
        stream.opening(900);
        check(stream.nextTimeout(1000) == 5400 && stream.nextTimeout(6400) == 0, "silent configuration");
        check(stream.failed(false) == 300 && stream.profile == CameraStream.DEFAULT, "busy lens");
        check(stream.failed(true) == 600 && stream.profile == CameraStream.SINGLE, "drop second reader");
        check(stream.useWideZoom(), "retain wide zoom for one-stream trial");
        check(stream.failed(true) == 1200 && stream.profile == CameraStream.SMALL, "lower resolution");
        check(!stream.useWideZoom(), "drop rejected zoom on fallback");
        check(stream.failed(true) == 2400 && stream.profile == CameraStream.VGA, "VGA");
        check(stream.failed(true) == 4800 && stream.failed(true) == -1, "bounded retries");
        check(stream.availabilityDelay(4600) == 4600, "busy camera released during cooldown");
        check(stream.availabilityDelay(3200) < 0, "ignore own repeated closes");
        check(stream.availabilityDelay(0) == 0, "late external release");
        stream.opening(10000);
        stream.preview(11000);
        check(stream.ready() && stream.nextTimeout(14000) == 0, "stalled preview");
        stream.received(14000);
        check(stream.nextTimeout(14100) == 2900, "slow socket with healthy reader");
        check(stream.failed(true) < 0, "one frame cannot cause a retry loop");
        stream.resume();
        check(stream.availabilityDelay(100) == 100, "foreground availability budget");
        stream.opening(16000);
        check(!stream.ready() && stream.failed(false) == 300, "foreground retries");
        stream.opening(20000);
        for (int i = 0; i < 15; i++) stream.preview(21000 + i * 33);
        check(stream.failed(false) == 300, "working stream earns a fresh retry budget");
        check(stream.availabilityDelay(50) == 50, "working stream resets availability budget");
    }

    private static void blockedReader() {
        CameraStream stream = new CameraStream();
        stream.queued(); // preview
        stream.queued(); // still
        check(stream.deferOpen(), "watchdog waits for guest");
        for (int i = 0; i < 3; i++) {
            stream.resume();
            check(stream.deferOpen(), "foreground must not bypass a blocked socket");
        }
        check(!stream.written(), "pending still prevents reopen");
        check(!new CameraStream().deferOpen(), "a different lens has a different socket");
        check(stream.written(), "exactly one reopen on drain");
        check(!stream.deferOpen(), "new session may proceed");
        stream.queued();
        check(!stream.written(), "normal delivery does not restart the camera");
        stream.preview(100);
        check(!stream.trimStill(), "full resolution without pressure");
    }

    private static void memoryPressure() {
        CameraStream stream = new CameraStream();
        stream.opening(100);
        stream.requestTrim();
        check(!stream.trimStill(), "do not restart during setup");
        stream.preview(200);
        stream.shutter();
        check(!stream.trimStill(), "keep queued shutter");
        stream.submitted(220);
        check(!stream.trimStill(), "keep in-flight shutter");
        stream.queued();
        stream.delivered();
        check(!stream.trimStill(), "wait for socket transfer");
        check(!stream.written(), "no earlier restart requested");
        check(stream.trimStill() && stream.profile == CameraStream.SINGLE, "retire second reader");
        check(!stream.trimStill(), "no repeated restarts");
        stream.opening(300);
        stream.shutter();
        stream.preview(350);
        check(stream.wantsShot(), "shutter during low-memory restart");
    }

    private static void shutters() {
        CameraStream stream = new CameraStream();
        stream.shutter();
        stream.shutter();
        stream.opening(100);
        check(stream.wantsShot() && !stream.ready(), "early shutter");
        stream.preview(200);
        stream.submitted(205);
        check(!stream.wantsShot(), "one hardware shot at a time");
        stream.preview(3000);
        check(stream.nextTimeout(5205) == 0, "missing still even with live preview");
        stream.failed(true);
        stream.opening(5500);
        stream.preview(5700);
        check(stream.wantsShot(), "recover interrupted still");
        stream.delivered();
        check(stream.wantsShot(), "second shutter");
        stream.delivered();
        check(!stream.wantsShot(), "burst complete");
    }

    private static void timestamps() {
        CameraStream stream = new CameraStream();
        check(stream.timestamp(0, 100) == 100, "unavailable clock");
        check(stream.timestamp(500, 600) == 500, "camera clock");
        check(stream.timestamp(500, 630) == 530, "duplicate");
        check(stream.timestamp(533, 700) == 563, "keep cadence");
        stream.opening(100);
        check(stream.timestamp(10, 900) == 763 && stream.timestamp(43, 933) == 796, "clock reset");
        check(stream.timestamp(50000000000L, 966) == 829, "forward jump");
    }

    private static void privacy() {
        int n = 640 * 480;
        byte[] black = new byte[9 + n*3/2];
        Arrays.fill(black, 9+n, black.length, (byte)128);
        for (int y : new int[]{0, 16}) {
            CameraStream stream = new CameraStream();
            Arrays.fill(black, 9, n+9, (byte)y);
            for (int i = 0; i < 59; i++) check(!stream.warnBlack(black, 9, n), "early black warning");
            black[9+n/2]++;
            check(!stream.warnBlack(black, 9, n), "dark subject");
            black[9+n/2]--;
            for (int i = 0; i < 59; i++) check(!stream.warnBlack(black, 9, n), "reset warning");
            check(stream.warnBlack(black, 9, n), "persistent black");
            check(!stream.warnBlack(black, 9, n), "one warning per connection");
            check(stream.blackInput(), "black input reported");
            black[9+n/2]++;
            check(!stream.warnBlack(black, 9, n) && !stream.blackInput(), "camera access restored");
            black[9+n/2]--;
            for (int i = 0; i < 60; i++) check(!stream.warnBlack(black, 9, n), "suppress repeat notice");
            check(stream.blackInput(), "second black period still visible in diagnostics");
            check(stream.profile == CameraStream.DEFAULT, "no lens changes for black");
        }
    }

    private static void scale() {
        byte[] frame = new byte[9 + 24];
        for (int i = 0; i < frame.length; i++) frame[i] = (byte)i;
        check(Arrays.equals(frame, new CameraScale(4,4,4,4,9).fit(frame,9)), "identity");
        CameraScale twice = new CameraScale(4,4,8,8,9);
        byte[] out = twice.fit(frame,9);
        check(out.length == 105 && out[8] == 8 && out[9] == 9 && out[10] == 9 &&
                out[11] == 10 && out[72] == 24, "luma, header and size");
        check(out[73] == 25 && out[74] == 26 && out[75] == 25 && out[76] == 26 &&
                out[103] == 31 && out[104] == 32, "CbCr pairs");
        check(out == twice.fit(frame,9), "reuse allocation");
        byte[] wide = new byte[8*4*3/2];
        for (int i = 0; i < wide.length; i++) wide[i] = (byte)i;
        out = new CameraScale(8,4,4,4,0).fit(wide,0);
        check(out[0] == 2 && out[15] == 29 && out[16] == 34 && out[23] == 45, "centered 4:3 crop");
    }

    public static void main(String[] args) {
        recovery();
        shutters();
        blockedReader();
        memoryPressure();
        timestamps();
        privacy();
        scale();
        System.out.println("CameraStreamTest OK");
    }
}
