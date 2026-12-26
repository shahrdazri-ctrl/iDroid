// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A user-selected product or public TestFlight invitation. Never forward a raw URL. */
final class AppleLink {
    private final boolean invitation;
    private final String id;

    private AppleLink(boolean invitation, String id) {
        this.invitation = invitation;
        this.id = id;
    }
    private static final Pattern STORE = Pattern.compile(
            "/(?:[a-zA-Z]{2}/)?app/(?:[^/]+/)?id([1-9][0-9]{0,11})/?");
    private static final Pattern TEST = Pattern.compile("/join/([A-Za-z0-9]{8})/?");

    private static AppleLink parse(String input) {
        if (input == null || input.length() > 2048) return null;
        URI uri;
        try { uri = new URI(input.trim()); }
        catch (URISyntaxException invalid) { return null; }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawPath() == null) return null;
        // Require the whole authority. No user info, alternate host or port.
        if ("apps.apple.com".equalsIgnoreCase(uri.getRawAuthority())) {
            Matcher m = STORE.matcher(uri.getRawPath());
            if (m.matches()) return new AppleLink(false, m.group(1));
        } else if ("testflight.apple.com".equalsIgnoreCase(uri.getRawAuthority())) {
            Matcher m = TEST.matcher(uri.getRawPath());
            if (m.matches()) return new AppleLink(true, m.group(1));
        }
        return null;
    }

    // One atomic write, at most 19 bytes. Use only characters ignored by
    // older one-byte action readers, even if a beta code spells a command.
    static byte[] command(String input) {
        AppleLink link = parse(input);
        if (link == null) return null;
        if (!link.invitation) return ("[s" + link.id + "]").getBytes(StandardCharsets.US_ASCII);
        StringBuilder frame = new StringBuilder("[t");
        for (int i = 0; i < link.id.length(); i++) frame.append(Integer.toHexString(link.id.charAt(i)));
        return frame.append(']').toString().getBytes(StandardCharsets.US_ASCII);
    }

    // The exported share activity and the panel live in one Android process.
    // Pass only a one-use reference between them. A new share supersedes an
    // old one, and process death or a cancelled launch cannot replay an invite.
    static final class Share {
        static final long LIFETIME_MS = 120_000L;
        private AppleLink pending;
        private String token;
        private long created;

        synchronized String offer(CharSequence text, long now) {
            if (text == null || text.length() > 2048) return null;
            AppleLink link = parse(text.toString());
            if (link == null) return null;
            pending = link;
            created = now;
            return token = UUID.randomUUID().toString();
        }

        synchronized void discard(String key) {
            if (token != null && token.equals(key)) {
                token = null;
                pending = null;
            }
        }

        synchronized boolean available(String key, long now) {
            if (now < created || now - created >= LIFETIME_MS) discard(token);
            return token != null && token.equals(key);
        }

        synchronized String take(String key, long now) {
            if (!available(key, now)) return null;
            AppleLink link = pending;
            discard(key);
            return (link.invitation ? "https://testflight.apple.com/join/" : "https://apps.apple.com/app/id") + link.id;
        }
    }
}
