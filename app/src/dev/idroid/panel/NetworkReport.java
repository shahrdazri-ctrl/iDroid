// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** One byte per guest check, in order: en0, DNS, HTTPS. Older helpers stop at a failed lookup. */
final class NetworkReport {
    // 'A': three local prerequisites and four HTTPS results. 'V' adds
    // the public TestFlight record, NWPath and SCNetworkReachability.
    static final int APPLE_SIZE = 16;

    static boolean appleComplete(byte[] codes, int n) {
        if (n <= 0) return false;
        return codes[0] == 'V' ? n >= APPLE_SIZE : codes[0] != 'A' || n >= 8;
    }

    static String appleStages(String codes) {
        if (codes.startsWith("V") && codes.length() >= 4 && codes.length() <= APPLE_SIZE) {
            String complete = codes + "V???TTTTT???????".substring(codes.length());
            if (!complete.matches("V[+-][+?-]{2}[+HDNRST-]{5}[+?-]{4}[+?C-]{3}")) return null;
            return complete.substring(1);
        }
        if (!codes.matches("A[+-][+?-]{2}[+HDNRST-]{0,4}")) return null;
        // The caller waits for the deadline. A missing reply cannot imply
        // successful connectivity, even if Android reports a validated link.
        return codes.substring(1) + "TTTT".substring(codes.length() - 4);
    }

    static boolean routeIssue(String stages) {
        if (stages.length() != APPLE_SIZE - 1) return false;
        // Lack of one address family is normal. Compare the default path,
        // DNS, default route and both public names, never the IP versions.
        for (int i : new int[]{8, 11, 12, 13, 14}) {
            char code = stages.charAt(i);
            if (code == '-' || code == 'C') return true;
        }
        return false;
    }

    static boolean complete(byte[] codes, int n) {
        return n == 3 || (n == 2 && (codes[1] == '-' || codes[1] == 'T')) || (n == 1 && codes[0] == 'B');
    }

    // After the deadline only the unfinished stage timed out. Never infer a pass from Android.
    static String stages(String codes) {
        if (!codes.matches("[+-](?:[-T]|[+D][+HTS-]?)?")) return null;
        if (codes.length() == 1) return codes + "T?";
        boolean lookupFailed = codes.charAt(1) == 'D';
        if (codes.length() == 2) codes += lookupFailed || codes.charAt(1) == '+' ? "T" : "?";
        return codes.replace('D', '-');
    }
}
