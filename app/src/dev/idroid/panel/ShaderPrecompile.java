// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

/**
 * The shaders gpu-host keeps for compiling ahead of their first use (reims-vgpu's
 * graphics/precompile.rs), in a directory the GPU cache wipe leaves alone.
 */
final class ShaderPrecompile {
    static final String ENV = "REIMS_VGPU_PRECOMPILE";

    private ShaderPrecompile() {}

    static File dir(File gpuDir) {
        return new File(gpuDir, "precompile");
    }

    /** A replay holds extra pipelines and libraries. Defer it to the next
     * cool boot with RAM to spare, while continuing to record new shaders. */
    static synchronized void prepare(File dir, boolean constrained) {
        File now = new File(dir, "force"), later = new File(dir, "deferred");
        File from = constrained ? now : later, to = constrained ? later : now;
        if (!constrained) new File(dir, "stop").delete();
        if (from.isFile()) from.renameTo(to);
    }

    // The host checks stop between entries and releases its replay objects.
    // Leave foreground compilation and the recorded libraries intact.
    static synchronized void pause(File dir) {
        prepare(dir, true);
        File progress = new File(dir, "progress");
        // The GPU worker can consume force before it publishes progress.
        // Arm stop independently. An idle worker consumes it harmlessly.
        if (!dir.isDirectory()) return;
        try { new File(dir, "stop").createNewFile(); }
        catch (IOException ignored) { return; }
        if (!progress.isFile()) return;
        try (BufferedReader reader = new BufferedReader(new FileReader(progress))) {
            String state = reader.readLine();
            if (state != null && state.startsWith("running ")) {
                new File(dir, "deferred").createNewFile();
            }
        } catch (IOException ignored) {
            // An exiting GPU host may already have retired the replay.
        }
    }

    /** Asks gpu-host to compile every kept shader again, at its next start or now if it runs. */
    static void start(File dir) {
        dir.mkdirs();
        try {
            new File(dir, "force").createNewFile();
        } catch (IOException ignored) {
            // The shaders then compile at their first use, as without this.
        }
    }
}
