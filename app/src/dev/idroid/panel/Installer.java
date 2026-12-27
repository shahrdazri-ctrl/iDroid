// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Puts IPA files into iOS (InstallActivity hands them to MainActivity, which calls this).
 * The app's part is unpacking: an IPA's Payload/ goes into iOS's inbox,
 * /private/var/mobile/Media/iDroidInbox/NAME (written as NAME.part, renamed when whole), and
 * a byte into the FIFO .wake there wakes the installer daemon in iOS
 * (guest/installer/idroid-installd.m), which installs it: the Android history reads the job receipt. While iOS is not running nobody reads the FIFO: the daemon
 * looks into the inbox when it starts.
 */
final class Installer {
    private static final String TAG = "iDroid";
    static final String ACTION = "dev.idroid.panel.INSTALL";
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** The worker's tasks queued or under way (busy). */
    private static final java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger();

    private Installer() { }

    /**
     * `task` on the worker, for the system in `home`: not at all once that system is deleted
     * (Kernel.deleteSystem, which runs between the worker's tasks), so that nothing makes its
     * root again.
     */
    private static void run(File home, Runnable task) {
        enqueue(() -> {
            if (new File(home, "root/sbin/launchd").exists()) task.run();
            else Log.w(TAG, "IPA work for " + home + " dropped: its system is deleted");
        });
    }

    /** Count queued and running work so both system deletion guards can respond immediately. */
    static void enqueue(Runnable task) {
        pending.incrementAndGet();
        worker.execute(() -> {
            try {
                task.run();
            } finally {
                pending.decrementAndGet();
            }
        });
    }

    /** Whether an IPA is queued or being unpacked, or other work of the worker's is. */
    static boolean busy() {
        return pending.get() > 0;
    }

    static int busyMessage() {
        return MacApps.extracting() ? R.string.mac_dmg_busy : R.string.settings_delete_system_installing;
    }

    /** `task` on the worker, between its tasks; returns what it returns, once it has run. */
    static <T> T between(java.util.concurrent.Callable<T> task) throws Exception {
        return worker.submit(task).get();
    }

    /** The name a content provider gives the file, or null. */
    static String displayName(Context c, Uri u) {
        return displayName(c, u, null);
    }

