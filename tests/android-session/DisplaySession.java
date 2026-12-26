// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.widget.FrameLayout;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Check the signed APK's display listener across real SurfaceView recreation on the test AVD. */
final class DisplaySession {
    private static native int connectDisplay();
    private static native boolean prepare(int fd);
    private static native boolean present(int fd, int sequence);
    private static native String nextEvent(int fd);

    private final FrameLayout parent;
    private final PanelView view;
    private final PanelLink link;

    private DisplaySession(Activity activity) {
        parent = new FrameLayout(activity);
        activity.setContentView(parent);
        view = new PanelView(activity);
        // Supply the panel's normal ready callbacks without starting a firmware session.
        link = new PanelLink(view, activity, new Gamepad(new Handler(Looper.getMainLooper())));
        view.setLink(link);
        view.onConnection(link, 1);
        view.onReady(true, 1);
        attach();
    }

    private void attach() {
        parent.addView(view, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    private void detach() {
        parent.removeView(view);
    }

    private final Set<String> late = new HashSet<>();

    private void expect(int fd, String... required) {
        Set<String> pending = new HashSet<>(Arrays.asList(required));
        long deadline = SystemClock.elapsedRealtime() + 10000;
        while (!pending.isEmpty()) {
            String event = nextEvent(fd);
            if (event == null || SystemClock.elapsedRealtime() >= deadline)
                throw new AssertionError("Missing display events " + pending);
            if (event.equals("timing") || late.remove(event)) continue;
            if (!pending.remove(event)) throw new AssertionError("Unexpected display event " + event);
        }
    }

    private void exercise(Instrumentation runner) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8000;
        int fd;
        while ((fd = connectDisplay()) < 0) {
            if (SystemClock.elapsedRealtime() >= deadline) throw new AssertionError("No display listener");
            SystemClock.sleep(40);
        }
        try (ParcelFileDescriptor channel = ParcelFileDescriptor.adoptFd(fd)) {
            if (!prepare(channel.getFd())) throw new AssertionError("Could not supply display buffers");
            for (int cycle = 0; cycle < 4; cycle++) {
                if (cycle != 0) runner.runOnMainSync(this::attach);
                expect(fd, "visible");
                int first = 2 * cycle + 1, second = first + 1;
                long before = DisplayLink.frames();
                if (!present(fd, first)) throw new AssertionError("First frame rejected");
                expect(fd, "shown " + first);
                runner.waitForIdleSync();
                if (DisplayLink.frames() <= before || !DisplayLink.onScreen(view))
                    throw new AssertionError("New layer did not show a frame");
                if (!present(fd, second)) throw new AssertionError("Replacement frame rejected");
                if ((cycle & 1) == 0) {
                    expect(fd, "shown " + second, "released " + first);
                    runner.runOnMainSync(this::detach);
                    expect(fd, "hidden", "released " + second);
                } else {
                    // Destroy the surface while the replacement may still be in flight.
                    // Both buffers have to come back even when one never reaches the glass.
                    runner.runOnMainSync(this::detach);
                    late.add("shown " + second);
                    expect(fd, "hidden", "released " + first, "released " + second);
                }
                if (DisplayLink.onScreen(view)) throw new AssertionError("Detached layer still visible");
            }
        }
    }

    static void verify(Instrumentation runner, Activity activity) throws Exception {
        System.loadLibrary("displayfeed");
        DisplaySession[] instance = new DisplaySession[1];
        runner.runOnMainSync(() -> instance[0] = new DisplaySession(activity));
        try {
            instance[0].exercise(runner);
        } finally {
            runner.runOnMainSync(() -> {
                DisplaySession session = instance[0];
                session.detach();
                session.view.onConnection(session.link, 0);
                session.view.setLink(null);
                session.link.stop();
            });
        }
    }
}
