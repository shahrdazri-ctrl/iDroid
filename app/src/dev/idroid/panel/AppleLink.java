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
    // Some Android browsers include a page title on a separate line.
    // Accept one short plain label, never a second URI or arbitrary prose.
    private static final Pattern PAGE_TITLE = Pattern.compile("[\\p{L}\\p{M}\\p{N} ()'’&+,!·–—_-]{1,160}");
    // The public catalog prefixes its page titles with a direction mark.
    // Punctuation in an app's name (such as "UI/UX" or "Piano: Studio")
    // is confined to that label, which never reaches review or iOS.
    private static final Pattern STORE_TITLE = Pattern.compile(
            "[\\p{L}\\p{M}\\p{N} ()'’&+,!·–—_\\[\\]！®™\u00a0:./?|\\-]+ App - App Store");

    private static boolean pageTitle(String title, boolean invitation) {
        if (title.length() > 160) return false;
        if (title.startsWith("\u200e") || title.startsWith("\u200f")) title = title.substring(1);
        if (title.trim().isEmpty()) return false;
        if (PAGE_TITLE.matcher(title).matches()) return true;
        return !invitation && !title.contains("//") && !title.contains(":/")
                && STORE_TITLE.matcher(title).matches();
    }

    private static AppleLink parse(String input) {
        if (input == null || input.length() > 2048) return null;
        URI uri;
        try { uri = new URI(input.trim()); }
        catch (URISyntaxException invalid) { return null; }
        String scheme = uri.getScheme();
        if (scheme == null || uri.getRawPath() == null) return null;
        boolean https = "https".equalsIgnoreCase(scheme);
        boolean storeScheme = https || "itms-apps".equalsIgnoreCase(scheme) || "itms-appss".equalsIgnoreCase(scheme);
        boolean betaScheme = https || "itms-beta".equalsIgnoreCase(scheme);
        // Require the whole authority. No user info, alternate host or port.
        String authority = uri.getRawAuthority();
        if (storeScheme && ("apps.apple.com".equalsIgnoreCase(authority)
                || "itunes.apple.com".equalsIgnoreCase(authority))) {
            Matcher m = STORE.matcher(uri.getRawPath());
            if (m.matches()) return new AppleLink(false, m.group(1));
        } else if (betaScheme && "testflight.apple.com".equalsIgnoreCase(authority)) {
            Matcher m = TEST.matcher(uri.getRawPath());
            if (m.matches()) return new AppleLink(true, m.group(1));
        }
        return null;
    }

    private String url() {
        return (invitation ? "https://testflight.apple.com/join/" : "https://apps.apple.com/app/id") + id;
    }

    // A browser VIEW contains exactly one URI. Only text shares may carry a title.
    static String fromView(String input) {
        if (input == null || input.length() > 2048 || !input.equals(input.trim())) return null;
        AppleLink link = parse(input);
        return link == null ? null : link.url();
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
            String input = text.toString().trim();
            int line = input.indexOf('\n');
            String title = null;
            if (line >= 0) {
                int end = line > 0 && input.charAt(line - 1) == '\r' ? line - 1 : line;
                if (input.indexOf('\n', line + 1) >= 0) return null;
                title = input.substring(0, end);
                input = input.substring(line + 1);
            }
            AppleLink link = parse(input);
            if (link == null || (title != null && !pageTitle(title, link.invitation))) return null;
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
            return link.url();
        }
    }
}
