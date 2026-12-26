// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class VolumePollTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    public static void main(String[] args) throws Exception {
        ArrayDeque<Runnable> worker = new ArrayDeque<>(), ui = new ArrayDeque<>();
        List<Integer> values = new ArrayList<>();
        int[] calls = {0};
        VolumePoll poll = new VolumePoll(worker::add, ui::add, () -> {
            if (++calls[0] == 3) throw new IllegalStateException("no audio service");
            return calls[0];
        }, values::add);
        for (int i = 0; i < 60; i++) poll.request();
        check(worker.isEmpty(), "no media reads during startup");
        poll.connected(true);
        for (int i = 0; i < 20; i++) poll.request();
        check(worker.size() == 1 && calls[0] == 0, "one queued worker, no read on UI");
        poll.changed();
        worker.remove().run();
        check(calls[0] == 0 && ui.isEmpty(), "skip a queued sample from a previous route");
        poll.request();
        worker.remove().run();
        poll.request();
        check(values.isEmpty() && worker.isEmpty(), "wait for publication before sampling again");
        ui.remove().run();
        check(values.equals(Arrays.asList(1)), "one current reading");
        poll.request();
        worker.remove().run();
        poll.connected(false);
        poll.connected(true);
        ui.remove().run();
        check(values.size() == 1, "discard a sample across reconnect");
        poll.request();
        worker.remove().run();
        check(ui.isEmpty(), "failed read cannot change volume");
        poll.request();
        worker.remove().run();
        ui.remove().run();
        check(values.equals(Arrays.asList(1, 4)), "next poll recovers");

        // Hold an actual worker while a newer guest volume arrives.
        CountDownLatch reading = new CountDownLatch(1), resume = new CountDownLatch(1);
        VolumePoll delayed = new VolumePoll(worker::add, ui::add, () -> {
            reading.countDown();
            try {
                if (!resume.await(4, TimeUnit.SECONDS)) throw new AssertionError("blocked change");
            } catch (InterruptedException e) { throw new AssertionError(e); }
            return 10;
        }, values::add);
        delayed.connected(true);
        delayed.request();
        Thread thread = new Thread(worker.remove());
        thread.start();
        check(reading.await(3, TimeUnit.SECONDS), "reader never started");
        delayed.changed();
        delayed.request();
        resume.countDown();
        thread.join(5000);
        check(!thread.isAlive() && worker.isEmpty(), "single outstanding read");
        ui.remove().run();
        check(values.size() == 2, "old volume must not replace guest's new level");
        System.out.println("VolumePollTest: ok");
    }
}
