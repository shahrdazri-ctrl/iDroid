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
        if (args[0].equals("--phone")) {
            Path root = Paths.get(args[1]);
            String build = IpaPayload.plistString(root.resolve("System/Library/CoreServices/SystemVersion.plist"),
                    "ProductBuildVersion");
            if (!"24B156".equals(build) || !AppCryptex.present(root.resolve("private/preboot/Cryptexes/App").toFile()))
                throw new IOException("Android could not verify the iPhone build and sign-in helper");
            System.out.println("Android verified the iPhone build and sign-in helper");
            return;
        }
        if (args[0].equals("--events")) {
            // The same bounded, path-free categories shown in Settings. Never
            // echo arbitrary process names, exception payloads or guest text.
            for (AppCrashes.Entry e : AppCrashes.read(new File(args[1]))) {
                if (e.process.equals("LaunchProbe") || e.process.equals("AppStore")
                        || e.process.equals("Preferences") || e.process.equals("MobileSafari"))
                    System.out.println("Launch event  " + e.process + " " + e.signal + " x" + e.count);
            }
            return;
        }
        System.loadLibrary("idroidpanel"); // require the same native preflight as the APK
        File home = new File(args[0]), ipa = new File(args[1]);
        boolean launch = "LaunchProbe-1.ipa".equals(ipa.getName()) || "LaunchProbe-2.ipa".equals(ipa.getName());
        boolean group = "GroupProbe-1.ipa".equals(ipa.getName()) || "GroupProbe-2.ipa".equals(ipa.getName());
        if (!launch && !group && !"IsolationProbe-1.ipa".equals(ipa.getName()) &&
                !"DevProbe.ipa".equals(ipa.getName()) && !"CameraProbe.ipa".equals(ipa.getName()) &&
                !"AppFinder.ipa".equals(ipa.getName()))
            throw new IOException("Expected a sideload probe");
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
                throw new IOException("Sideload probe failed Android validation");
        }
        Path libs = part.toPath().resolve("Payload/LaunchProbe.app/Frameworks");
        if (group && !Files.isRegularFile(part.toPath().resolve("Payload/GroupProbe.app/PlugIns/Reader.appex/Reader")))
            throw new IOException("Missing share extension");
        if (launch && (!Files.isSymbolicLink(libs.resolve("Current.dylib"))
                || !Files.isSameFile(libs.resolve("Current.dylib"), libs.resolve("Version.dylib"))))
            throw new IOException("Missing or invalid framework link");
        store.save(job, "waiting", IpaPayload.extensionWarning(part));
        System.out.println(job.id);
    }
}
