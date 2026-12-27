// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** One byte per guest check, in order: en0, DNS, HTTPS. Older helpers stop at a failed lookup. */
final class NetworkReport {
    // 'A': three local prerequisites and four HTTPS results. 'V' adds
    // the public TestFlight record, NWPath and SCNetworkReachability.
    // 'IXAC' includes the same 15 stages followed by four TLS handshakes.
    // 'IXAS' adds four store TLS results and two local hardware checks.
    static final int APPLE_PATH_STAGES = 15;
    static final int ACCOUNT_STAGES = APPLE_PATH_STAGES + 4;
    static final int STORE_STAGES = ACCOUNT_STAGES + 4;
    static final int APPLE_SIZE = 4 + STORE_STAGES + 2;

    static boolean appleComplete(byte[] codes, int n) {
        if (n <= 0) return false;
        if (codes[0] == 'I') return n >= 4 && n >= (codes[3] == 'S' ? APPLE_SIZE : 4 + ACCOUNT_STAGES);
        return codes[0] == 'V' ? n >= 1 + APPLE_PATH_STAGES : codes[0] != 'A' || n >= 8;
    }

    static String appleStages(String codes) {
        boolean store = codes.startsWith("IXAS");
        boolean tls = store || codes.startsWith("IXAC");
        if (tls || codes.startsWith("V")) {
            String stages = codes.substring(tls ? 4 : 1);
            String missing = "???TTTTT???????" + (tls ? "TTTT" : "") + (store ? "TTTT??" : "");
            if (stages.length() < 3 || stages.length() > missing.length()) return null;
            String complete = stages + missing.substring(stages.length());
            if (!complete.matches("[+-][+?-]{2}[+HDNRST-]{5}[+?-]{4}[+?C-]{3}" +
                    (tls ? "[+DST-]{4}" : "") + (store ? "[+DST-]{4}[+?-]{2}" : ""))) return null;
            return complete;
        }
        if (!codes.matches("A[+-][+?-]{2}[+HDNRST-]{0,4}")) return null;
        // The caller waits for the deadline. A missing reply cannot imply
        // successful connectivity, even if Android reports a validated link.
        return codes.substring(1) + "TTTT".substring(codes.length() - 4);
    }

    static boolean routeIssue(String stages) {
        if (stages.length() < APPLE_PATH_STAGES) return false;
        // Lack of one address family is normal. Compare the default path,
        // DNS, default route and both public names, never the IP versions.
        for (int i : new int[]{8, 11, 12, 13, 14}) {
            char code = stages.charAt(i);
            if (code == '-' || code == 'C') return true;
        }
        return false;
    }

    static boolean hasAccountTLS(String stages) {
        return stages.length() == ACCOUNT_STAGES || hasStoreChecks(stages);
    }

    static boolean hasStoreChecks(String stages) {
        return stages.length() == STORE_STAGES + 2;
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
