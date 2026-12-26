// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

// No guest, credentials or remote requests. Use the actual Android dialogs
// and a disposable app directory. Do not start the kernel or open its FIFOs.
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {36, 37}, qualifiers = "en-rUS-w360dp-h772dp-xxhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class AppleAppsTest {
    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static Dialog latest() {
        idle();
        Dialog dialog = ShadowDialog.getLatestDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        return dialog;
    }

    private static TextView find(View view, String text) {
        if (view instanceof TextView label && label.getText().toString().equals(text)) return label;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); ++i) {
                TextView match = find(group.getChildAt(i), text);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static TextView row(String text) {
        TextView view = find(latest().getWindow().getDecorView(), text);
        assertNotNull(text, view);
        return view;
    }

    private static TextView row(int res) {
        return row(RuntimeEnvironment.getApplication().getString(res));
    }

    private static void tap(int res) {
        assertTrue(row(res).performClick());
        idle();
    }

    private static void prepare() throws IOException {
        Application app = RuntimeEnvironment.getApplication();
        assertEquals("dev.shahrdazri.s23lab", app.getPackageName());
        Path files = app.getFilesDir().toPath();
        Files.createDirectories(files.resolve("root/sbin"));
        Files.createFile(files.resolve("root/sbin/launchd"));
        Files.createFile(files.resolve("setup-by-script"));
    }

    @Test public void menuAndConsent() throws IOException {
        prepare();
        for (String density : new String[]{"xhdpi", "xxhdpi", "xxxhdpi"}) {
            RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h772dp-" + density);
            MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
            DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            int scale = metrics.densityDpi / 160;
            assertEquals(360 * scale, metrics.widthPixels);
            assertEquals(772 * scale, metrics.heightPixels);
            PanelView panel = new PanelView(activity);
            GuestQuickActions actions = new GuestQuickActions(activity, panel);
            actions.setActive(true);
            for (int id : new int[]{R.string.apple_settings, R.string.apple_store, R.string.apple_store_account,
                                    R.string.apple_testflight, R.string.apple_create, R.string.apple_link,
                                    R.string.apple_check}) {
                actions.showApps(null);
                Dialog choices = latest();
                tap(id);
                assertFalse(choices.isShowing());
                row(R.string.apple_wait);
                latest().cancel();
                idle();
                ReflectionHelpers.setField(panel, "ready", true);
                actions.homeReady();
                idle();
                assertFalse(ShadowDialog.getLatestDialog().isShowing());
                ReflectionHelpers.setField(panel, "ready", false);
            }
            actions.showApps(null);
            tap(R.string.apple_web);
            row("account.apple.com");
            row("iCloud.com");
            latest().cancel();
            idle();
            actions.showApps(null);
            tap(R.string.apple_link);
            ReflectionHelpers.setField(panel, "ready", true);
            actions.homeReady();
            Dialog link = latest();
            EditText field = (EditText) row("");
            assertFalse(field.isSaveEnabled());
            field.setText("https://apps.apple.com.example.org/app/id123");
            tap(R.string.apple_link_open);
            assertNotNull(field.getError());
            assertTrue(link.isShowing());
            link.cancel();
            idle();
            actions.showApps(null);
            tap(R.string.apple_check);
            Dialog check = latest();
            String message = ((TextView) check.findViewById(android.R.id.message)).getText().toString();
            for (String host : new String[]{"account.apple.com", "appleid.cdn-apple.com", "idmsa.apple.com",
                    "gsa.apple.com", "apps.apple.com", "testflight.apple.com", "icloud.com", "itunes.apple.com"})
                assertTrue(host, message.contains(host));
            check.cancel();
            idle();
            actions.setActive(false);
        }
    }

    @Test public void showConditionalTweakAdviceForTheRunningBootOnly() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(activity);
        ReflectionHelpers.setField(panel, "ready", true);
        GuestQuickActions actions = new GuestQuickActions(activity, panel);
        int boot = Kernel.generation();
        ReflectionHelpers.setStaticField(Kernel.class, "accountCautionBoot", boot);
        String prefix = activity.getString(R.string.apple_tweaks_help) + "\n\n";
        actions.setActive(true);
        actions.showApps(null);
        row(prefix + activity.getString(R.string.apple_apps_help));
        tap(R.string.apple_web);
        row(prefix + activity.getString(R.string.apple_web_help));
        latest().cancel();
        idle();
        actions.showApps(null);
        tap(R.string.apple_link);
        row(prefix + activity.getString(R.string.apple_link_help));
        latest().cancel();
        idle();
        ReflectionHelpers.setStaticField(Kernel.class, "generation", boot + 1);
        assertFalse(Kernel.accountCaution(boot));
        actions.showApps(null);
        row(R.string.apple_apps_help);
        actions.setActive(false);
    }

    @Test public void showGraphicsDriverOnlyOnAnAffectedUltraBoot() throws IOException {
        prepare();
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setDevice("dm3q");
        ShadowBuild.setModel("SM-S918B");
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        Path libs = Files.createDirectory(activity.getFilesDir().toPath().resolve("test-libs"));
        activity.getApplicationInfo().nativeLibraryDir = libs.toString();
        Files.createFile(libs.resolve("libidroid_vulkan.so"));
        Files.createFile(libs.resolve(Gpu.TURNIP));
        PanelView panel = new PanelView(activity);
        ReflectionHelpers.setField(panel, "ready", true);
        GuestQuickActions actions = new GuestQuickActions(activity, panel);
        actions.setActive(true);
        BootStats stats = Kernel.stats = new BootStats(0, 0);
        stats.cpuCompositor = true;
        for (int step = 0; step < 3; step++) {
            if (step == 1) stats.launched = 1;
            if (step == 2) stats.cpuCompositor = false;
            actions.showApps(null);
            if (step == 1) {
                row(activity.getString(R.string.apple_apps_help) + "\n\n" + activity.getString(R.string.apple_store_graphics));
                tap(R.string.settings_gpu_driver);
                Intent open = shadowOf(activity).getNextStartedActivity();
                assertNotNull(open);
                assertEquals(SettingsActivity.class.getName(), open.getComponent().getClassName());
                assertEquals("DISPLAY", open.getStringExtra("page"));
                assertEquals(activity.getString(R.string.settings_gpu_driver), open.getStringExtra("focus"));
                assertEquals(Gpu.DriverMode.AUTO, Gpu.DriverMode.current(activity));
            } else {
                row(R.string.apple_apps_help);
                latest().cancel();
                idle();
            }
        }
        stats.cpuCompositor = true;
        stats.failed = true;
        assertFalse(stats.usesCpuCompositor());
        actions.setActive(false);
        Kernel.stats = null;
    }

    @Test public void publicCatalogOpensInAndroidBeforeHomeWithNoUserData() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(activity);
        GuestQuickActions actions = new GuestQuickActions(activity, panel);
        actions.setActive(true);
        actions.showApps(null);
        Dialog choices = latest();
        assertNull(shadowOf(activity).getNextStartedActivity());
        tap(R.string.apple_catalog);
        assertFalse(choices.isShowing());
        Intent catalog = shadowOf(activity).getNextStartedActivity();
        assertNotNull(catalog);
        assertEquals(Intent.ACTION_VIEW, catalog.getAction());
        assertTrue(catalog.hasCategory(Intent.CATEGORY_BROWSABLE));
        assertEquals("https://apps.apple.com/", catalog.getDataString());
        assertNull(catalog.getClipData());
        assertNull(catalog.getExtras());
        assertNull(catalog.getComponent());
        assertNull(AppleLink.fromView(catalog.getDataString()));
        ReflectionHelpers.setField(panel, "ready", true);
        actions.homeReady();
        idle();
        assertNull(shadowOf(activity).getNextStartedActivity());
        actions.setActive(false);
    }

    private static void inspectHelper(Application app, Path root) {
        // This test APK has no libfwprep.so. Stop before download or extraction.
        assertFalse(new File(app.getApplicationInfo().nativeLibraryDir, "libfwprep.so").exists());
        ReflectionHelpers.callStaticMethod(GuestFiles.class, "appCryptex",
                ClassParameter.from(Context.class, app), ClassParameter.from(File.class, root.toFile()),
                ClassParameter.from(Device.class, Device.PHONE));
    }

    private static NetworkCheck pendingCheck() {
        NetworkCheck check = ReflectionHelpers.callConstructor(NetworkCheck.class,
                ClassParameter.from(Device.class, Device.PHONE), ClassParameter.from(boolean.class, true));
        ReflectionHelpers.setStaticField(NetworkCheck.class, "current", check);
        return check;
    }

    @Test public void oldAppleServiceReportDoesNotFollowAnIphoneRestart() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        NetworkCheck check = pendingCheck();
        ReflectionHelpers.setField(check, "unseen", "old service result");
        NetworkCheck.showApple(activity);
        row(activity.getString(R.string.net_previous, "old service result"));
        latest().cancel();
        idle();
        check = pendingCheck();
        ReflectionHelpers.setField(check, "unseen", "old service result");
        ReflectionHelpers.setStaticField(Kernel.class, "generation", Kernel.generation() + 1);
        NetworkCheck.showApple(activity);
        row(R.string.net_run);
        latest().cancel();
        idle();
    }

    @Test public void lateAppleServiceReportCannotDescribeTheNextNetwork() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        NetworkCheck check = pendingCheck();
        NetworkCheck.showApple(activity);
        Dialog running = latest();
        ReflectionHelpers.setField(check, "missingHelper", true);
        ReflectionHelpers.setStaticField(NetworkLink.class, "defaultGeneration", NetworkLink.defaultGeneration() + 1);
        ReflectionHelpers.callInstanceMethod(check, "finish", ClassParameter.from(String.class, "old service result"));
        row(R.string.apple_check_changed);
        assertTrue(running.isShowing());
        assertNull(find(running.getWindow().getDecorView(), "old service result"));
        assertNull(find(running.getWindow().getDecorView(), activity.getString(R.string.apple_repair)));
        running.cancel();
        idle();
        NetworkCheck.showApple(activity);
        row(R.string.net_run);
        latest().cancel();
        idle();
    }

    @Test public void offerLocalRepairOnlyForThisBoot() throws IOException {
        prepare();
        Application app = RuntimeEnvironment.getApplication();
        Path root = app.getFilesDir().toPath().resolve("root");
        Path version = root.resolve("System/Library/CoreServices/SystemVersion.plist");
        Files.createDirectories(version.getParent());
        inspectHelper(app, root);
        int boot = Kernel.generation();
        assertFalse(GuestFiles.signInHelperMissing(boot));
        Files.writeString(version, "<plist><dict><key>ProductBuildVersion</key><string>"
                + Device.PHONE.build + "</string></dict></plist>");
        inspectHelper(app, root);
        assertTrue(GuestFiles.signInHelperMissing(boot));
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(activity);
        GuestQuickActions actions = new GuestQuickActions(activity, panel);
        actions.setActive(true);
        actions.showApps(null);
        String repair = app.getString(R.string.apple_repair);
        assertNull(find(latest().getWindow().getDecorView(), repair));
        latest().cancel();
        idle();
        ReflectionHelpers.setField(panel, "ready", true);
        actions.showApps(null);
        row(R.string.apple_settings);
        tap(R.string.apple_repair);
        row(R.string.apple_repair_prepare);
        latest().cancel();
        idle();
        actions.showApps(null);
        ReflectionHelpers.setStaticField(Kernel.class, "generation", boot + 1);
        tap(R.string.apple_repair);
        assertFalse(ShadowDialog.getLatestDialog().isShowing());
        actions.showApps(null);
        assertNull(find(latest().getWindow().getDecorView(), repair));
        actions.setActive(false);
    }

    @Test public void reviewSharedProductOnce() throws IOException {
        reviewOnce("https://apps.apple.com/us/app/garageband/id408709785?ignored=1",
                "text/plain", "https://apps.apple.com/app/id408709785");
    }

    @Test public void reviewCatalogPageWithDirectionMarkOnce() throws IOException {
        reviewOnce("\u200eTestFlight App - App Store\r\nhttps://apps.apple.com/us/app/testflight/id899247664?mt=8",
                "text/plain", "https://apps.apple.com/app/id899247664");
    }

    @Test public void reviewTitledInvitationOnce() throws IOException {
        reviewOnce("Sample App – TestFlight\r\nhttps://testflight.apple.com/join/ABcd0123?source=test",
                "text/plain; charset=utf-8", "https://testflight.apple.com/join/ABcd0123");
    }

    private void reviewOnce(String address, String type, String expected) throws IOException {
        Intent intent = new Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_TEXT, address);
        reviewOnce(intent, expected);
    }

    private static Intent browser(String url) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
    }

    @Test public void reviewBrowserProductOnce() throws IOException {
        reviewOnce(browser("https://apps.apple.com/us/app/garageband/id408709785?source=browser#reviews"),
                "https://apps.apple.com/app/id408709785");
    }

    @Test public void reviewBrowserInvitationOnce() throws IOException {
        Intent link = browser("https://testflight.apple.com/join/ABcd0123?source=browser");
        link.setClipData(ClipData.newRawUri("same", link.getData()));
        reviewOnce(link, "https://testflight.apple.com/join/ABcd0123");
    }

    @Test public void rejectNonProductAndMixedViews() throws IOException {
        prepare();
        String valid = "https://apps.apple.com/app/id899247664";
        Uri other = Uri.parse("content://other/doc");
        Intent mixed = browser(valid);
        mixed.setClipData(ClipData.newRawUri("other", other));
        Intent two = browser(valid);
        ClipData clips = ClipData.newRawUri("matching", two.getData());
        clips.addItem(new ClipData.Item(other));
        two.setClipData(clips);
        for (Intent intent : new Intent[] {
                browser("https://apps.apple.com.evil.example/app/id1"),
                browser("https://apps.apple.com/us/account"),
                browser("http://testflight.apple.com/join/ABcd0123"),
                browser("content://other/doc"),
                browser(valid).putExtra(Intent.EXTRA_STREAM, other),
                browser(valid).putExtra(Intent.EXTRA_TEXT, valid),
                mixed, two}) {
            SendActivity activity = Robolectric.buildActivity(SendActivity.class, intent).create().get();
            assertTrue(activity.isFinishing());
            assertNull(shadowOf(activity).getNextStartedActivity());
        }
    }

    private void reviewOnce(Intent intent, String expected) throws IOException {
        prepare();
        SendActivity share = Robolectric.buildActivity(SendActivity.class, intent).create().get();
        assertTrue(share.isFinishing());
        Intent launch = shadowOf(share).getNextStartedActivity();
        assertNotNull(launch);
        assertEquals(GuestQuickActions.APPS, launch.getAction());
        assertNull(launch.getData());
        assertNull(launch.getClipData());
        assertEquals(1, launch.getExtras().size());
        assertFalse(launch.hasExtra(Intent.EXTRA_TEXT));
        assertFalse(launch.hasExtra(Intent.EXTRA_SUBJECT));
        String key = launch.getStringExtra(GuestQuickActions.APP_REFERENCE);
        assertNotNull(key);
        assertFalse(key.contains("apple"));
        assertFalse(key.contains("ABcd0123"));
        MainActivity main = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(main);
        ReflectionHelpers.setField(panel, "ready", true);
        GuestQuickActions actions = new GuestQuickActions(main, panel);
        actions.setActive(true);
        actions.showApps(key);
        row(expected);
        latest().cancel();
        idle();
        actions.showApps(key);
        row(R.string.apple_store);
        latest().cancel();
        idle();
        actions.setActive(false);
    }

    private static String share(MainActivity main, String url) {
        GuestQuickActions.shareLink(main, url);
        Intent launch = shadowOf(main).getNextStartedActivity();
        assertNotNull(launch);
        String key = launch.getStringExtra(GuestQuickActions.APP_REFERENCE);
        assertNotNull(key);
        return key;
    }

    @Test public void newShareReplacesAWaitingLinkAndCancellationConsumesIt() throws IOException {
        prepare();
        MainActivity main = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(main);
        GuestQuickActions actions = new GuestQuickActions(main, panel);
        actions.setActive(true);
        String app = "https://apps.apple.com/app/id408709785";
        String invite = "https://testflight.apple.com/join/ABcd0123";
        String first = share(main, app);
        actions.showApps(first);
        row(R.string.apple_wait);
        String second = share(main, invite);
        actions.showApps(second);
        row(R.string.apple_wait);
        actions.showApps(first);  // late delivery cannot replace the new share
        ReflectionHelpers.setField(panel, "ready", true);
        actions.homeReady();
        row(invite);
        assertNull(find(latest().getWindow().getDecorView(), app));
        latest().cancel();
        idle();
        ReflectionHelpers.setField(panel, "ready", false);
        String cancelled = share(main, invite);
        actions.showApps(cancelled);
        row(R.string.apple_wait);
        latest().cancel();
        idle();
        ReflectionHelpers.setField(panel, "ready", true);
        actions.homeReady();
        actions.showApps(cancelled);
        row(R.string.apple_store);
        assertNull(find(latest().getWindow().getDecorView(), invite));
        assertNull(shadowOf(main).getNextStartedActivity());
        actions.setActive(false);
    }

    @Test public void expiredShareDuringStartupOffersPasteWithoutRevealingIt() throws IOException {
        prepare();
        MainActivity main = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(main);
        GuestQuickActions actions = new GuestQuickActions(main, panel);
        actions.setActive(true);
        String invite = "https://testflight.apple.com/join/ABcd0123";
        actions.showApps(share(main, invite));
        row(R.string.apple_wait);
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(AppleLink.Share.LIFETIME_MS));
        ReflectionHelpers.setField(panel, "ready", true);
        actions.homeReady();
        row(R.string.apple_link_expired);
        assertNull(find(latest().getWindow().getDecorView(), invite));
        assertNull(shadowOf(main).getNextStartedActivity());
        actions.setActive(false);
    }

    public static class PanelActivity extends MainActivity {
        boolean focus = true;
        boolean small;
        @Override public boolean hasWindowFocus() { return focus; }
        @Override public boolean isInPictureInPictureMode() { return small; }
    }

    private static boolean dispatch(PanelActivity activity, boolean resumed) {
        ReflectionHelpers.setField(activity, "resumed", resumed);
        ReflectionHelpers.callInstanceMethod(activity, "showQuickActions");
        idle();
        return ReflectionHelpers.getField(activity, "pendingQuickActions");
    }

    @Test public void focusBeforeResume() {
        PanelActivity activity = Robolectric.buildActivity(PanelActivity.class).get();
        GuestQuickActions actions = new GuestQuickActions(activity, new PanelView(activity));
        ReflectionHelpers.setField(activity, "quickActions", actions);
        ReflectionHelpers.callInstanceMethod(activity, "handleQuickActions",
                ReflectionHelpers.ClassParameter.from(Intent.class, new Intent(GuestQuickActions.APPS)));
        assertTrue(dispatch(activity, false));
        activity.small = true;
        assertTrue(dispatch(activity, true));
        actions.setActive(true);
        activity.small = false;
        activity.focus = false;
        assertTrue(dispatch(activity, true));
        activity.focus = true;
        assertFalse(dispatch(activity, true));
        row(R.string.apple_store);
        latest().dismiss();
        assertFalse(dispatch(activity, true));
        assertFalse(ShadowDialog.getLatestDialog().isShowing());
        actions.setActive(false);
    }
}
