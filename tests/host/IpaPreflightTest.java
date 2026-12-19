// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Synthetic metadata only. SDK field layout follows guest/installer/ipa_image.h. */
public final class IpaPreflightTest {
    private static final String AUTH = "This app requires App Store authorization.";
    private static byte[] image(int kind, int platform, boolean protectedBuild, String dependency) {
        byte[] name = dependency.getBytes(StandardCharsets.UTF_8);
        int load = name.length == 0 ? 0 : (24 + name.length + 8) & ~7;
        ByteBuffer b = ByteBuffer.allocate(80 + load).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0xfeedfacf).putInt(0x100000c).putInt(0).putInt(kind);
        b.putInt(load == 0 ? 2 : 3).putInt(48 + load).putLong(0);
        b.putInt(0x32).putInt(24).putInt(platform).putInt(15 << 16).putLong(0);
        b.putInt(0x2c).putInt(24).putLong(0).putInt(protectedBuild ? 1 : 0).putInt(0);
        if (load != 0) b.putInt(12).putInt(load).putInt(24).putLong(0).putInt(0).put(name);
        return b.array();
    }

    private static void expect(File stage, String prefix) {
        String s = IpaPayload.check(stage);
        if (prefix == null ? s != null : s == null || !s.startsWith(prefix))
            throw new AssertionError("expected " + prefix + ", received " + s);
    }

    public static void main(String[] args) throws Exception {
        File stage = Files.createTempDirectory("ipa-preflight").toFile();
        try {
            File app = IpaPayloadTest.app(stage, "Reader📷.app");
            File exe = new File(app, "Reader📷");
            IpaPayloadTest.write(new File(app, "Info.plist"), IpaPayloadTest.xml("org.example.reader", exe.getName()));
            byte[] valid = image(2, 2, false, "");
            byte[] protectedBuild = image(2, 2, true, "");
            IpaPayloadTest.write(exe, valid);
            expect(stage, null);
            IpaPayloadTest.write(exe, protectedBuild);
            expect(stage, AUTH);
            if (!Arrays.equals(protectedBuild, Files.readAllBytes(exe.toPath())))
                throw new AssertionError("preflight changed a staged executable");
            IpaPayloadTest.write(exe, image(2, 7, false, ""));
            expect(stage, "This is not an iOS device build.");
            IpaPayloadTest.write(exe, image(6, 2, false, ""));
            expect(stage, "The main binary is not an executable.");
            IpaPayloadTest.write(exe, Arrays.copyOf(valid, 39));
            expect(stage, "Its executable is cut short.");
            IpaPayloadTest.write(exe, image(2, 2, false, "@executable_path/Frameworks/Shared"));
            expect(stage, "A required embedded framework is missing. [Reader📷 → Shared]");
            File dylib = new File(app, "Frameworks/Shared");
            IpaPayloadTest.write(dylib, image(6, 2, true, ""));
            expect(stage, AUTH);
            IpaPayloadTest.write(dylib, image(6, 2, false, ""));
            expect(stage, null);
            System.out.println("IpaPreflightTest OK");
        } finally {
            InstallJobs.deletePart(stage);
        }
    }
}
