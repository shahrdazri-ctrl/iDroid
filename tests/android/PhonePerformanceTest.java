// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class PhonePerformanceTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static List<String> flags(String hz, int sdk, boolean busy, String... overrides) {
        List<String> command = new ArrayList<>();
        PhonePerformance.tune(command, Arrays.asList("--gpu", "@host", "--refresh", hz),
                Arrays.asList(overrides), sdk, busy, true);
        return command;
    }

    public static void main(String[] args) {
        for (String model : new String[]{"SC-52D", "SCG20", "SM-S9180", "SM-S918B", "SM-S918N",
                "SM-S918Q", "SM-S918U", "SM-S918U1", "SM-S918W", "SM-S918B/DS"}) {
            check(PhonePerformance.isS23Ultra("samsung", model, null), model);
            check(!PhonePerformance.isS23Ultra("other", model, model), "manufacturer " + model);
        }
        for (String device : new String[]{"dm3q", "sc-52d", "scg20"})
            check(PhonePerformance.isS23Ultra("Samsung", null, device), "device " + device);
        for (String other : new String[]{"SC-51D", "SCG19", "SC-52E", "SCG200", "dm2q", "SM-S928B", null})
            check(!PhonePerformance.isS23Ultra("samsung", other, other), "unrelated " + other);
        check(flags("120", 33, false).equals(Arrays.asList("--adaptive-phase", "--home-cores")), "120 Hz");
        check(flags("120", 36, true).equals(Collections.singletonList("--adaptive-phase")), "power saver");
        check(flags("120", 32, false).isEmpty() && flags("60", 33, false).isEmpty(), "fallback");
        for (String override : Arrays.asList("--refresh", "--glass-lead", "--no-frame-pace"))
            check(flags("120", 36, false, override).isEmpty(), override);
        check(flags("120", 36, false, "--home-cores", "--adaptive-phase").isEmpty(), "duplicate");
        List<String> boostOff = new ArrayList<>();
        PhonePerformance.tune(boostOff, Arrays.asList("--refresh", "120"), Collections.emptyList(), 36, false, false);
        check(boostOff.equals(Collections.singletonList("--adaptive-phase")), "boost off preserves pacing");
        for (String compositor : Arrays.asList("backboardd", "--gpu-only")) {
            List<String> cmd = new ArrayList<>();
            PhonePerformance.tune(cmd, Arrays.asList("--refresh", "120", compositor),
                    Collections.emptyList(), 36, false, true);
            check(cmd.isEmpty(), "software compositor");
        }
        check(PhonePerformance.peak(1, 120, false) == 120
                && PhonePerformance.peak(Float.NaN, 0, true) == 60
                && PhonePerformance.peak(1, 0, false) == 0
                && PhonePerformance.peak(59.94f, 120, false) == 59.94f
                && PhonePerformance.peak(120, 120, true) == 60, "peak settings and saver");
        check(PhonePerformance.candidate(60, 119.88f, 120) == 119.88f, "fractional display");
        check(PhonePerformance.candidate(60, 120, 60) == 60, "Android cap");
        check(PhonePerformance.candidate(90, 144, 120) == 90, "unsupported 120");
        check(PhonePerformance.candidate(90, Float.NaN, 0) == 90, "invalid mode");
        PhonePerformance.ForecastClock clock = new PhonePerformance.ForecastClock();
        check(clock.due(0), "first sample");
        clock.sampled(200, 0.72f);
        check(!clock.due(10199) && clock.due(10200), "10 seconds between calls");
        clock.sampled(10200, Float.NaN);
        check(!clock.due(70199) && clock.due(70200), "unsupported sensor backs off");
        PhonePerformance prediction = new PhonePerformance();
        for (float value : new float[]{Float.NaN, Float.POSITIVE_INFINITY, -1, 0, 0.89f}) {
            prediction.forecast(value, 0);
            check(prediction.runtimeLimit(0, false, 0) == 0, "cool or unsupported forecast");
        }
        prediction.forecast(0.90f, 1000);
        check(prediction.runtimeLimit(0, false, 1000) == 60, "anticipate severe throttling");
        check(prediction.runtimeLimit(3, false, 3000) == 30, "actual severity wins");
        prediction.forecast(0.81f, 11000);
        prediction.forecast(Float.NaN, 21000);
        check(prediction.runtimeLimit(0, false, 31000) == 60 && prediction.coolingDelay(31000) == 0,
                "hold within dead band across missing value");
        prediction.forecast(0.75f, 32000);
        check(prediction.runtimeLimit(0, false, 32000) == 60
                && prediction.runtimeLimit(0, false, 47000) == 0, "cool after sustained recovery");
        prediction.forecast(1.12f, 48000);
        check(prediction.runtimeLimit(0, false, 48000) == 60, "forecast alone never forces 30 Hz");
        check(!prediction.forecastLimited(78000) && prediction.runtimeLimit(0, false, 78000) == 60
                && prediction.runtimeLimit(0, false, 93000) == 0, "stale forecast expires");
        PhonePerformance p = new PhonePerformance();
        check(p.thermalLimit(0, 0) == 0 && p.thermalLimit(1, 50) == 0, "cool");
        check(p.thermalLimit(2, 100) == 60 && p.thermalLimit(3, 110) == 30, "throttle");
        check(p.thermalLimit(1, 200) == 60 && p.coolingDelay(210) == 14990, "cooldown");
        check(p.thermalLimit(2, 400) == 60 && p.coolingDelay(400) == 0, "reheat");
        check(p.thermalLimit(0, 500) == 60 && p.thermalLimit(0, 15499) == 60
                && p.thermalLimit(0, 15500) == 0, "recover");
        check(PhonePerformance.cap(30, 60) == 30 && PhonePerformance.cap(120, 0) == 120
                && PhonePerformance.cap(120, 60) == 60, "honor saved limit");
        long mib = 1L << 20;
        check(PhonePerformance.lowMemory(7500*mib, 1200*mib, 400*mib, false), "8 GB pressure");
        check(!PhonePerformance.lowMemory(7500*mib, 1400*mib, 400*mib, false), "8 GB normal");
        check(PhonePerformance.lowMemory(11000*mib, 1400*mib, 400*mib, false), "12 GB pressure");
        check(!PhonePerformance.lowMemory(11000*mib, 3000*mib, 900*mib, false), "12 GB normal");
        check(PhonePerformance.lowMemory(11000*mib, 1650*mib, 1400*mib, false), "near threshold");
        check(PhonePerformance.lowMemory(11000*mib, 3000*mib, 900*mib, true), "system warning");
        long total = 7500*mib, threshold = 400*mib;
        check(!p.sampleMemory(total, 1100*mib, threshold, false), "ignore temporary upload");
        check(p.memoryDelay() == 1000, "quick confirmation");
        check(!p.sampleMemory(total, 1800*mib, threshold, false), "normal after upload");
        check(p.memoryDelay() == 5000, "stop quick confirmation");
        check(!p.sampleMemory(total, 1200*mib, threshold, false)
                && p.sampleMemory(total, 1200*mib, threshold, false), "persistent pressure");
        check(p.memoryDelay() == 5000, "do not accelerate recovery");
        check(p.runtimeLimit(0, false, 20000) == 60 && p.runtimeLimit(3, false, 21000) == 30,
                "more restrictive thermal limit wins");
        check(p.sampleMemory(0, 0, 0, false), "failed sample holds state");
        for (int i=0; i<10; i++)
            check(p.sampleMemory(total, 1400*mib, threshold, false), "reserve hysteresis");
        check(p.sampleMemory(total, 1800*mib, threshold, false)
                && p.sampleMemory(total, 1800*mib, threshold, false)
                && !p.sampleMemory(total, 1800*mib, threshold, false), "sustained recovery");
        check(p.runtimeLimit(0, false, 24000) == 60 && p.runtimeLimit(0, false, 39000) == 0
                && p.runtimeLimit(0, true, 40000) == 60, "recover without overriding saver or heat");
        check(p.sampleMemory(11000*mib, 1450*mib, 1400*mib, false), "near kill threshold");
        PhonePerformance large = new PhonePerformance();
        check(!large.sampleMemory(11000*mib, 1500*mib, threshold, false)
                && large.sampleMemory(11000*mib, 1500*mib, threshold, false), "12 GB variant");
        check(new PhonePerformance().sampleMemory(0, 0, 0, true), "legacy low memory callback");
        check(large.sampleMemory(11000*mib, 2500*mib, threshold, false)
                && large.sampleMemory(11000*mib, 2500*mib, threshold, false)
                && large.sampleMemory(0, 0, 0, false)
                && large.sampleMemory(11000*mib, 2500*mib, threshold, false), "interrupted recovery");
        PhonePerformance.GpuStart small = PhonePerformance.gpuStart(7400*mib, 2200*mib, 512*mib, false);
        PhonePerformance.GpuStart larger = PhonePerformance.gpuStart(11000*mib, 2300*mib, 512*mib, false);
        check(small.workers == 3 && !small.deferReplay && larger.workers == 4 && !larger.deferReplay,
                "compile concurrency bounds and replay on healthy 8 GB and 12 GB profiles");
        for (PhonePerformance.GpuStart decision : Arrays.asList(
                PhonePerformance.gpuStart(7400*mib, 1279*mib, 512*mib, false),
                PhonePerformance.gpuStart(11000*mib, 1535*mib, 512*mib, false),
                PhonePerformance.gpuStart(11000*mib, 2000*mib, 1700*mib, false),
                PhonePerformance.gpuStart(7400*mib, 3500*mib, 768*mib, true),
                PhonePerformance.gpuStart(0, 2000*mib, 512*mib, false),
                PhonePerformance.gpuStart(7400*mib, -1, 512*mib, false),
                PhonePerformance.gpuStart(7400*mib, 3500*mib, -1, false)))
            check(decision.workers == 2 && decision.deferReplay, "one pressure decision for pool and replay");
        System.out.println("PhonePerformanceTest OK");
    }
}
