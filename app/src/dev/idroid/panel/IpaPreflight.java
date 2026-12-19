// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** Reuse the guest's read-only ARM64 and embedded-framework checks before publication. */
final class IpaPreflight {
    private IpaPreflight() {}

    private static native byte[] inspect(byte[] app, byte[] executable);

    static String check(File app, File executable) {
        try {
            System.loadLibrary("idroidpanel");
            byte[] reason = inspect(app.getAbsolutePath().getBytes(StandardCharsets.UTF_8),
                    executable.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
            return reason == null ? null : new String(reason, StandardCharsets.UTF_8);
        } catch (UnsatisfiedLinkError unavailable) {
            // A partial development build without JNI still has the guest check.
            return null;
        }
    }
}
