// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** One byte per guest check, in order: en0, DNS, HTTPS. Older helpers stop at a failed lookup. */
final class NetworkReport {
    // 'A', presence of AuthenticationServicesAgent, two LaunchServices
    // registrations, then four parallel, unauthenticated HTTPS results.
    static final int APPLE_SIZE = 8;

    static boolean appleComplete(byte[] codes, int n) {
        return n == APPLE_SIZE || (n > 0 && codes[0] != 'A');
    }

    static String appleStages(String codes) {
        if (!codes.matches("A[+-][+?-]{2}[+HDNRST-]{0,4}")) return null;
        // The caller waits for the deadline. A missing reply cannot imply
        // successful connectivity, even if Android reports a validated link.
        return codes.substring(1) + "TTTT".substring(codes.length() - 4);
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
