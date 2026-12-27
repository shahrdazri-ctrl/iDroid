// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Android's own pipe permissions, content providers, libcore and JNI in a private test app. */
public final class AppleWireTest extends Instrumentation {
    private boolean cameras, display;
    private int passes;

    private void check(boolean valid, String name) {
        if (!valid) throw new AssertionError(name);
        ++passes;
    }

    private void read(FileDescriptor fd, String expected) throws Exception {
        byte[] buffer = new byte[64];
        int n = Os.read(fd, buffer, 0, buffer.length);
        check(n == expected.length() && expected.equals(new String(buffer, 0, n, StandardCharsets.US_ASCII)),
                "unexpected guest command");
    }

    private void commands(Context c) throws Exception {
        check(Device.current(c) == Device.PHONE, "phone profile");
        File marker = new File(c.getFilesDir(), "root/sbin/launchd");
        marker.getParentFile().mkdirs();
        check(marker.createNewFile(), "new test root");
        File pipe = new File(c.getFilesDir(), "quick-actions.fifo");
        Os.mkfifo(pipe.getPath(), 0600);
        try {
            check(!Installer.quickAction(c, (byte) 'P'), "no reader");
            FileDescriptor reader = Os.open(pipe.getPath(),
                    OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW, 0);
            try {
                check(OsConstants.S_ISFIFO(Os.fstat(reader).st_mode), "pipe mode");
                for (char command : "PIMUHOTT".toCharArray()) {
                    check(Installer.quickAction(c, (byte) command), "write");
                    read(reader, String.valueOf(command));
                }
                String listing = "https://apps.apple.com/us/app/garageband/id408709785?ignored=1";
                check(Installer.openAppleLink(c, AppleLink.command(listing)), "store");
                read(reader, "[s408709785]");
                AppleLink.Share share = new AppleLink.Share();
                String key = share.offer("\u200eStudio: UI/UX 2.0™ App - App Store\r\n" + listing, 1);
                String reviewed = share.take(key, 2);
                check("https://apps.apple.com/app/id408709785".equals(reviewed)
                        && share.take(key, 3) == null, "only the product URL reaches review");
                check(Installer.openAppleLink(c, AppleLink.command(reviewed)), "titled product");
                read(reader, "[s408709785]");
                String invitation = "https://testflight.apple.com/join/ABcd0123";
                check(Installer.openAppleLink(c, AppleLink.command(invitation)), "invite");
                read(reader, "[t4142636430313233]");
                check(Installer.checkNetwork(c, Device.PHONE, true), "account check");
                read(reader, "Z");
                check(Installer.checkNetwork(c, Device.PHONE, false), "DNS check");
                read(reader, "D");
                check(!Installer.checkNetwork(c, Device.PAD, true), "wrong device");
                check(marker.delete(), "remove marker");
                check(!Installer.openAppleLink(c, AppleLink.command(listing)), "no firmware");
            } finally {
                Os.close(reader);
            }
        } finally {
            Os.remove(pipe.getPath());
        }
        check(pipe.createNewFile(), "regular file");
        try {
            check(!Installer.quickAction(c, (byte) 'P') && pipe.length() == 0, "regular file intact");
        } finally {
            Os.remove(pipe.getPath());
        }
        Os.symlink("untouched", pipe.getPath());
        try {
            check(!Installer.quickAction(c, (byte) 'P'), "symlink");
        } finally {
            Os.remove(pipe.getPath());
        }
    }

    private void stage(Context ctx, Uri uri, boolean expected) throws Exception {
        InstallJobs store = new InstallJobs(ctx.getFilesDir());
        String variant = uri.getLastPathSegment();
        InstallJobs.Job job = new InstallJobs.Job(InstallJobs.newId(), variant + ".ipa");
        // Run the APK's synchronous worker without its activity, executor or guest.
        Method install = Installer.class.getDeclaredMethod("install",
                Context.class, InstallJobs.class, InstallJobs.Job.class, Uri.class);
        install.setAccessible(true);
        install.invoke(null, ctx, store, job, uri);
        check(!new File(store.inbox, job.id + ".part").exists(), "no staging after " + variant);
        check(expected == new File(store.inbox, job.id).isDirectory(), "publication " + variant + " " + job.stage);
        check(expected == "waiting".equals(job.stage), "receipt " + variant + " " + job.stage);
        check(!expected || !job.summary.isEmpty(), "summary " + variant);
        File[] tmp = ctx.getCacheDir().listFiles((dir, name) -> name.startsWith("ipa-"));
        check(tmp != null && tmp.length == 0, "scratch " + variant);
    }

    private void archives(Context ctx) throws Exception {
        System.loadLibrary("idroidpanel");
        File copy = new File(ctx.getFilesDir(), "LaunchProbe.tipa");
        try (InputStream in = ctx.getAssets().open("LaunchProbe-1.ipa")) {
            Files.copy(in, copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        stage(ctx, Uri.fromFile(copy), true);
        String base = "content://dev.shahrdazri.s23lab.wireprovider/";
        stage(ctx, Uri.parse(base + "slice"), true);
        stage(ctx, Uri.parse(base + "pipe"), true);
        stage(ctx, Uri.parse(base + "truncated"), false);
        stage(ctx, Uri.parse(base + "broken"), false);
        if (java.util.Arrays.asList(ctx.getAssets().list("")).contains("AppFinder.ipa")) {
            check(Installer.hasAppFinder(ctx), "bundled App Finder readable");
            InstallJobs store = new InstallJobs(ctx.getFilesDir());
            InstallJobs.Job finder = Installer.stageAppFinder(ctx, store);
            File bundle = new File(store.inbox, finder.id + "/Payload/AppFinder.app");
            check("waiting".equals(finder.stage) && "AppFinder.ipa".equals(finder.name), "App Finder receipt");
            check(new File(bundle, "AppFinder").isFile() && new File(bundle, "Info.plist").isFile(),
                    "bundled App Finder staged");
            check(!new File(store.inbox, finder.id + ".part").exists(), "no App Finder staging left over");
        }
    }

    @Override public void onCreate(Bundle params) {
        super.onCreate(params);
        cameras = params != null && "1".equals(params.getString("synthetic_camera"));
        display = cameras && "1".equals(params.getString("synthetic_display"));
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        try {
            commands(getTargetContext());
            archives(getTargetContext());
            int frames = CameraFrameTest.compare(getTargetContext());
            if (cameras) CameraSession.verify(this, display);
            report.putString("stream", "Passed " + passes + " Android pipe and IPA checks\n"
                    + "Passed " + frames + " Android camera orientation checks"
                    + (cameras ? "\nPassed Android synthetic camera streams and resume"
                            + "\nPassed Android volume socket replay, reconnect and stale read checks"
                            + "\nPassed 16 and 32 bit music startup with 32 leading frames and short clip fallback"
                            + "\nPassed silent AudioTrack drain and music mode reconnect" : "")
                    + (display ? "\nPassed Android FHD+ display detach, release and resume" : ""));
            finish(Activity.RESULT_OK, report);
        } catch (Throwable ex) {
            report.putString("stream", "Failed after " + passes + " checks " + android.util.Log.getStackTraceString(ex));
            finish(Activity.RESULT_CANCELED, report);
        }
    }
}