    static String displayName(Context c, Uri u, android.os.CancellationSignal signal) {
        if ("file".equals(u.getScheme())) return u.getLastPathSegment();
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME},
                null, null, null, signal)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getString(0);
        } catch (RuntimeException e) {
            if (signal == null || !signal.isCanceled()) Log.w(TAG, "Provider did not supply a file name");
        }
        return null;
    }

    static void recover(Context c) {
        Device device = Device.current(c);
        if (!device.supportsIpa()) return;
        File home = device.home(c);
        run(home, () -> {
            try { new InstallJobs(home).recover(); }
            catch (IOException e) { Log.w(TAG, "Cannot recover IPA jobs", e); }
        });
    }

    /** Serialize extraction and cleanup on the same worker, even for multi-file shares. */
    static void handle(Activity activity, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction()) || intent.getClipData() == null) return;
        Context app = activity.getApplicationContext();
        // 固定选择时的系统目录。排队期间切换设备不会把安装包投递给另一个系统。
        Device device = Device.current(app);
        if (!device.supportsIpa()) return;
        File home = device.home(app);
        ClipData clip = intent.getClipData();
        Map<Uri, String> names = InstallActivity.takeNames(intent);
        run(home, () -> {
            try {
                InstallJobs store = new InstallJobs(home);
                try { store.recover(); }
                catch (IOException e) { Log.w(TAG, "Cannot recover earlier IPA jobs", e); }
                Map<InstallJobs.Job, Uri> queue = new LinkedHashMap<>();
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u == null) continue;
                    String name = names != null && names.containsKey(u) ? names.get(u) : displayName(app, u);
                    if (name != null && !InstallJobs.packageName(name)) {
                        toast(app, app.getString(R.string.ipa_not_ipa, name));
                        continue;
                    }
                    InstallJobs.Job j = new InstallJobs.Job(InstallJobs.newId(),
                            name != null ? name : String.valueOf(u.getLastPathSegment()));
                    try {
                        store.save(j, "queued", "");
                        queue.put(j, u);
                    } catch (IOException | RuntimeException e) {
                        Log.e(TAG, "Cannot queue IPA", e);
                        toast(app, app.getString(R.string.ipa_status_error));
                    }
                }
                for (Map.Entry<InstallJobs.Job, Uri> item : queue.entrySet()) {
                    try {
                        install(app, store, item.getKey(), item.getValue());
                    } catch (IOException | RuntimeException e) {
                        Log.e(TAG, "Cannot save IPA result", e);
                        toast(app, app.getString(R.string.ipa_status_error));
                    }
                }
                store.recover();
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "IPA queue unavailable", e);
                toast(app, app.getString(R.string.ipa_status_error));
            }
        });
        InstallHistory.show(activity);
    }

    private static void install(Context c, InstallJobs store, InstallJobs.Job job, Uri uri) throws IOException {
        installArchive(c, store, job, () -> c.getContentResolver().openAssetFileDescriptor(uri, "r"));
    }

    private interface Archive {
        AssetFileDescriptor open() throws IOException;
    }

    private static void installArchive(Context c, InstallJobs store, InstallJobs.Job job, Archive source)
            throws IOException {
        File inbox = store.inbox, part = new File(inbox, job.id + ".part");
        File staging = null;
        String failure = null;
        try {
            if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("Cannot create inbox");
            store.save(job, "unpacking", "");
            if (!part.mkdir()) throw new IOException("Cannot create staging directory");
            staging = part;
            int found = unpack(c, source, part, store, job);
            String incomplete = found == 0 ? IpaPayload.check(part, job) : null;
            if (found != 0) {
                failure = c.getString(found < 0 ? R.string.ipa_not_zip : R.string.ipa_no_payload, job.name);
            } else if (incomplete != null) {
                // Validation failed before publication. Preserve any installed copy.
                InstallJobs.deletePart(staging);
                store.save(job, "invalid", incomplete);
                return;
            } else {
                // 先记录等待状态再发布完整目录，避免覆盖客体刚写回的结果。
                store.save(job, "waiting", IpaPayload.extensionWarning(part));
                if (!part.renameTo(new File(inbox, job.id))) throw new IOException("Cannot publish IPA");
            }
        } catch (IpaSpace.Full e) {
            failure = e.needed < 0 ? c.getString(R.string.ipa_storage_full)
                    : c.getString(R.string.ipa_no_space, Setup.bytes(e.needed), Setup.bytes(e.free));
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Cannot unpack IPA", e);
            failure = diskFull(e) ? c.getString(R.string.ipa_storage_full)
                    : c.getString(R.string.ipa_read_failed, job.name) +
                            (e.getMessage() != null ? " " + e.getMessage() : "");
        }
        if (failure != null) store.fail(job, staging, failure);
        else wake(new File(inbox, ".wake"));
    }

    private static final String FINDER = "AppFinder.ipa";

    static boolean hasAppFinder(Context context) {
        try (AssetFileDescriptor asset = context.getAssets().openFd(FINDER)) {
            return asset.getDeclaredLength() > 0;
        } catch (IOException missing) {
            return false;  // Development build without the iPhone SDK.
        }
    }

    // Keep the asset name fixed. External intents and the guest can never
    // select other APK assets. This follows the regular IPA queue and
    // preflight checks, and never runs during boot or firmware setup.
    static void confirmAppFinder(Activity activity) {
        if (Device.current(activity) != Device.PHONE || !hasAppFinder(activity)) return;
        if (!Device.PHONE.installed(activity)) {
            toast(activity, activity.getString(R.string.ipa_no_ios));
            return;
        }
        Dialogs.builder(activity).setTitle(R.string.finder_title).setMessage(R.string.finder_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.helper_install, (d, i) -> {
                    if (activity.isFinishing() || activity.isDestroyed() || Device.current(activity) != Device.PHONE
                            || !Device.PHONE.installed(activity)) return;
                    Context app = activity.getApplicationContext();
                    File home = Device.PHONE.home(app);
                    run(home, () -> {
                        try {
                            InstallJobs store = new InstallJobs(home);
                            store.recover();
                            stageAppFinder(app, store);
                        } catch (IOException | RuntimeException unavailable) {
                            toast(app, app.getString(R.string.ipa_status_error));
                        }
                    });
                    InstallHistory.show(activity);
                }).show();
    }

    static InstallJobs.Job stageAppFinder(Context app, InstallJobs store) throws IOException {
        InstallJobs.Job job = new InstallJobs.Job(InstallJobs.newId(), FINDER);
        store.save(job, "queued", "");
        installArchive(app, store, job, () -> app.getAssets().openFd(FINDER));
        return job;
    }

    static void manageHelper(Activity activity, Device device) {
        if (!device.installed(activity)) {  // the Assistant goes into a root: there is none to take it
            toast(activity, activity.getString(R.string.ipa_no_ios));
            return;
        }
        File home = device.home(activity);
        run(home, () -> {
            try {
                File info = helperInfo(home);
                boolean installed = info != null;
                boolean bundled;
                try (java.util.zip.ZipFile apk = new java.util.zip.ZipFile(activity.getApplicationInfo().sourceDir)) {
                    bundled = InstallJobs.bundledHelper(apk);
                }
                if (!installed && !bundled) {
                    toast(activity, activity.getString(R.string.helper_unavailable));
                    return;
                }
                boolean newer = installed && bundled && GuestFiles.differs(activity, InstallJobs.HELPER, info.getParentFile());
                int message = device == Device.PAD
                        ? (installed ? R.string.helper_remove_pad : R.string.helper_install_pad)
                        : (installed ? R.string.helper_remove_confirm : R.string.helper_install_confirm);
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || activity.isFinishing() || Device.current(activity) != device) return;
                    Dialogs.Builder dialog = Dialogs.builder(activity)
                            .setTitle(R.string.share_install)
                            .setMessage(message)
                            .setNegativeButton(android.R.string.cancel, null);
                    if (installed) {
                        dialog.setPositiveButton(R.string.helper_remove, (d, i) -> {
                            if (!signal(new File(new InstallJobs(home).inbox, ".wake"), (byte)'U'))
                                toast(activity, activity.getString(R.string.helper_offline));
                        });
                        if (newer) dialog.setNeutralButton(R.string.helper_update, (d, i) -> installHelper(activity, device));
                    } else dialog.setPositiveButton(R.string.helper_install, (d, i) -> installHelper(activity, device));
                    Dialogs.Modal shown = dialog.show();
                    // The installed state's positive action is "remove", which is destructive.
                    if (installed) Dialogs.danger(shown);
                });
            } catch (IOException e) {
                Log.e(TAG, "Cannot inspect assistant", e);
                toast(activity, activity.getString(R.string.share_failed));
            }
        });
    }

    private static File helperInfo(File home) throws IOException {
        File[] containers = new File(home, "root/private/var/containers/Bundle/Application").listFiles();
        if (containers != null) for (File container : containers) {
            File info = new File(container, "Install.app/Info.plist");
            if (info.isFile() && info.length() <= 65536 && new String(java.nio.file.Files.readAllBytes(info.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).contains("<string>dev.idroid.install</string>")) return info;
        }
        return null;
    }

    private static void installHelper(Context context, Device device) {
        Context c = context.getApplicationContext();
        run(device.home(c), () -> {
            File inbox = new InstallJobs(device.home(c)).inbox;
            // Use the IPA worker's staging names so recovery can reclaim interrupted copies.
            // Bundled apps keep the guest's error alerts.
            File entry = new File(inbox, InstallJobs.newId());
            File stage = new File(entry + ".part");
            try {
                if (GuestFiles.copy(c, "assets/share/", stage) < 2 || !stage.renameTo(entry))
                    throw new IOException("Could not stage assistant");
                wake(new File(inbox, ".wake"));
                toast(c, c.getString(R.string.share_pending));
            } catch (IOException e) {
                InstallJobs.deletePart(stage);
                toast(c, c.getString(R.string.share_failed));
            }
        });
    }

    static void shared(Context app, InstallJobs store, String key) {
        run(store.home, () -> {
            try {
                File file = store.claimShare(key);
                if (file == null) return;
                InstallJobs.Job job = store.resumeShare(key, file);
                if (job != null) {
                    store.save(job, "queued", "");
                    install(app, store, job, Uri.fromFile(file));
                }
                InstallJobs.deletePart(new File(store.pendingShares, key));
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "Cannot install shared package", e);
                toast(app, app.getString(R.string.ipa_status_error));
            }
        });
    }

    /** Payload/ of the IPA into `to`. 0: done; -1: not a ZIP archive; 1: no Payload/ in it. */
    private static int unpack(Context c, Archive source, File to, InstallJobs store, InstallJobs.Job job) throws IOException {
        IpaSpace space = new IpaSpace(to::getUsableSpace);
        try (AssetFileDescriptor asset = source.open()) {
            if (asset == null) throw new IOException("no stream");
            long length = asset.getParcelFileDescriptor().getStatSize();
            long declared = asset.getDeclaredLength();
            space.check(0);
            long offset = asset.getStartOffset();
            if (length > 0 && offset >= 0 && offset < length
                    && (declared == -1 && offset == 0 || declared > 0 && declared <= length - offset)) {
                try (java.io.FileInputStream input = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                        asset.getParcelFileDescriptor().dup())) {
                    java.nio.channels.FileChannel channel = input.getChannel();
                    boolean seekable;
                    try {
                        seekable = channel.size() == length && channel.read(java.nio.ByteBuffer.allocate(1), offset) == 1;
                    } catch (IOException unavailable) {
                        seekable = false;
                    }
                    if (seekable) {
                        IpaPayload.CdEntries zip = new IpaPayload.CdEntries(channel, offset, declared);
                        return extract(to, store, job, zip, space);
                    }
                }
            }
            // Pipes and asset slices may be one-shot. Keep the central directory and local
            // headers together. Unlink the scratch file immediately so cancellation, crashes
            // and low storage cannot leave a second IPA behind.
            File scratch = File.createTempFile("ipa-", ".zip", c.getCacheDir());
            try (java.io.RandomAccessFile tmp = new java.io.RandomAccessFile(scratch, "rw");
                 InputStream input = asset.createInputStream()) {
                Files.delete(scratch.toPath());
                store.save(job, "copying", "");
                IpaSpace.copyArchive(input, tmp, declared, space, new IpaSpace.Progress() {
                    long last = android.os.SystemClock.elapsedRealtime();
                    public void copied(long bytes) throws IOException {
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - last >= 350) {
                            store.save(job, "copying", c.getString(R.string.ipa_copied, Setup.bytes(bytes)));
                            last = now;
                        }
                    }
                });
                store.save(job, "unpacking", "");
                return extract(to, store, job, new IpaPayload.CdEntries(tmp.getChannel()), space);
            } finally {
                scratch.delete();
            }
        }
    }

    private static int extract(File to, InstallJobs store, InstallJobs.Job job,
                               IpaPayload.CdEntries entries0, IpaSpace space) throws IOException {
        return IpaExtraction.extract(to, store, job, entries0, space, android.os.SystemClock::elapsedRealtime,
                (linkFile, target) -> {
                    try {
                        Os.symlink(target, linkFile.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException("symlink " + linkFile.getName(), e);
                    }
                });
    }

    private static boolean diskFull(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ErrnoException && ((ErrnoException) t).errno == OsConstants.ENOSPC) return true;
        }
        return false;
    }

    /** A byte into the daemon's FIFO; nothing if nobody reads it (iOS not running yet). */
    private static void wake(File fifo) {
        signal(fifo, (byte)'\n');
    }

    static boolean quickAction(Context c, byte command) {
        return signal(new File(Device.PHONE.home(c), "quick-actions.fifo"), command);
    }

    static boolean checkNetwork(Context c, Device device, boolean apple) {
        return device.ios() && Device.current(c) == device && device.installed(c)
                && (!apple || device == Device.PHONE)
                && signal(new File(device.home(c), "quick-actions.fifo"), (byte)(apple ? 'Z' : 'D'));
    }

    static boolean setOrientationLocked(Context c, Device device, boolean locked) {
        return device.ios() && Device.current(c) == device && device.installed(c)
                && signal(new File(device.home(c), "quick-actions.fifo"), (byte)(locked ? 'R' : 'r'));
    }

    static boolean openAppleLink(Context c, byte[] message) {
        return Device.current(c) == Device.PHONE && Device.PHONE.installed(c)
                && signal(new File(Device.PHONE.home(c), "quick-actions.fifo"), message);
    }

    private static boolean signal(File fifo, byte command) {
        return signal(fifo, new byte[]{command});
    }

    private static boolean signal(File fifo, byte[] message) {
        try {
            FileDescriptor fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW, 0);
            try { return OsConstants.S_ISFIFO(Os.fstat(fd).st_mode) && Os.write(fd, message, 0, message.length) == message.length; }
            finally { Os.close(fd); }
        } catch (ErrnoException | IOException e) {
            Log.i(TAG, "Guest FIFO unavailable: " + e.getMessage());
            return false;
        }
    }

    private static void toast(Context c, String text) {
        Log.w(TAG, text);
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(c, text, Toast.LENGTH_LONG).show());
    }
}
