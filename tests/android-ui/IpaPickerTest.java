// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Looper;
import android.provider.OpenableColumns;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

/** A local provider that holds the display-name query until the test lets it finish. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {36, 37}, qualifiers = "en-rUS-w360dp-h772dp-xxhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class IpaPickerTest {
    private static final String AUTHORITY = "dev.idroid.tests.ipa";
    private final Uri ONE = Uri.parse("content://" + AUTHORITY + "/first");
    private final Uri TWO = Uri.parse("content://" + AUTHORITY + "/second");
    private final Uri BAD = Uri.parse("content://" + AUTHORITY + "/other");
    private SlowProvider provider;

    public static class SlowProvider extends ContentProvider {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicInteger queries = new AtomicInteger();
        volatile boolean onMain;
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri u) { return "application/octet-stream"; }
        @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
        @Override public Cursor query(Uri u, String[] columns, String s, String[] a, String order) {
            onMain |= Looper.getMainLooper() == Looper.myLooper();
            queries.incrementAndGet();
            started.countDown();
            try {
                if (!onMain && !release.await(20, TimeUnit.SECONDS)) throw new AssertionError("provider timeout");
                MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME});
                String path = u.getLastPathSegment();
                cursor.addRow(new Object[]{"first".equals(path) ? "Mix.ipa" : "second".equals(path) ? "Song.TIPA"
                        : "unknown".equals(path) ? null : "other.apk"});
                return cursor;
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                finished.countDown();
            }
        }
    }

    @Before public void prepare() throws Exception {
        Path files = RuntimeEnvironment.getApplication().getFilesDir().toPath();
        Files.createDirectories(files.resolve("root/sbin"));
        Files.createFile(files.resolve("root/sbin/launchd"));
        Files.createFile(files.resolve("setup-by-script"));
        provider = Robolectric.buildContentProvider(SlowProvider.class).create(AUTHORITY).get();
    }

    private static Intent files(Uri... uris) {
        ClipData clip = ClipData.newRawUri(null, uris[0]);
        for (int i = 1; i < uris.length; i++) clip.addItem(new ClipData.Item(uris[i]));
        Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/octet-stream");
        intent.setClipData(clip);
        return intent;
    }

    private static void awaitFinish(InstallActivity activity) throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!activity.isFinishing() && System.nanoTime() < limit) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        assertTrue(activity.isFinishing());
    }

    private Dialog progress(InstallActivity activity) throws Exception {
        assertTrue(provider.started.await(10, TimeUnit.SECONDS));
        assertFalse(provider.onMain);
        assertFalse(activity.isFinishing());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(550));
        Dialog dialog = ShadowDialog.getLatestDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        return dialog;
    }

    @Test public void oneLookupPerDistinctFileAndOnlyValidGrantsForwarded() throws Exception {
        var controller = Robolectric.buildActivity(InstallActivity.class, files(ONE, ONE, BAD, TWO)).setup();
        InstallActivity activity = controller.get();
        try {
            Dialog dialog = progress(activity);
            assertNull(shadowOf(activity).getNextStartedActivity());
            provider.release.countDown();
            awaitFinish(activity);
            assertFalse(dialog.isShowing());
            assertEquals(3, provider.queries.get());
            assertFalse(provider.onMain);
            Intent sent = shadowOf(activity).getNextStartedActivity();
            assertNotNull(sent);
            assertEquals(Installer.ACTION, sent.getAction());
            assertTrue((sent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
            assertEquals(List.of(ONE, TWO), SharedFiles.clipFiles(sent.getClipData(), false));
            assertNull(InstallActivity.takeNames(new Intent(Installer.ACTION)));
            Map<Uri, String> names = InstallActivity.takeNames(sent);
            assertNotNull(names);
            assertEquals(2, names.size());
            assertFalse(names.containsKey(BAD));
            assertEquals("Mix.ipa", names.get(ONE));
            assertEquals("Song.TIPA", names.get(TWO));
            assertNull(InstallActivity.takeNames(sent));
            assertNull(shadowOf(activity).getNextStartedActivity());
        } finally {
            provider.release.countDown();
            controller.pause().stop().destroy();
        }
    }

    @Test public void cancelDuringProviderLookupDoesNotOpenTheGuest() throws Exception {
        var controller = Robolectric.buildActivity(InstallActivity.class, files(ONE, TWO)).setup();
        InstallActivity activity = controller.get();
        try {
            progress(activity).cancel();
            awaitFinish(activity);
            controller.pause().stop().destroy();
        } finally {
            provider.release.countDown();
        }
        assertTrue(provider.finished.await(10, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, provider.queries.get());
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void missingProviderNameIsHandedToTheContentCheck() throws Exception {
        provider.release.countDown();
        Uri unknown = Uri.parse("content://" + AUTHORITY + "/unknown");
        Intent view = new Intent(Intent.ACTION_VIEW, unknown);
        var controller = Robolectric.buildActivity(InstallActivity.class, view).setup();
        InstallActivity activity = controller.get();
        awaitFinish(activity);
        assertEquals(1, provider.queries.get());
        Intent sent = shadowOf(activity).getNextStartedActivity();
        assertNotNull(sent);
        assertEquals(List.of(unknown), SharedFiles.clipFiles(sent.getClipData(), false));
        Map<Uri, String> names = InstallActivity.takeNames(sent);
        assertNotNull(names);
        assertTrue(names.containsKey(unknown));
        assertNull(names.get(unknown));
        controller.pause().stop().destroy();
    }

    @Test public void invalidFileDoesNotStartTheGuest() throws Exception {
        provider.release.countDown();
        var controller = Robolectric.buildActivity(InstallActivity.class, files(BAD)).setup();
        InstallActivity activity = controller.get();
        awaitFinish(activity);
        assertFalse(provider.onMain);
        assertEquals(1, provider.queries.get());
        assertNull(shadowOf(activity).getNextStartedActivity());
        controller.pause().stop().destroy();
    }
}
