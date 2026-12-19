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
        System.out.println("PhonePerformanceTest OK");
    }
}
