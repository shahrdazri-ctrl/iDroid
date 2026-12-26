// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.concurrent.Executor;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** A phone's periodic media-volume read. Keep binder calls off the panel thread. */
final class VolumePoll {
    private final Executor worker, ui;
    private final IntSupplier read;
    private final IntConsumer apply;
    private boolean connected, pending;
    private long generation;

    VolumePoll(Executor worker, Executor ui, IntSupplier read, IntConsumer apply) {
        this.worker = worker;
        this.ui = ui;
        this.read = read;
        this.apply = apply;
    }

    // The reader publishes a new connection only after settling whose
    // volume to use. A route change or a guest record retires old samples.
    synchronized void connected(boolean value) {
        connected = value;
        generation++;
    }

    synchronized void changed() { generation++; }

    void request() {
        long ticket;
        synchronized (this) {
            if (!connected || pending) return;
            pending = true;
            ticket = generation;
        }
        worker.execute(() -> sample(ticket));
    }

    private void sample(long ticket) {
        synchronized (this) {
            if (generation != ticket) {
                pending = false;
                return;
            }
        }
        int step;
        try {
            step = read.getAsInt();
        } catch (RuntimeException unavailable) {
            // A routing change can temporarily leave the service unavailable.
            synchronized (this) { pending = false; }
            return;
        }
        ui.execute(() -> {
            synchronized (this) {
                pending = false;
                // Serialize publication with changed() on the link reader.
                // Only the UI callback that queues a step runs under the
                // lock. Neither the volume read nor guest audio I/O does.
                if (generation == ticket && step >= 0) apply.accept(step);
            }
        });
    }
}
