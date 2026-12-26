// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Prepare our own LaunchProbe like the Android installer, without waking iOS yet. */
public final class StageLaunchProbe {
    public static void main(String[] args) throws IOException {
        System.loadLibrary("idroidpanel"); // require the same native preflight as the APK
        File home = new File(args[0]), ipa = new File(args[1]);
        if (!"LaunchProbe-1.ipa".equals(ipa.getName())) throw new IOException("Expected LaunchProbe");
        InstallJobs store = new InstallJobs(home);
        InstallJobs.Job job = new InstallJobs.Job(InstallJobs.newId(), ipa.getName());
        File part = new File(store.inbox, job.id + ".part");
        Files.createDirectories(store.inbox.toPath());
        Files.createDirectory(part.toPath());
        store.save(job, "unpacking", "");
        try (FileInputStream input = new FileInputStream(ipa)) {
            IpaPayload.CdEntries zip = new IpaPayload.CdEntries(input.getChannel());
            int status = IpaExtraction.extract(part, store, job, zip, new IpaSpace(home::getUsableSpace),
                    () -> System.nanoTime() / 1_000_000L, (file, target) ->
                            Files.createSymbolicLink(file.toPath(), Paths.get(target)));
            if (status != 0 || IpaPayload.check(part, job) != null || job.bytes == 0)
                throw new IOException("LaunchProbe failed Android validation");
        }
        Path libs = part.toPath().resolve("Payload/LaunchProbe.app/Frameworks");
        if (!Files.isSymbolicLink(libs.resolve("Current.dylib"))
                || !Files.isSameFile(libs.resolve("Current.dylib"), libs.resolve("Version.dylib")))
            throw new IOException("Missing or invalid framework link");
        store.save(job, "waiting", IpaPayload.extensionWarning(part));
        System.out.println(job.id);
    }
}
