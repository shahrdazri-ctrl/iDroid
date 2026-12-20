// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** Reuse the guest's read-only ARM64 and embedded-framework checks before publication. */
final class IpaPreflight {
    private IpaPreflight() {}

    private static native byte[] inspect(byte[] app, byte[] executable, int[] audio);

    private static final String[] AUDIO = {
        "AVFAudio", "AudioToolbox", "AudioUnit", "CoreAudio", "CoreMIDI", "AVFoundation"
    };

    static String linkedAudio(int mask) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < AUDIO.length; ++i) {
            if ((mask & (1 << i)) == 0) continue;
            if (result.length() > 0) result.append(", ");
            result.append(AUDIO[i]);
        }
        return result.toString();
    }

    static String check(File app, File executable, int[] audio) {
        try {
            System.loadLibrary("idroidpanel");
            byte[] reason = inspect(app.getAbsolutePath().getBytes(StandardCharsets.UTF_8),
                    executable.getAbsolutePath().getBytes(StandardCharsets.UTF_8), audio);
            return reason == null ? null : new String(reason, StandardCharsets.UTF_8);
        } catch (UnsatisfiedLinkError unavailable) {
            // A partial development build without JNI still has the guest check.
            return null;
        }
    }
}
