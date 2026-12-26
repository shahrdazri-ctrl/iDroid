// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Shared by Android and the disposable iPhone installation test. */
final class IpaExtraction {
    private IpaExtraction() { }

    interface Symlink {
        void create(File linkFile, String target) throws IOException;
    }

    static int extract(File to, InstallJobs store, InstallJobs.Job job,
                       IpaPayload.CdEntries entries0, IpaSpace space, LongSupplier clock, Symlink link) throws IOException {
        try (IpaPayload.CdEntries.Decoder decoder = new IpaPayload.CdEntries.Decoder()) {
            return extract(to, store, job, entries0, space, clock, link, decoder);
        }
    }

    private static int extract(File to, InstallJobs store, InstallJobs.Job job, IpaPayload.CdEntries entries0,
                               IpaSpace space, LongSupplier clock, Symlink link,
                               IpaPayload.CdEntries.Decoder decoder) throws IOException {
        boolean any = false, payload = false;
        space.check(entries0.payloadBytes);
        InstallJobs.Payload entries = new InstallJobs.Payload(to);
        File payloadRoot = entries.root;
        File previousParent = null;
        Map<File, String> pendingSymlinks = new LinkedHashMap<>();
        final long progressMs = 350;
        long last = clock.getAsLong();
        byte[] buf = new byte[1 << 16];
        for (IpaPayload.CdEntries.CdEntry e; (e = entries0.next()) != null; ) {
            any = true;
            // macOS stores a file's extended attributes as ._NAME beside it, and the daemon counts
            // Payload/._Name.app as a second app: leave them out, as scripts/install-ipa.sh does.
            if (IpaPayload.sidecar(e.getName())) continue;
            File f = entries.entry(e.getName());
            if (f == null) continue;
            payload = true;
            if (e.isDirectory() && !e.symlink) {
                pendingSymlinks.remove(f);
                space.entry();
                f.mkdirs();
                continue;
            }
            if (e.symlink) {
                String target;
                try (InputStream in = entries0.open(e, decoder)) {
                    target = readSymlinkTarget(in);
                }
                if (target != null && IpaPayload.symlinkTargetSafe(payloadRoot, f, target)) {
                    pendingSymlinks.put(f, target);
                }
                continue;
            }
            pendingSymlinks.remove(f);
            space.entry();
            // Resources are often adjacent in the same folder. No entry
            // removes directories, and all links are deferred until the end.
            File parent = f.getParentFile();
            if (!parent.equals(previousParent)) {
                if (!parent.mkdirs() && !parent.isDirectory())
                    throw new IOException("Cannot create IPA payload directory");
                previousParent = parent;
            }
            try (InputStream in = entries0.open(e, decoder);
                 OutputStream out = new FileOutputStream(f)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    // Deflated entries can return a few hundred bytes per read. Group short
                    // reads into the same buffer, but still report progress on a slow provider.
                    while (n < buf.length && clock.getAsLong() - last < progressMs) {
                        int more = in.read(buf, n, buf.length - n);
                        if (more <= 0) break;
                        n += more;
                    }
                    space.beforeWrite(n);
                    out.write(buf, 0, n);
                    job.bytes += n;
                    long now = clock.getAsLong();
                    if (now - last >= progressMs) {
                        store.save(job, "unpacking", "");
                        last = now;
                    }
                }
            }
        }
        createSymlinks(payloadRoot, pendingSymlinks, space, link);
        space.check(0);
        return !any ? -1 : payload ? 0 : 1;
    }

    private static String readSymlinkTarget(InputStream zip) throws IOException {
        byte[] buf = new byte[4096];
        int total = 0;
        for (int n; total < buf.length && (n = zip.read(buf, total, buf.length - total)) > 0; ) {
            total += n;
        }
        if (total == 0 || zip.read() != -1) return null;
        return new String(buf, 0, total, StandardCharsets.UTF_8);
    }

    private static void createSymlinks(File payloadRoot, Map<File, String> pending,
                                       IpaSpace space, Symlink link) throws IOException {
        if (pending.isEmpty()) return;
        Path root = payloadRoot.toPath().toAbsolutePath().normalize();
        // Defer symlink creation until regular entries finish so extracted writes cannot traverse them.
        for (Map.Entry<File, String> entry : pending.entrySet()) {
            File linkFile = entry.getKey();
            File parent = linkFile.getParentFile();
            if (parent == null) continue;
            Path parentPath = parent.toPath().toAbsolutePath().normalize();
            if (hasSymlinkAncestor(parentPath, root)) continue;
            if (Files.exists(linkFile.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
            space.entry();
            parent.mkdirs();
            link.create(linkFile, entry.getValue());
        }
    }

    private static boolean hasSymlinkAncestor(Path dir, Path root) {
        for (Path cur = dir; cur != null && cur.startsWith(root) && !cur.equals(root); cur = cur.getParent()) {
            if (Files.isSymbolicLink(cur)) return true;
        }
        return false;
    }
}
