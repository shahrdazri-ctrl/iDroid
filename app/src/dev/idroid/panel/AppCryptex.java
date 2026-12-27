// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Local account UI component shared with fwprep's launchd job selection. */
final class AppCryptex {
    private AppCryptex() {}

    enum Repair { READY, JOIN, FETCH, NO_SPACE, NO_NETWORK, WRONG_BUILD, UNAVAILABLE, FAILED }

    // Called off the UI thread. The running root must never be swapped out
    // while launchd has the previous jobs. Only prepare input for next boot.
    static Repair plan(File directory, String member, boolean downloading, boolean room, boolean unmetered) {
        if (member == null || (directory.exists() && !directory.isDirectory())) return Repair.UNAVAILABLE;
        if (present(new File(directory, "App")) || present(new File(directory, "App.old"))) return Repair.READY;
        if (!room) return Repair.NO_SPACE;
        if (downloading) return Repair.JOIN;
        File file = new File(new File(directory, ".app-backfill"), member);
        if (prepared(file)) return Repair.READY;
        return unmetered ? Repair.FETCH : Repair.NO_NETWORK;
    }

    // The completed IPSW member is inflated before publication. The phone
    // and tablet share the same image (appCryptexSize in fwprep/install.go).
    static boolean prepared(File file) {
        return java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && file.length() == (16L << 20);
    }

    static boolean present(File app) {
        File agent = new File(app, "usr/libexec/AuthenticationServicesAgent");
        if (!agent.isFile()) return false;
        try (FileInputStream in = new FileInputStream(agent)) {
            long length = in.getChannel().size();
            if (length < 104) return false; // mach_header_64 + segment_command_64
            byte[] header = new byte[32];
            DataInputStream source = new DataInputStream(in);
            source.readFully(header);
            // Match fwprep's completeAgent and the iPhone loader's first
            // in-bounds arm64 slice. Public mach-o/{loader,fat}.h layouts.
            ByteBuffer h = ByteBuffer.wrap(header);
            int magic = h.getInt(0);
            if (magic == 0xcafebabe || magic == 0xcafebabf) {
                int count = h.getInt(4), width = magic == 0xcafebabe ? 20 : 32;
                if (count <= 0 || count > 256 || count > (length - 8) / width) return false;
                in.getChannel().position(8);
                long start = 0;
                for (int i = 0; i < count; ++i) {
                    source.readFully(header, 0, width);
                    if (h.getInt(0) != 0x0100000c) continue;
                    long offset = width == 32 ? h.getLong(8) : Integer.toUnsignedLong(h.getInt(8));
                    long size = width == 32 ? h.getLong(16) : Integer.toUnsignedLong(h.getInt(12));
                    if (offset < 0 || size < 0 || offset > length || size > length - offset) continue;
                    start = offset;
                    length = size;
                    break;
                }
                if (start < 8 + count * width || length < 104) return false;
                in.getChannel().position(start);
                source.readFully(header);
            }
            h.order(ByteOrder.LITTLE_ENDIAN);
            int count = h.getInt(16), bytes = h.getInt(20);
            if (h.getInt(0) != 0xfeedfacf || h.getInt(4) != 0x0100000c || h.getInt(12) != 2
                    || count <= 0 || count > bytes / 8 || bytes > (1 << 20) || bytes > length - 32) return false;
            ByteBuffer commands = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
            source.readFully(commands.array());
            // A complete header alone cannot establish a complete extraction.
            // Check every file-backed LC_SEGMENT_64, including the last one.
            int at = 0;
            boolean covered = false;
            for (int i = 0; i < count; ++i) {
                if (at > bytes - 8) return false;
                int width = commands.getInt(at + 4);
                if (width < 8 || width > bytes - at) return false;
                if (commands.getInt(at) == 0x19) {
                    if (width < 72) return false;
                    long offset = commands.getLong(at + 40), size = commands.getLong(at + 48);
                    if (size != 0 && (offset < 0 || size < 0 || offset > length || size > length - offset))
                        return false;
                    if (offset == 0 && size >= 32 + bytes) covered = true;
                }
                at += width;
            }
            return covered && at == bytes;
        } catch (IOException e) {
            return false;
        }
    }

    // A previous shutdown may have landed between the two directory moves.
    // Never activate App.new on startup: extraction may have been interrupted.
    static boolean recover(File app, File old) {
        return app.exists() || !old.exists() || old.renameTo(app);
    }

    // The new directory made it into place but its agent did not survive.
    // Keep at least one good copy throughout the rollback, including across a crash.
    static boolean restoreBackup(File app, File staging, File old) {
        if (!present(old) || present(app)) return true;
        if (staging.exists() || (app.exists() && !app.renameTo(staging))) return false;
        if (old.renameTo(app)) return true;
        staging.renameTo(app);
        return false;
    }

    static boolean replace(File app, File staging, File old) {
        if (!present(staging) || old.exists()) return false;
        if (app.exists() && !app.renameTo(old)) return false;
        if (staging.renameTo(app)) return true;
        recover(app, old);  // leave a failed rollback available for the next boot
        return false;
    }
}
