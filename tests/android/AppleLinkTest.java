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
        expect("itms-apps://apps.apple.com/us/app/garageband/id408709785?mt=8", "[s408709785]");
        expect("itms-appss://itunes.apple.com/app/id408709785", "[s408709785]");
        expect("https://itunes.apple.com/us/app/garageband/id408709785?mt=8", "[s408709785]");
        expect("https://testflight.apple.com/join/a1B2c3D4", "[t6131423263334434]");
        expect("itms-beta://testflight.apple.com/join/a1B2c3D4", "[t6131423263334434]");
        expect("https://testflight.apple.com/join/UPBKTRIr/?source=any", "[t5550424b54524972]");
        AppleLink.Share share = new AppleLink.Share();
        String listing = share.offer("https://apps.apple.com/us/app/a-name/id899247664?tracking=ignore", 12);
        if (listing == null || listing.contains("899247664") || share.take("wrong", 12) != null
                || !"https://apps.apple.com/app/id899247664".equals(share.take(listing, 13))
                || share.take(listing, 14) != null) throw new AssertionError("one-use listing");
        String stale = share.offer("https://testflight.apple.com/join/abcd1234", 15);
        String fresh = share.offer("https://testflight.apple.com/join/Ab12cD34?tracking=ignore", 16);
        share.discard(stale);
        if (share.take(stale, 17) != null || fresh == null || fresh.contains("Ab12cD34")
                || !"https://testflight.apple.com/join/Ab12cD34".equals(share.take(fresh, 18)))
            throw new AssertionError("new share supersedes stale link");
        String timed = share.offer("https://apps.apple.com/app/id1", 20);
        if (!share.available(timed, 20 + AppleLink.Share.LIFETIME_MS - 1)
                || share.take(timed, 20 + AppleLink.Share.LIFETIME_MS) != null)
            throw new AssertionError("late delivery");
        String cancelled = share.offer("https://apps.apple.com/app/id2", 21);
        share.discard(cancelled);
        if (share.available(cancelled, 22)) throw new AssertionError("cancelled delivery");
        String product = "GarageBand on the App Store\r\nhttps://apps.apple.com/us/app/garageband/id408709785?mt=8";
        String labelled = share.offer(product, 23);
        if (!"https://apps.apple.com/app/id408709785".equals(share.take(labelled, 23)))
            throw new AssertionError("title leaked or listing lost");
        expect(product, null); // Raw commands still require a single URL.
        for (String title : new String[]{"\u200eTestFlight App - App Store", "\u200fتطبيق",
                "Studio: Audio/MIDI 2.0™ App - App Store", "\u200eStudio® | [音]！ App - App Store"}) {
            String shareText = title + "\r\nhttps://apps.apple.com/us/app/testflight/id899247664?mt=8";
            String token = share.offer(shareText, 23);
            if (!"https://apps.apple.com/app/id899247664".equals(share.take(token, 23))
                    || share.take(token, 24) != null || AppleLink.fromView(shareText) != null)
                throw new AssertionError("catalog share with direction mark or title punctuation");
            expect(shareText, null);
        }
        if (AppleLink.fromView(product) != null || AppleLink.fromView(" https://apps.apple.com/app/id1") != null
                || !"https://apps.apple.com/app/id408709785".equals(AppleLink.fromView(
                    "https://apps.apple.com/us/app/garageband/id408709785?mt=8#reviews"))
                || !"https://apps.apple.com/app/id408709785".equals(AppleLink.fromView(
                    "itms-apps://apps.apple.com/app/id408709785"))
                || !"https://testflight.apple.com/join/XYZabc34".equals(AppleLink.fromView(
                    "https://testflight.apple.com/join/XYZabc34?source=browser"))
                || !"https://testflight.apple.com/join/XYZabc34".equals(AppleLink.fromView(
                    "itms-beta://testflight.apple.com/join/XYZabc34")))
            throw new AssertionError("browser link normalization");
        String invite = share.offer("테스트 앱 – TestFlight\nhttps://testflight.apple.com/join/XYZabc34", 24);
        if (!"https://testflight.apple.com/join/XYZabc34".equals(share.take(invite, 24)))
            throw new AssertionError("titled invitation");
        for (String link : new String[]{null, "", "id899247664", "https:apps.apple.com/app/id1",
                "Title\nAnother title\nhttps://apps.apple.com/app/id1",
                "Title\n\nhttps://apps.apple.com/app/id1",
                "apps.apple.com\nhttps://apps.apple.com/app/id1",
                "Title\u202e\nhttps://apps.apple.com/app/id1",
                "\u200e\u200eTitle\nhttps://apps.apple.com/app/id1",
                "Test\u200fFlight App - App Store\nhttps://apps.apple.com/app/id1",
                "\u200e\nhttps://apps.apple.com/app/id1",
                "\u200e   \nhttps://apps.apple.com/app/id1",
                "\u200eApp\n\u200ehttps://apps.apple.com/app/id1",
                "\u200ehttps://apps.apple.com/app/id2 App - App Store\nhttps://apps.apple.com/app/id1",
                "Shop: UI/UX App - App Store\nhttps://testflight.apple.com/join/ABcd1234",
                "TestFlight App - App Store\nhttps://apps.apple.com.evil.example/app/id1",
                "TestFlight App - App Store\nhttps://apps.apple.com/app/id1\nhttps://apps.apple.com/app/id2",
                "Title\nhttps://testflight.apple.com/join/11112222\nhttps://apps.apple.com/app/id1",
                "Title\nhttps://apps.apple.com.evil.example/app/id1",
                "http://apps.apple.com/app/id1", "https://apps.apple.com.evil.example/app/id1",
                "itms-beta://apps.apple.com/app/id1", "itms-apps://testflight.apple.com/join/abcd1234",
                "https://apps.apple.com@evil.example/app/id1", "https://x@apps.apple.com/app/id1",
                "https://apps.apple.com:8443/app/id1", "https://apps.apple.com/app/id0",
                "https://apps.apple.com/app/id1234567890123", "https://apps.apple.com/app/id23/other",
                "https://apps.apple.com/app/id１", "https://apps.apple.com/%61pp/id2",
                "https://testflight.apple.com/join/Tiny", "https://testflight.apple.com/join/ABCD12345",
                "https://testflight.apple.com/join/AABB%2fC", "https://testflight.apple.com/join/ABCd123!",
                "https://testflight.apple.com/join/abcd1234/other", "https://example.org/join/abcd1234",
                "https://testflight.apple.com/join/12345678\nhttps://apps.apple.com/app/id1",
                "https://apps.apple.com/app/id1?" + new String(new char[2048]).replace((char)0, 'a')}) {
            if (share.offer(link, 24) != null) throw new AssertionError("invalid share");
            if (AppleLink.fromView(link) != null) throw new AssertionError("invalid VIEW");
            expect(link, null);
        }
        System.out.println("AppleLinkTest passed");
    }
}
