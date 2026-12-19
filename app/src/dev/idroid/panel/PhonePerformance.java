// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.List;

/** Policy for hardware-rendered phones. Android owns the physical mode and CPU masks. */
final class PhonePerformance {
    static final long COOL_MS = 15_000;
    private int heatLimit;
    private long releaseAt;

    // Android PowerManager thermal levels MODERATE and SEVERE. Reduce immediately.
    // Hold the 60 Hz ceiling through a cooling interval to avoid switching modes
    // repeatedly near the thermal threshold. No periodic sensor polling.
    int thermalLimit(int status, long now) {
        if (status >= 2) {
            heatLimit = status >= 3 ? 30 : 60;
            releaseAt = 0;
        } else if (heatLimit != 0) {
            heatLimit = 60;
            if (releaseAt == 0) releaseAt = now + COOL_MS;
            if (now >= releaseAt) {
                heatLimit = 0;
                releaseAt = 0;
            }
        }
        return heatLimit;
    }

    long coolingDelay(long now) { return Math.max(0, releaseAt - now); }

    static int cap(int guest, int limit) {
        return limit > 0 ? Math.min(guest, limit) : guest;
    }

    static float candidate(float best, float rate, float peak) {
        if (rate < 10 || rate > 240 || !Float.isFinite(rate)) return best;
        return peak > 0 && rate > peak + 0.5f ? best : Math.max(best, rate);
    }

    // Only the 120 Hz hardware path opts into deadline feedback and short
    // touch boosts. Slow modes, overrides and a CPU compositor keep their policy.
    static void tune(List<String> cmd, List<String> gpu, List<String> overrides,
                     int sdk, boolean constrained) {
        int i = gpu.indexOf("--refresh");
        if (sdk < 33 || i < 0 || i + 1 >= gpu.size() || !"120".equals(gpu.get(i + 1))
                || overrides.contains("--refresh") || overrides.contains("--no-frame-pace")
                || overrides.contains("--glass-lead") || gpu.contains("backboardd")
                || gpu.contains("--gpu-only")) return;
        if (!overrides.contains("--adaptive-phase")) cmd.add("--adaptive-phase");
        if (!constrained && !overrides.contains("--home-cores")) cmd.add("--home-cores");
    }

    // Android reserves different amounts for the camera and GPU on each model.
    // Use actual MemTotal and the system's low-memory threshold at admission.
    static boolean lowMemory(long total, long available, long threshold, boolean low) {
        long mib = 1L << 20;
        long reserve = total > 9L * 1024 * mib ? 1536 * mib : 1280 * mib;
        return low || (total > 0 && available >= 0
                && (available < reserve || available - threshold < 384 * mib));
    }
}
