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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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

    @Test public void bundledFinderRequiresConfirmationAndTheSameInstalledPhone() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        File home = Device.PHONE.home(activity);
        File inbox = new InstallJobs(home).inbox;
        boolean included = java.util.Arrays.asList(activity.getAssets().list("")).contains("AppFinder.ipa");
        assertEquals(included, Installer.hasAppFinder(activity));
        Dialog before = ShadowDialog.getLatestDialog();
        Installer.confirmAppFinder(activity);
        if (included) {
            row(R.string.finder_title);
            row(R.string.finder_confirm);
            tap(android.R.string.cancel);
            assertFalse(inbox.exists());
            Installer.confirmAppFinder(activity);
            Files.delete(new File(home, "root/sbin/launchd").toPath());
            tap(R.string.helper_install);
        } else {
            assertSame(before, ShadowDialog.getLatestDialog());
        }
        assertFalse(inbox.exists());
        assertNull(shadowOf(activity).getNextStartedActivity());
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
                    "gsa.apple.com", "apps.apple.com", "testflight.apple.com", "icloud.com", "itunes.apple.com",
                    "amp-api-edge.apps.apple.com", "is1-ssl.mzstatic.com", "apptrailers.itunes.apple.com"})
                assertTrue(host, message.contains(host));
            assertTrue(message.contains(check.getContext().getString(R.string.apple_content_consent)));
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

    @Test public void externalAccountPagesAreOptionalAndIsolatedFromIos() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        PanelView panel = new PanelView(activity);
        GuestQuickActions actions = new GuestQuickActions(activity, panel);
        actions.setActive(true);
        String[] labels = {"account.apple.com", activity.getString(R.string.apple_create), "iCloud.com"};
        String[] urls = {"https://account.apple.com/", "https://account.apple.com/account", "https://www.icloud.com/"};
        for (int i = 0; i < labels.length; i++) {
            actions.showApps(null);
            tap(R.string.apple_web);
            row(R.string.apple_web_help);
            tap(R.string.apple_android);
            row(R.string.apple_android_help);
            assertNull(shadowOf(activity).getNextStartedActivity());
            assertTrue(row(labels[i]).performClick());
            idle();
            Intent page = shadowOf(activity).getNextStartedActivity();
            assertNotNull(page);
            assertEquals(Intent.ACTION_VIEW, page.getAction());
            assertTrue(page.hasCategory(Intent.CATEGORY_BROWSABLE));
            assertEquals(urls[i], page.getDataString());
            assertNull(page.getExtras());
            assertNull(page.getClipData());
            assertNull(page.getComponent());
            assertNull(AppleLink.fromView(page.getDataString()));
            assertFalse(ShadowDialog.getLatestDialog().isShowing());
        }
        actions.showApps(null);
        tap(R.string.apple_web);
        tap(R.string.apple_android);
        tap(android.R.string.cancel);
        assertNull(shadowOf(activity).getNextStartedActivity());
        actions.showApps(null);
        tap(R.string.apple_web);
        assertTrue(row("account.apple.com").performClick());
        idle();
        row(R.string.apple_wait);
        assertNull(shadowOf(activity).getNextStartedActivity());
        actions.setActive(false);
        actions.homeReady();
        idle();
        assertNull(shadowOf(activity).getNextStartedActivity());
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

    private static final String PRODUCT = "{\"kind\":\"software\",\"trackName\":\"TestFlight\","
            + "\"artistName\":\"Apple\",\"trackId\":899247664,"
            + "\"trackViewUrl\":\"https://apps.apple.com/us/app/testflight/id899247664?uo=4\"}";
    private static final String SEARCH = "{\"resultCount\":1,\"results\":[" + PRODUCT + "]}";
    private static final String DETAILED = SEARCH.replace("\"kind\":",
            "\"version\":\"4.4.1\",\"minimumOsVersion\":\"16.0\",\"primaryGenreName\":\"Developer Tools\","
            + "\"price\":0.0,\"formattedPrice\":\"Free\",\"fileSizeBytes\":\"22933504\",\"kind\":");
    private static final String CHART = "{\"feed\":{\"country\":\"us\",\"results\":[{\"kind\":\"apps\","
            + "\"id\":\"408709785\",\"name\":\"GarageBand\",\"artistName\":\"Apple\","
            + "\"url\":\"https://apps.apple.com/us/app/garageband/id408709785\"}]}}";

    @Test public void catalogRestrictsUrlsRegionsAndResults() throws Exception {
        AppleCatalog search = new AppleCatalog(AppleCatalog.Page.SEARCH, "US", " A&B + 音楽 ");
        assertEquals("https://itunes.apple.com/search?term=A%26B+%2B+%E9%9F%B3%E6%A5%BD"
                + "&country=us&media=software&entity=software&limit=10", search.url().toString());
        assertEquals("US", AppleCatalog.initialRegion(Locale.ROOT));
        assertEquals("JP", AppleCatalog.initialRegion(Locale.JAPAN));
        assertEquals("US", AppleCatalog.initialRegion(new Locale("en", "ZZ")));
        assertEquals("XK", AppleCatalog.initialRegion(new Locale("sq", "XK")));
        assertTrue(AppleCatalog.validRegion("xk"));
        assertTrue(AppleCatalog.validRegion("de"));
        assertFalse(AppleCatalog.validRegion("zz"));
        for (String value : new String[]{"uS!", "üa", "u/s", "Kr", "UK?", "zz", "", null})
            assertThrows(IllegalArgumentException.class, () -> new AppleCatalog(AppleCatalog.Page.FREE, value, ""));
        for (String value : new String[]{"testflight.apple.com/join/AbCd1234", "https://secret.invalid/",
                "a\nb", "\nkeyboard", "a\u202eb", "test".repeat(30), " ".repeat(100) + "a", "", " ", null}) {
            assertFalse(AppleCatalog.validTerm(value));
            assertThrows(IllegalArgumentException.class,
                    () -> new AppleCatalog(AppleCatalog.Page.SEARCH, "us", value));
        }
        List<AppleCatalog.Item> items = search.parse(SEARCH);
        assertEquals(1, items.size());
        assertEquals("https://apps.apple.com/us/app/id899247664", items.get(0).url);
        assertEquals("[s899247664]", new String(AppleLink.command(items.get(0).url), java.nio.charset.StandardCharsets.US_ASCII));
        assertEquals(1, search.parse("{\"resultCount\":2,\"results\":[" + PRODUCT + "," + PRODUCT + "]}").size());
        assertTrue(search.parse("{\"resultCount\":0,\"results\":[]}").isEmpty());
        for (String invalid : new String[]{"", CHART, SEARCH.replace("Count\":1", "Count\":2"),
                SEARCH.replace("software", "music"), SEARCH.replace("TestFlight", "bad\\nname"),
                SEARCH.replace("TestFlight", "bad\\u202ename"), SEARCH.replace("apps.apple.com", "apps.apple.com.invalid"),
                SEARCH.replace("id899247664", "id899247665"), SEARCH.replace("https://", "http://"),
                SEARCH.replace(":899247664", ":899247664.0")})
            assertThrows(IOException.class, () -> search.parse(invalid));
        for (AppleCatalog.Page page : new AppleCatalog.Page[]{AppleCatalog.Page.FREE, AppleCatalog.Page.PAID}) {
            AppleCatalog chart = new AppleCatalog(page, "us", "never_send_this");
            assertEquals("", chart.term);
            assertEquals("https://rss.marketingtools.apple.com/api/v2/us/apps/top-"
                    + (page == AppleCatalog.Page.FREE ? "free" : "paid") + "/25/apps.json", chart.url().toString());
            assertEquals("GarageBand", chart.parse(CHART).get(0).name);
            assertThrows(IOException.class, () -> chart.parse(CHART.replace("\"us\"", "\"gb\"")));
            assertThrows(IOException.class, () -> chart.parse(SEARCH));
        }
        byte[] oversized = new byte[AppleCatalog.MAX_BYTES + 1];
        assertThrows(IOException.class, () -> AppleCatalog.read(new java.io.ByteArrayInputStream(oversized), System.nanoTime()));
        long now = System.nanoTime();
        AppleCatalog.reserveSearch(now);
        assertThrows(AppleCatalog.TooFrequent.class, () -> AppleCatalog.reserveSearch(now + 2_999_999_999L));
        AppleCatalog.reserveSearch(now + 3_000_000_000L);
    }

    @Test public void optionalCatalogDetailsAreRegionalAndPlainText() throws Exception {
        AppleCatalog us = new AppleCatalog(AppleCatalog.Page.SEARCH, "US", "TestFlight");
        AppleCatalog.Item item = us.parse(DETAILED).get(0);
        assertEquals("Developer Tools", item.genre);
        assertEquals("4.4.1", item.version);
        assertEquals("16.0", item.minimumIOS);
        assertEquals(22933504L, item.bytes);
        assertEquals("Free", item.price);
        for (String invalid : new String[] { SEARCH, DETAILED.replace("/us/", "/gb/"), DETAILED
                .replace("4.4.1", "4..1").replace("16.0", "16.0\\n")
                .replace("22933504", "1000000000000000000000")
                .replace("Developer Tools", "D\\u202eTools").replace("Free", "Free\\n") }) {
            AppleCatalog.Item fallback = us.parse(invalid).get(0);
            assertNull(fallback.genre);
            assertNull(fallback.version);
            assertNull(fallback.minimumIOS);
            assertNull(fallback.price);
            assertEquals(0, fallback.bytes);
            assertEquals(item.url, fallback.url);
        }
        assertNull(us.parse(DETAILED.replace(":0.0,", ":-1,")).get(0).price);
        assertNull(us.parse(DETAILED.replace(":0.0,", ":\"0\",")).get(0).price);
        assertNull(us.parse(DETAILED.replace("Free", "https://test.invalid")).get(0).price);
    }

    @Test public void storeShortcutsUseFixedRegionSpecificIdsAndNeverTransmitTheSearchBox() throws Exception {
        AppleCatalog flight = new AppleCatalog(AppleCatalog.Page.TESTFLIGHT, "US", "unsent");
        assertEquals("", flight.term);
        assertEquals("https://itunes.apple.com/lookup?entity=software&id=899247664&country=us",
                flight.url().toString());
        assertEquals("Free", flight.parse(DETAILED).get(0).price);
        AppleCatalog band = new AppleCatalog(AppleCatalog.Page.GARAGEBAND, "JP", "unsent");
        assertEquals("https://itunes.apple.com/lookup?entity=software&id=408709785&country=jp",
                band.url().toString());
        assertThrows(IOException.class, () -> band.parse(DETAILED));
        assertThrows(IOException.class, () -> flight.parse(DETAILED.replace("899247664", "408709785")));
        assertThrows(IOException.class, () -> flight.parse("{\"resultCount\":2,\"results\":["
                + PRODUCT + "," + PRODUCT + "]}"));
        assertTrue(band.parse("{\"resultCount\":0,\"results\":[]}").isEmpty());
        assertEquals("https://apps.apple.com/jp/app/id408709785",
                band.parse(DETAILED.replace("899247664", "408709785").replace("TestFlight", "GarageBand")
                        .replace("/us/", "/jp/")).get(0).url);
    }

    @Test public void launcherCatalogWorksWithoutSetupAndDoesNotPassIncomingDataToAnyApp() throws IOException {
        Intent intent = new Intent(SettingsActivity.CATALOG)
                .setData(Uri.parse("https://testflight.apple.com/join/AbCd1234"))
                .putExtra(Intent.EXTRA_TEXT, "unsent text");
        var controller = Robolectric.buildActivity(SettingsActivity.class, intent);
        SettingsActivity activity = controller.get();
        // Robolectric leaves this unset. Settings enumerates the drivers in
        // the APK's library directory when building its search index.
        activity.getApplicationInfo().nativeLibraryDir =
                Files.createDirectory(activity.getFilesDir().toPath().resolve("test-libs")).toString();
        controller.create();
        row(R.string.catalog_title);
        row("");
        row("TestFlight");
        row("GarageBand");
        assertNull(activity.getIntent().getAction());
        assertNull(shadowOf(activity).getNextStartedActivity());
        Dialog dialog = latest();
        controller.start().resume().pause().stop();
        idle();
        assertFalse(dialog.isShowing());
        controller.destroy();
    }

    @Test public void webSectionsUseOnlyTheChosenRegionAndWaitForAnExplicitTap() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        AppleCatalogDialog dialog = new AppleCatalogDialog(activity, modal -> {}, url -> fail("guest"),
                query -> { throw new AssertionError("No lookup"); });
        dialog.show();
        ((EditText) row("")).setText("unsent text");
        row(activity.getString(R.string.catalog_region, "US")).performClick();
        ((EditText) row("US")).setText("jp");
        tap(android.R.string.ok);
        tap(R.string.catalog_sections);
        tap(R.string.back);
        row("unsent text");
        int[] labels = {R.string.catalog_today, R.string.catalog_apps, R.string.catalog_games};
        String[] paths = {"today", "apps", "games"};
        for (int i = 0; i < paths.length; i++) {
            if (i != 0) dialog.show();
            tap(R.string.catalog_sections);
            row("apps.apple.com · JP");
            assertNull(shadowOf(activity).getNextStartedActivity());
            tap(labels[i]);
            Intent chooser = shadowOf(activity).getNextStartedActivity();
            assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
            Intent view = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
            assertEquals(Intent.ACTION_VIEW, view.getAction());
            assertEquals("https://apps.apple.com/jp/iphone/" + paths[i], view.getDataString());
            assertTrue(view.hasCategory(Intent.CATEGORY_BROWSABLE));
            assertNull(view.getExtras());
            assertNull(shadowOf(activity).getNextStartedActivity());
        }
    }

    @Test public void directStoreOpensBeforeBootWithoutContactingApple() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        GuestQuickActions actions = new GuestQuickActions(activity, new PanelView(activity));
        actions.setActive(true);
        actions.show();
        row(R.string.apple_apps);
        tap(R.string.catalog_title);
        row("TestFlight");
        row("GarageBand");
        row(R.string.catalog_free);
        row(R.string.catalog_paid);
        assertNull(shadowOf(activity).getNextStartedActivity());
        actions.setActive(false);
        idle();
        assertFalse(ShadowDialog.getLatestDialog().isShowing());
    }

    @Test public void storeShortcutsOfferReviewAndKeepTheOfficialLinkWhenOffline() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        AtomicReference<String> opened = new AtomicReference<>();
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch flight = new CountDownLatch(1);
        CountDownLatch band = new CountDownLatch(1);
        new AppleCatalogDialog(activity, modal -> {}, opened::set, query -> {
            worker.set(Thread.currentThread());
            if (query.page == AppleCatalog.Page.TESTFLIGHT) {
                flight.countDown();
                return query.parse(DETAILED);
            }
            band.countDown();
            throw new java.net.UnknownHostException();
        }).show();
        ((EditText) row("")).setText("unsent");
        row("TestFlight").performClick();
        assertTrue(flight.await(5, TimeUnit.SECONDS));
        worker.get().join(5000);
        row(R.string.catalog_web);
        assertNull(opened.get());
        tap(R.string.back);
        row("unsent");
        row("GarageBand").performClick();
        assertTrue(band.await(5, TimeUnit.SECONDS));
        worker.get().join(5000);
        row(activity.getString(R.string.catalog_network) + "\nhttps://apps.apple.com/us/app/id408709785\n\n"
                + activity.getString(R.string.catalog_review));
        assertNull(opened.get());
        assertNull(shadowOf(activity).getNextStartedActivity());
        tap(R.string.apple_link_open);
        assertEquals("https://apps.apple.com/us/app/id408709785", opened.get());
    }

    @Test public void catalogDetailsShownBeforeAnyAction() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        new AppleCatalogDialog(activity, modal -> {}, url -> fail("No action requested"), query -> {
            worker.set(Thread.currentThread());
            started.countDown();
            return query.parse(DETAILED);
        }).show();
        ((EditText) row("")).setText("TestFlight");
        tap(R.string.catalog_search);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        worker.get().join(5000);
        assertFalse(worker.get().isAlive());
        row("TestFlight\nApple · Free").performClick();
        row("Apple · Developer Tools · Free\n" + activity.getString(R.string.settings_version, "4.4.1")
                + " · iOS ≥ 16.0\n" + activity.getString(R.string.welcome_download,
                android.text.format.Formatter.formatShortFileSize(activity, 22933504L))
                + "\nhttps://apps.apple.com/us/app/id899247664\n\n" + activity.getString(R.string.catalog_review));
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void catalogBeforeHomeIsExplicitAndRegionOnlyChangesSearch() throws IOException {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        GuestQuickActions actions = new GuestQuickActions(activity, new PanelView(activity));
        actions.setActive(true);
        actions.showApps(null);
        tap(R.string.catalog_title);
        EditText input = (EditText) row("");
        assertFalse(input.isSaveEnabled());
        input.setText("https://testflight.apple.com/join/AbCd1234");
        tap(R.string.catalog_search);
        assertNotNull(input.getError());
        input.setText("music".repeat(21));
        tap(R.string.catalog_search);
        assertNotNull(input.getError());
        input.setText("piano");
        row(activity.getString(R.string.catalog_region, AppleCatalog.initialRegion(Locale.getDefault()))).performClick();
        EditText region = (EditText) row(AppleCatalog.initialRegion(Locale.getDefault()));
        region.setText("zz");
        tap(android.R.string.ok);
        assertNotNull(region.getError());
        region.setText("USA");
        tap(android.R.string.ok);
        assertNotNull(region.getError());
        region.setText("jp");
        tap(android.R.string.ok);
        row("piano");
        row(activity.getString(R.string.catalog_region, "JP"));
        assertNull(shadowOf(activity).getNextStartedActivity());
        actions.setActive(false);
        idle();
        assertFalse(ShadowDialog.getLatestDialog().isShowing());
    }

    @Test public void catalogReviewOpensOnlyOneSelectedItemAndIgnoresLateReplies() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        AtomicReference<String> opened = new AtomicReference<>();
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch chartStarted = new CountDownLatch(1);
        CountDownLatch chartInterrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AppleCatalogDialog dialog = new AppleCatalogDialog(activity, modal -> {}, opened::set, query -> {
            worker.set(Thread.currentThread());
            started.countDown();
            if (query.page != AppleCatalog.Page.SEARCH) {
                chartStarted.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException expected) {
                    chartInterrupted.countDown();
                    // Simulate a non-cancellable read that completes after Cancel.
                }
            }
            return query.parse(query.page == AppleCatalog.Page.SEARCH ? SEARCH : CHART);
        });
        dialog.show();
        ((EditText) row("")).setText("TestFlight");
        tap(R.string.catalog_search);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        worker.get().join(5000);
        assertFalse(worker.get().isAlive());
        row("TestFlight\nApple").performClick();
        row(R.string.apple_link_open);
        assertNull(opened.get());
        tap(R.string.back);
        row("TestFlight\nApple").performClick();
        tap(R.string.apple_link_open);
        assertEquals("https://apps.apple.com/" + AppleCatalog.initialRegion(Locale.getDefault()).toLowerCase(Locale.ROOT)
                + "/app/id899247664", opened.get());
        assertNull(shadowOf(activity).getNextStartedActivity());
        opened.set(null);
        dialog.show();
        tap(R.string.catalog_free);
        assertTrue(chartStarted.await(5, TimeUnit.SECONDS));
        Dialog busy = latest();
        row(R.string.catalog_loading);
        tap(android.R.string.cancel);
        idle();
        assertTrue(chartInterrupted.await(1, TimeUnit.SECONDS));
        release.countDown();
        worker.get().join(5000);
        assertFalse(worker.get().isAlive());
        idle();
        assertSame(busy, ShadowDialog.getLatestDialog());
        assertFalse(busy.isShowing());
        assertNull(opened.get());
    }

    @Test public void catalogRetriesOnlyAnInitialDnsFailureAndKeepsTheDeadline() throws Exception {
        AppleCatalog request = new AppleCatalog(AppleCatalog.Page.FREE, "us", null);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        long[] started = new long[1];
        List<AppleCatalog.Item> result = request.withDnsRecovery(start -> {
            if (calls.incrementAndGet() == 1) {
                started[0] = start;
                throw new java.net.UnknownHostException("temporary");
            }
            assertEquals(started[0], start);
            return request.parse(CHART);
        });
        assertEquals(2, calls.get());
        assertEquals("GarageBand", result.get(0).name);
        for (IOException failure : new IOException[]{new javax.net.ssl.SSLException("tls"),
                new java.net.SocketTimeoutException(), new java.net.ConnectException(), new AppleCatalog.TooFrequent()}) {
            calls.set(0);
            assertSame(failure, assertThrows(IOException.class, () -> request.withDnsRecovery(start -> {
                calls.incrementAndGet();
                throw failure;
            })));
            assertEquals(1, calls.get());
        }
        calls.set(0);
        assertThrows(java.net.UnknownHostException.class, () -> request.withDnsRecovery(start -> {
            calls.incrementAndGet();
            throw new java.net.UnknownHostException();
        }));
        assertEquals(2, calls.get());
    }

    @Test public void closingCatalogCancelsTheDnsWait() throws Exception {
        AppleCatalog request = new AppleCatalog(AppleCatalog.Page.PAID, "us", null);
        CountDownLatch started = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        AtomicReference<IOException> result = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                request.withDnsRecovery(start -> {
                    calls.incrementAndGet();
                    started.countDown();
                    throw new java.net.UnknownHostException();
                });
            } catch (IOException failure) {
                if (Thread.currentThread().isInterrupted()) result.set(failure);
            }
        });
        worker.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        worker.interrupt();
        worker.join(5000);
        assertFalse(worker.isAlive());
        assertTrue(result.get() instanceof java.io.InterruptedIOException);
        assertEquals(1, calls.get());
    }

    @Test public void catalogNetworkFailuresHaveFixedCategories() throws IOException {
        AppleCatalog.checkResponse(200, -1);
        AppleCatalog.checkResponse(200, AppleCatalog.MAX_BYTES);
        assertEquals(AppleCatalog.Issue.RESPONSE, AppleCatalog.issue(assertThrows(IOException.class,
                () -> AppleCatalog.checkResponse(200, AppleCatalog.MAX_BYTES + 1))));
        assertEquals(AppleCatalog.Issue.RESPONSE, AppleCatalog.issue(assertThrows(IOException.class,
                () -> AppleCatalog.checkResponse(302, 0))));
        assertEquals(AppleCatalog.Issue.LIMIT, AppleCatalog.issue(assertThrows(IOException.class,
                () -> AppleCatalog.checkResponse(429, 0))));
        assertEquals(AppleCatalog.Issue.SERVER, AppleCatalog.issue(assertThrows(IOException.class,
                () -> AppleCatalog.checkResponse(503, 0))));
        assertEquals(AppleCatalog.Issue.TIMEOUT, AppleCatalog.issue(assertThrows(IOException.class,
                () -> AppleCatalog.checkResponse(504, 0))));
        assertEquals(AppleCatalog.Issue.DNS, AppleCatalog.issue(new java.net.UnknownHostException("private")));
        assertEquals(AppleCatalog.Issue.TLS, AppleCatalog.issue(new javax.net.ssl.SSLHandshakeException("private")));
        assertEquals(AppleCatalog.Issue.CONNECTION, AppleCatalog.issue(new java.net.ConnectException("private")));
        assertEquals(AppleCatalog.Issue.OTHER, AppleCatalog.issue(new IOException("private")));
    }

    @Test public void retrySendsOnlyTheSamePublicQueryAfterUserConfirmation() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        AtomicReference<AppleCatalog> first = new AtomicReference<>(), second = new AtomicReference<>();
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1), again = new CountDownLatch(1);
        AppleCatalogDialog dialog = new AppleCatalogDialog(activity, modal -> {}, url -> fail(), query -> {
            worker.set(Thread.currentThread());
            if (first.compareAndSet(null, query)) {
                start.countDown();
                throw new java.net.SocketTimeoutException("private");
            }
            second.set(query);
            again.countDown();
            return query.parse(SEARCH);
        });
        dialog.show();
        ((EditText) row("")).setText("TestFlight");
        tap(R.string.catalog_search);
        assertTrue(start.await(5, TimeUnit.SECONDS));
        worker.get().join(5000);
        row(R.string.catalog_timeout);
        assertNull(second.get());
        tap(R.string.retry);
        assertTrue(again.await(5, TimeUnit.SECONDS));
        worker.get().join(5000);
        assertEquals(first.get().url().toString(), second.get().url().toString());
        row("TestFlight\nApple");
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void closingCatalogWhileLoadingInterruptsTheCurrentRequest() throws Exception {
        prepare();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AppleCatalogDialog dialog = new AppleCatalogDialog(activity, modal -> {}, url -> fail(), query -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException expected) {
                stopped.countDown();
            }
            throw new IOException();
        });
        dialog.show();
        tap(R.string.catalog_paid);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Dialog busy = latest();
        busy.dismiss();
        idle();
        try {
            assertTrue(stopped.await(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        idle();
        assertFalse(busy.isShowing());
        assertSame(busy, ShadowDialog.getLatestDialog());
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

    @Test public void localHardwareAndStoreTlsResultsAreIndependent() throws IOException {
        prepare();
        Application app = RuntimeEnvironment.getApplication();
        NetworkCheck check = pendingCheck();
        String stages = "++-+R+++++-++++++++";
        String hardware = app.getString(R.string.apple_profile_help);
        String connection = app.getString(R.string.apple_tls_help);
        String ok = app.getString(R.string.net_ok);
        String normal = app.getString(R.string.apple_profile_report, ok, ok);
        for (String suffix : new String[]{"++++++", "++S-++", "++++-+", "++++?-", "DST-??"}) {
            String details = ReflectionHelpers.callInstanceMethod(check, "appleReport",
                    ClassParameter.from(Context.class, app), ClassParameter.from(String.class, "IXAS" + stages + suffix));
            assertTrue(details.contains("amp-api-edge.apps.apple.com"));
            assertTrue(details.contains("gsa.apple.com"));
            assertEquals(suffix.endsWith("++"), details.contains(normal));
            assertEquals(suffix.substring(4).contains("-"), details.contains(hardware));
            assertEquals(!suffix.startsWith("++++"), details.contains(connection));
        }
        String old = ReflectionHelpers.callInstanceMethod(check, "appleReport",
                ClassParameter.from(Context.class, app), ClassParameter.from(String.class, "IXAC" + stages));
        assertTrue(old.contains("gsa.apple.com"));
        assertFalse(old.contains("amp-api-edge.apps.apple.com"));
        assertFalse(old.contains(normal));
    }

    @Test public void onlyOfferTestFlightPageWhenIosHasTheStore() throws IOException {
        prepare();
        Application app = RuntimeEnvironment.getApplication();
        NetworkCheck check = pendingCheck();
        String store = app.getString(R.string.apple_store_help);
        String page = app.getString(R.string.apple_testflight_help);
        for (String local : new String[]{"++-", "+--", "+?-", "+++", "++?"}) {
            String result = ReflectionHelpers.callInstanceMethod(check, "appleReport",
                    ClassParameter.from(Context.class, app), ClassParameter.from(String.class, "A" + local + "++++"));
            assertEquals(local, local.charAt(1) == '-', result.contains(store));
            assertEquals(local, "++-".equals(local), result.contains(page));
        }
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
