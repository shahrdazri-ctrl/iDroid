// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;

public final class AppleLinkTest {
    private static void expect(String link, String expected) {
        byte[] command = AppleLink.command(link);
        if (expected == null) {
            if (command != null) throw new AssertionError("accepted a non-product URL");
            return;
        }
        if (command == null || command.length > 19 ||
                !expected.equals(new String(command, StandardCharsets.US_ASCII)))
            throw new AssertionError("incorrect product command");
        for (byte b : command) if ("BCDNPIKTUREWALr".indexOf(b) >= 0)
            throw new AssertionError("would invoke a legacy quick action");
    }

    public static void main(String[] args) {
        expect("https://apps.apple.com/app/id899247664", "[s899247664]");
        expect(" HTTPS://APPS.APPLE.COM/gb/app/testflight/id899247664/?mt=8#reviews ", "[s899247664]");
        expect("https://apps.apple.com/cn/app/%E6%B5%8B%E8%AF%95/id1234567890?l=zh", "[s1234567890]");
        expect("https://testflight.apple.com/join/a1B2c3D4", "[t6131423263334434]");
        expect("https://testflight.apple.com/join/UPBKTRIr/?source=any", "[t5550424b54524972]");
        for (String link : new String[]{null, "", "id899247664", "https:apps.apple.com/app/id1",
                "http://apps.apple.com/app/id1", "https://apps.apple.com.evil.example/app/id1",
                "https://apps.apple.com@evil.example/app/id1", "https://x@apps.apple.com/app/id1",
                "https://apps.apple.com:8443/app/id1", "https://apps.apple.com/app/id0",
                "https://apps.apple.com/app/id1234567890123", "https://apps.apple.com/app/id23/other",
                "https://apps.apple.com/app/id１", "https://apps.apple.com/%61pp/id2",
                "https://testflight.apple.com/join/Tiny", "https://testflight.apple.com/join/ABCD12345",
                "https://testflight.apple.com/join/AABB%2fC", "https://testflight.apple.com/join/ABCd123!",
                "https://testflight.apple.com/join/abcd1234/other", "https://example.org/join/abcd1234",
                "https://testflight.apple.com/join/12345678\nhttps://apps.apple.com/app/id1",
                "https://apps.apple.com/app/id1?" + new String(new char[2048]).replace((char)0, 'a')})
            expect(link, null);
        System.out.println("AppleLinkTest passed");
    }
}
