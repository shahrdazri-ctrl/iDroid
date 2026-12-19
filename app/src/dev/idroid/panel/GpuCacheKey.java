// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Content identity across APK replacements. Ordinary boots use the cheap install stamp. */
final class GpuCacheKey {
    final String runtime, mesa;

    private GpuCacheKey(String runtime, String mesa) {
        this.runtime = runtime;
        this.mesa = mesa;
    }

    static String content(File host, File bundle, String system) throws IOException {
        return read(host, bundle, system).runtime;
    }

    /**
     * Native libraries that never take part in drawing: the kernel, the panel's JNI, the
     * display relay and the firmware tool. An update that changes only these keeps the
     * compiled shaders. Everything else counts, so a GPU library added later is never missed.
     */
    private static final Set<String> NOT_GPU = new HashSet<>(Arrays.asList(
            "libikernel.so", "libidroidpanel.so", "libidroidrelay.so", "libfwprep.so"));

    static GpuCacheKey read(File host, File bundle, String system) throws IOException {
        // Include optional drivers, their helpers and the compiler, even if their names
        // change. The APK extracts its native libraries into this private directory.
        File[] libs = host.getParentFile().listFiles(
                (dir, name) -> name.endsWith(".so") && !NOT_GPU.contains(name));
        if (libs == null || !host.isFile()) throw new IOException("Cannot enumerate GPU libraries");
        Arrays.sort(libs);
        MessageDigest hash, mesa;
        try {
            hash = MessageDigest.getInstance("SHA-256");
            mesa = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[65536];
        hash.update(system.getBytes(StandardCharsets.UTF_8));
        hash.update((byte) 0);
        mesa.update(system.getBytes(StandardCharsets.UTF_8));
        mesa.update((byte) 0);
        // The Mesa disk cache keys shader inputs internally. Keep it across
        // translator changes only when the OS, drivers and shims are identical.
        // Hash both keys during the same file read. Unknown libraries count.
        for (File lib : libs) {
            String name = lib.getName();
            boolean runtimeOnly = name.equals("libgpuhost.so") || name.equals("libreims_vgpu.so")
                    || name.equals("libreims_vgpu_compile.so");
            add(hash, runtimeOnly ? null : mesa, lib, buffer);
        }
        add(hash, null, bundle, buffer);
        java.util.Base64.Encoder encoder = java.util.Base64.getEncoder();
        return new GpuCacheKey(encoder.encodeToString(hash.digest()), encoder.encodeToString(mesa.digest()));
    }

    private static void add(MessageDigest hash, MessageDigest mesa, File file, byte[] buffer) throws IOException {
        long length = file.length();
        if (length == 0) throw new IOException("Empty GPU input: " + file);
        byte[] stamp = (file.getName() + "\0" + length + "\0").getBytes(StandardCharsets.UTF_8);
        hash.update(stamp);
        if (mesa != null) mesa.update(stamp);
        try (FileInputStream in = new FileInputStream(file)) {
            for (int n; (n = in.read(buffer)) != -1; ) {
                hash.update(buffer, 0, n);
                if (mesa != null) mesa.update(buffer, 0, n);
                length -= n;
            }
        }
        if (length != 0) throw new IOException("GPU input changed: " + file);
    }
}
