// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A user-selected product or public TestFlight invitation. Never forward a raw URL. */
final class AppleLink {
    private AppleLink() {}
    private static final Pattern STORE = Pattern.compile(
            "/(?:[a-zA-Z]{2}/)?app/(?:[^/]+/)?id([1-9][0-9]{0,11})/?");
    private static final Pattern TEST = Pattern.compile("/join/([A-Za-z0-9]{8})/?");

    // One atomic write, at most 19 bytes. Use only characters ignored by
    // older one-byte action readers, even if a beta code spells a command.
    static byte[] command(String input) {
        if (input == null || input.length() > 2048) return null;
        URI uri;
        try { uri = new URI(input.trim()); }
        catch (URISyntaxException invalid) { return null; }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawPath() == null) return null;
        // Require the whole authority. No user info, alternate host or port.
        if ("apps.apple.com".equalsIgnoreCase(uri.getRawAuthority())) {
            Matcher m = STORE.matcher(uri.getRawPath());
            if (m.matches()) return ("[s" + m.group(1) + "]").getBytes(StandardCharsets.US_ASCII);
        } else if ("testflight.apple.com".equalsIgnoreCase(uri.getRawAuthority())) {
            Matcher m = TEST.matcher(uri.getRawPath());
            if (m.matches()) {
                StringBuilder frame = new StringBuilder("[t");
                String code = m.group(1);
                for (int i = 0; i < code.length(); i++) frame.append(Integer.toHexString(code.charAt(i)));
                return frame.append(']').toString().getBytes(StandardCharsets.US_ASCII);
            }
        }
        return null;
    }
}
