// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class NetworkReportTest {
    private static void check(String raw, boolean done, String expected) {
        byte[] bytes = raw.getBytes(StandardCharsets.US_ASCII);
        if (NetworkReport.complete(bytes, bytes.length) != done ||
                !Objects.equals(NetworkReport.stages(raw), expected)) throw new AssertionError(raw);
    }

    private static void apple(String raw, boolean done, String expected) {
        byte[] bytes = raw.getBytes(StandardCharsets.US_ASCII);
        if (NetworkReport.appleComplete(bytes, bytes.length) != done
                || !Objects.equals(NetworkReport.appleStages(raw), expected)) throw new AssertionError(raw);
    }

    public static void main(String[] args) {
        check("", false, null);
        check("B", true, null);
        check("+", false, "+T?");
        check("++", false, "++T");
        check("+D", false, "+-T");
        check("+D+", true, "+-+");
        check("-D-", true, "---");
        check("+DS", true, "+-S");
        check("+DH", true, "+-H");
        check("+DT", true, "+-T");
        check("+DX", true, null);
        check("+-", true, "+-?");
        check("-T", true, "-T?");
        for (String result : new String[]{"+++", "-++", "++-", "++H", "++T", "++S"})
            check(result, true, result);
        for (String invalid : new String[]{"+-+", "+T+", "++X", "123"})
            check(invalid, true, null);
        apple("", false, null);
        apple("B", true, null);
        apple("+++", true, null);
        apple("A", false, null);
        apple("A++", false, null);
        apple("A+?-", false, "+?-TTTT");
        apple("A---R", false, "---RTTT");
        apple("A++?HDS", false, "++?HDST");
        apple("A+++HDSR", true, "+++HDSR");
        apple("A+--N-T+", true, "+--N-T+");
        apple("A+++++++", true, "+++++++");
        apple("A?++++++", true, null);
        apple("A++-++!+", true, null);
        apple("A+++R+S+", true, "+++R+S+");
        if (NetworkReport.appleStages("A++++++++") != null) throw new AssertionError("extra bytes");
        apple("V", false, null);
        apple("V++-", false, "++-TTTTT???????");
        apple("V++-+R++", false, "++-+R++T???????");
        apple("V++-+R+++++-++++", true, "++-+R+++++-++++");
        apple("V++?+R++H++-+++C", true, "++?+R++H++-+++C");
        apple("V++-+R++H++T++++", true, null);
        apple("V++-+R++?++-++++", true, null);
        apple("V++-+R++H++-+++++", true, null);
        apple("IX", false, null);
        apple("IXAC++", false, null);
        apple("IXAC++-", false, "++-TTTTT???????TTTT");
        apple("IXAC++-+R+++++-++++", false, "++-+R+++++-++++TTTT");
        apple("IXAC++-+R+++++-+++++D", false, "++-+R+++++-+++++DTT");
        apple("IXAC++-+R+++++-+++++DST", true, "++-+R+++++-+++++DST");
        apple("IXAC++-+R+++++-++++++++", true, "++-+R+++++-++++++++");
        apple("IXAC++-+R+++++-++++H+++", true, null);
        apple("IXAC++-+R+++++-++++++R+", true, null);
        apple("IXAC++-+R+++++-+++++++--", true, null);
        apple("IXXX++-+R+++++-++++++++", true, null);
        String base = "++-+R+++++-++++";
        String store = "IXAS" + base + "++++";
        apple("IXAS", false, null);
        apple("IXAS++-", false, "++-TTTTT???????TTTTTTTT??");
        apple(store, false, base + "++++TTTT??");
        apple(store + "+DST", false, base + "+++++DST??");
        apple(store + "++++-", false, base + "++++++++-?");
        apple(store + "++++++", true, base + "++++++++++");
        apple(store + "+S-D?-", true, base + "+++++S-D?-");
        apple(store + "++++S+", true, null);
        apple(store + "+++++++", true, null);
        apple(store + "R+++++", true, null);
        String all = NetworkReport.appleStages(store + "++++++");
        if (!NetworkReport.hasAccountTLS(all) || !NetworkReport.hasStoreChecks(all)
                || NetworkReport.hasStoreChecks(NetworkReport.appleStages("IXAC" + base + "++++"))
                || NetworkReport.APPLE_SIZE != 29)
            throw new AssertionError("store and account versions");
        if (!NetworkReport.hasAccountTLS(NetworkReport.appleStages("IXAC++-+R+++++-++++++++"))
                || NetworkReport.hasAccountTLS(NetworkReport.appleStages("V++-+R+++++-++++"))
                || !NetworkReport.routeIssue(NetworkReport.appleStages("IXAC++-+R+++++-++-+++++"))
                || NetworkReport.routeIssue(NetworkReport.appleStages("IXAC++-+R+++++-++++--ST")))
            throw new AssertionError("TLS and route status must be independent");
        for (String value : new String[]{"V++-+R+++++-++++", "V++-+R++++-+++++", "A++-+R++", "V++-"})
            if (NetworkReport.routeIssue(NetworkReport.appleStages(value))) throw new AssertionError(value);
        for (String value : new String[]{"V++-+R+++-++++++", "V++-+R+++++-+++-", "V++-+R+++++-++C+"})
            if (!NetworkReport.routeIssue(NetworkReport.appleStages(value))) throw new AssertionError(value);
        System.out.println("Guest network reports passed");
    }
}
