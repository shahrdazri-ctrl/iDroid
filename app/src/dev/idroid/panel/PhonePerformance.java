// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.List;

/** Policy for hardware-rendered phones. Android owns the physical mode and CPU masks. */
final class PhonePerformance {
    // Google Play's supported_devices.csv lists the Galaxy S23 Ultra
    // under the carrier model in both Device and Model in Japan.
    private static boolean carrierUltra(String name) {
        return "SC-52D".equalsIgnoreCase(name) || "SCG20".equalsIgnoreCase(name);
    }

    static boolean isS23Ultra(String maker, String model, String device) {
        return "samsung".equalsIgnoreCase(maker) && ("dm3q".equalsIgnoreCase(device)
                || carrierUltra(model) || carrierUltra(device)
                || (model != null && model.regionMatches(true, 0, "SM-S918", 0, 7)));
    }

    static final long COOL_MS = 15_000;
    static final long MEMORY_SAMPLE_MS = 5000;
    private static final long MIB = 1L << 20;
    private int heatLimit;
    private boolean memoryLimited;
    private int lowSamples, goodSamples;
    private long releaseAt, forecastUntil;

    // PowerManager forecasts are process-wide and rate limited. Only one worker
    // samples across activity replacements. Back off on phones without a sensor.
    static final class ForecastClock {
        private long next;

        boolean due(long now) { return now >= next; }

        void sampled(long now, float value) {
            next = now + (validForecast(value) ? 10_000 : 60_000);
        }
    }

    static boolean validForecast(float value) {
        return Float.isFinite(value) && value >= 0;
    }

    // A value of 1 predicts Android's SEVERE threshold. Trim 120 Hz work
    // a little before it, with a dead band for noise. Never infer a severe
    // status from a forecast. If readings stop, fall back to status callbacks.
    void forecast(float value, long now) {
        if (!validForecast(value)) return;
        boolean hot = value >= 0.90f || (now < forecastUntil && value >= 0.80f);
        forecastUntil = hot ? now + 30_000 : 0;
    }

    boolean forecastLimited(long now) { return now < forecastUntil; }

    // Android PowerManager thermal levels MODERATE and SEVERE. Reduce immediately.
    // Hold the 60 Hz ceiling through a cooling interval to avoid switching modes
    // repeatedly near the thermal threshold.
    int thermalLimit(int status, long now) {
        if (status >= 2 || forecastLimited(now)) {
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

    static float peak(float reported, int limit, boolean saver) {
        // Vendor settings may contain sentinels such as 1 instead of a rate.
        float peak = Float.isFinite(reported) && reported >= 10 ? reported : 0;
        if (limit == 120 && (peak == 0 || peak > limit)) peak = limit;
        if (saver) peak = Math.min(peak == 0 ? 60 : peak, 60);
        return peak;
    }

    static float candidate(float best, float rate, float peak) {
        if (rate < 10 || rate > 240 || !Float.isFinite(rate)) return best;
        return peak > 0 && rate > peak + 0.5f ? best : Math.max(best, rate);
    }

    // Only the 120 Hz hardware path opts into deadline feedback and short
    // touch boosts. Slow modes, overrides and a CPU compositor keep their policy.
    static void tune(List<String> cmd, List<String> gpu, List<String> overrides,
                     int sdk, boolean constrained, boolean boost) {
        int i = gpu.indexOf("--refresh");
        if (sdk < 33 || i < 0 || i + 1 >= gpu.size() || !"120".equals(gpu.get(i + 1))
                || overrides.contains("--refresh") || overrides.contains("--no-frame-pace")
                || overrides.contains("--glass-lead") || gpu.contains("backboardd")
                || gpu.contains("--gpu-only")) return;
        if (!overrides.contains("--adaptive-phase")) cmd.add("--adaptive-phase");
        if (boost && !constrained && !overrides.contains("--home-cores")) cmd.add("--home-cores");
    }

    // Android reserves different amounts for the camera and GPU on each model.
    // Use actual MemTotal and the system's low-memory threshold at admission.
    static boolean lowMemory(long total, long available, long threshold, boolean low) {
        long reserve = total > 9L * 1024 * MIB ? 1536 * MIB : 1280 * MIB;
        return low || (total > 0 && available >= 0
                && (available < reserve || available - threshold < 384 * MIB));
    }

    // Use the same memory sample for replay and foreground compilation.
    // The pool needs two workers to make progress when a slow pipeline
    // occupies one. Keep another core free on smaller phones during boot.
    enum GpuStart {
        LIMITED(2, true), COMPACT(3, false), FULL(4, false);

        final int workers;
        final boolean deferReplay;
        GpuStart(int workers, boolean deferReplay) {
            this.workers = workers;
            this.deferReplay = deferReplay;
        }
    }

    static GpuStart gpuStart(long total, long available, long threshold, boolean low) {
        if (total <= 0 || available < 0 || threshold < 0 || lowMemory(total, available, threshold, low))
            return GpuStart.LIMITED;
        return total <= 9L * 1024 * MIB ? GpuStart.COMPACT : GpuStart.FULL;
    }

    // A large foreground app may use several GiB well after boot. React to
    // Android warnings immediately, but ignore one transient asset upload.
    // Require three consecutive readings with 256 MiB of extra headroom
    // before restoring high refresh and the short input boost.
    boolean sampleMemory(long total, long available, long threshold, boolean low) {
        if (!low && (total <= 0 || available < 0 || threshold < 0)) {
            goodSamples = lowSamples = 0;
            return memoryLimited;
        }
        if (low || available - threshold < 128 * MIB) {
            lowSamples = goodSamples = 0;
            memoryLimited = true;
        } else if (lowMemory(total, available, threshold, false)) {
            goodSamples = 0;
            if (!memoryLimited && ++lowSamples >= 2) memoryLimited = true;
        } else {
            lowSamples = 0;
            if (lowMemory(total, available - 256 * MIB, threshold, false)) goodSamples = 0;
            else if (memoryLimited && ++goodSamples >= 3) memoryLimited = false;
        }
        return memoryLimited;
    }

    // Confirm a first low reading at the next one-second panel tick. Keep
    // the normal cadence for recovery, including all three healthy samples.
    long memoryDelay() {
        return !memoryLimited && lowSamples == 1 ? 1000 : MEMORY_SAMPLE_MS;
    }

    int runtimeLimit(int thermal, boolean saver, long now) {
        int limit = thermalLimit(thermal, now);
        return limit == 0 && (saver || memoryLimited) ? 60 : limit;
    }
}
