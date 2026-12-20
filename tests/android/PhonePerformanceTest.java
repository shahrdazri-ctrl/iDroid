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
                Arrays.asList(overrides), sdk, busy);
        return command;
    }

    public static void main(String[] args) {
        check(flags("120", 33, false).equals(Arrays.asList("--adaptive-phase", "--home-cores")), "120 Hz");
        check(flags("120", 36, true).equals(Collections.singletonList("--adaptive-phase")), "power saver");
        check(flags("120", 32, false).isEmpty() && flags("60", 33, false).isEmpty(), "fallback");
        for (String override : Arrays.asList("--refresh", "--glass-lead", "--no-frame-pace"))
            check(flags("120", 36, false, override).isEmpty(), override);
        check(flags("120", 36, false, "--home-cores", "--adaptive-phase").isEmpty(), "duplicate");
        for (String compositor : Arrays.asList("backboardd", "--gpu-only")) {
            List<String> cmd = new ArrayList<>();
            PhonePerformance.tune(cmd, Arrays.asList("--refresh", "120", compositor),
                    Collections.emptyList(), 36, false);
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
        check(PhonePerformance.compileWorkers(7400*mib, false) == 3
                && PhonePerformance.compileWorkers(11000*mib, false) == 4
                && PhonePerformance.compileWorkers(11000*mib, true) == 2
                && PhonePerformance.compileWorkers(0, false) == 2, "compile concurrency bounds");
        System.out.println("PhonePerformanceTest OK");
    }
}
