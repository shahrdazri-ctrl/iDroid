// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Guest actions shared by the settings entry and the optional panel button. */
final class GuestQuickActions {
    static final String ACTION = "dev.idroid.panel.GUEST_QUICK_ACTIONS";
    static final String APPS = "dev.idroid.panel.APPLE_APPS";
    static final String APP_REFERENCE = "dev.idroid.panel.APP_REFERENCE";
    private static final AppleLink.Share incoming = new AppleLink.Share();
    private final MainActivity activity;
    private final PanelView panel;
    private final Ui ui;
    private final SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener changed = (p, key) -> {
        if (QuickButton.ENABLED.equals(key)) updateButton();
    };
    private QuickButton floating;
    private boolean active;
    private Dialog dialog;
    private boolean restarting;
    private Runnable waitingForHome;
    private String waitingShare;

    static void shareLink(Context context, CharSequence text) {
        String key = incoming.offer(text, SystemClock.elapsedRealtime());
        if (key == null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                () -> incoming.discard(key), AppleLink.Share.LIFETIME_MS);
        context.startActivity(new Intent(context, MainActivity.class).setAction(APPS)
                .putExtra(APP_REFERENCE, key)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    GuestQuickActions(MainActivity activity, PanelView panel) {
        this.panel = panel;
        this.activity = activity;
        ui = new Ui(activity);
        prefs = activity.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    void setActive(boolean active) {
        this.active = active;
        if (active) prefs.registerOnSharedPreferenceChangeListener(changed);
        else {
            prefs.unregisterOnSharedPreferenceChangeListener(changed);
            close();
        }
        updateButton();
    }

    private void updateButton() {
        boolean show = active && !restarting && dialog == null && prefs.getBoolean(QuickButton.ENABLED, false);
        if (show && floating == null) {
            floating = new QuickButton(activity, prefs, background(24,
                    activity.getColor(R.color.quick_handle_top),
                    activity.getColor(R.color.quick_handle_bottom)), this::show, panel::home);
            floating.attach(activity.findViewById(android.R.id.content));
        }
        if (floating != null) floating.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void cancelWait() {
        if (waitingShare != null) incoming.discard(waitingShare);
        waitingShare = null;
        waitingForHome = null;
    }

    private void close() {
        cancelWait();
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private void track(Dialogs.Modal modal) {
        dialog = modal;
        modal.setOnDismissListener(d -> {
            if (dialog == d) {
                cancelWait();
                dialog = null;
                updateButton();
            }
        });
        updateButton();
    }

    // Keep each translated row and its action together. In particular
    // the App Store account is separate from the iCloud sign-in page.
    private static final class AppRow {
        final int title;
        final Runnable action;

        AppRow(int title, Runnable action) {
            this.title = title;
            this.action = action;
        }
    }

    private String accountHelp(int boot, int text) {
        String help = activity.getString(text);
        return Kernel.accountCaution(boot) ? activity.getString(R.string.apple_tweaks_help) + "\n\n" + help : help;
    }

    private boolean storeGraphicsHelp(int boot) {
        BootStats stats = Kernel.stats;
        return panel.isHomeReady() && stats != null && stats.usesCpuCompositor()
                && Kernel.generation() == boot && Device.current(activity) == Device.PHONE
                && PhonePerformance.isS23Ultra(Build.MANUFACTURER, Build.MODEL, Build.DEVICE)
                && Gpu.carriesTurnip(activity);
    }

    // A tap in Android can open the guest UI, never enter credentials,
    // accept an invitation, buy an app or change the account.
    void showApps(String key) {
        if (!active || restarting) return;
        boolean shared = incoming.available(key, SystemClock.elapsedRealtime());
        if (dialog != null && dialog.isShowing()) {
            // A second share supersedes the first even while SpringBoard
            // is starting. Leave an open review or another action alone.
            if (!shared || waitingShare == null || waitingShare.equals(key)) return;
            close();
        }
        if (shared) {
            if (!panel.isHomeReady()) waitingShare = key;
            whenReady(() -> showAppleLink(key));
            return;
        }
        AppRow[] rows = {
            new AppRow(R.string.apple_settings, () -> openWhenReady('P')),
            new AppRow(R.string.catalog_title, this::findApps),
            new AppRow(R.string.apple_store, () -> openWhenReady('I')),
            new AppRow(R.string.apple_store_account, () -> openWhenReady('M')),
            new AppRow(R.string.apple_testflight, () -> openWhenReady('T')),
            new AppRow(R.string.apple_create, () -> openWhenReady('U')),
            new AppRow(R.string.apple_catalog, () -> openOnAndroid(ApplePage.CATALOG)),
            new AppRow(R.string.apple_link, () -> whenReady(() -> showAppleLink(null))),
            new AppRow(R.string.apple_web, this::webAccounts),
            new AppRow(R.string.apple_check, () -> whenReady(() -> NetworkCheck.showApple(activity)))
        };
        String[] choices = new String[rows.length];
        for (int i = 0; i < rows.length; i++) choices[i] = activity.getString(rows[i].title);
        Dialogs.Builder menu = Dialogs.builder(activity).setTitle(R.string.apple_apps);
        int boot = Kernel.generation();
        if (panel.isHomeReady() && Device.current(activity) == Device.PHONE && GuestFiles.signInHelperMissing(boot)) {
            menu.setMessage(activity.getString(R.string.apple_agent_help) + "\n\n"
                    + accountHelp(boot, R.string.apple_apps_help));
            menu.setNeutralButton(R.string.apple_repair, (d, w) -> {
                close();
                if (active && !restarting && panel.isHomeReady() && Device.current(activity) == Device.PHONE
                        && GuestFiles.signInHelperMissing(boot)) SignInRepair.confirm(activity, boot);
            });
        } else if (storeGraphicsHelp(boot)) {
            menu.setMessage(accountHelp(boot, R.string.apple_apps_help) + "\n\n"
                    + activity.getString(R.string.apple_store_graphics));
            menu.setNeutralButton(R.string.settings_gpu_driver, (d, w) -> {
                close();
                if (active && !restarting && storeGraphicsHelp(boot))
                    activity.startActivity(SettingsActivity.graphicsDriver(activity));
            });
        } else {
            menu.setMessage(accountHelp(boot, R.string.apple_apps_help));
        }
        track(menu.setItems(choices, (d, which) -> {
            close();
            rows[which].action.run();
        }).setNegativeButton(android.R.string.cancel, null).show());
    }

    private enum ApplePage {
        CATALOG("https://apps.apple.com/"),
        ACCOUNT("https://account.apple.com/"),
        CREATE("https://account.apple.com/account"),
        ICLOUD("https://www.icloud.com/");

        final Uri url;
        ApplePage(String url) { this.url = Uri.parse(url); }
    }

    // Fixed HTTPS destinations only. Keep sign-in outside the panel.
    // Never attach a pending share, invitation or guest account data.
    private void openOnAndroid(ApplePage page) {
        if (!active || restarting) return;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, page.url)
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException | SecurityException blocked) {
            unavailable();
        }
    }

    private void findApps() {
        if (!active || restarting) return;
        new AppleCatalogDialog(activity, this::track, url -> whenReady(() -> {
            byte[] command = AppleLink.command(url);
            if (command == null || !active || restarting || !panel.isHomeReady()
                    || !Installer.openAppleLink(activity, command)) unavailable();
        }), AppleCatalog::fetch).show();
    }

    private void webAccounts() {
        String[] choices = {"account.apple.com", "iCloud.com"};
        track(Dialogs.builder(activity).setTitle(R.string.apple_web)
                .setMessage(accountHelp(Kernel.generation(), R.string.apple_web_help))
                .setNeutralButton(R.string.apple_android, (d, which) -> {
                    close();
                    if (active && !restarting) androidAccounts();
                })
                .setItems(choices, (d, which) -> {
                    close();
                    openWhenReady(which == 0 ? 'H' : 'O');
                }).setNegativeButton(android.R.string.cancel, null).show());
    }

    private void androidAccounts() {
        String[] choices = {"account.apple.com", activity.getString(R.string.apple_create), "iCloud.com"};
        ApplePage[] pages = {ApplePage.ACCOUNT, ApplePage.CREATE, ApplePage.ICLOUD};
        track(Dialogs.builder(activity).setTitle(R.string.apple_android)
                .setMessage(R.string.apple_android_help)
                .setItems(choices, (d, which) -> {
                    close();
                    openOnAndroid(pages[which]);
                }).setNegativeButton(android.R.string.cancel, null).show());
    }

    private void openWhenReady(char command) {
        whenReady(() -> guest(command));
    }

    private void whenReady(Runnable action) {
        if (!active || restarting) return;
        if (panel.isHomeReady()) {
            action.run();
            return;
        }
        // The user can open this menu from Settings before starting iOS.
        // The existing SpringBoard observer delivers readiness. No polling.
        waitingForHome = action;
        track(Dialogs.builder(activity).setTitle(R.string.apple_apps)
                .setMessage(R.string.apple_wait)
                .setNegativeButton(android.R.string.cancel, null).show());
    }

    void homeReady() {
        if (!active || waitingForHome == null || dialog == null || !dialog.isShowing()
                || !panel.isHomeReady()) return;
        Runnable action = waitingForHome;
        waitingShare = null;  // transfer the reference to the review action
        close();
        updateButton();
        action.run();
    }

    // Show the canonical link only after SpringBoard is ready. Always require
    // review and a tap, including when another application supplied the text.
    private void showAppleLink(String key) {
        String initial = key == null ? null : incoming.take(key, SystemClock.elapsedRealtime());
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setHint(R.string.apple_link_hint);
        input.setTextColor(ThemePrefs.textPrimary(activity));
        input.setHintTextColor(ThemePrefs.textSecondary(activity));
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setSaveEnabled(false);
        if (initial != null) input.setText(initial);
        int help = key != null && initial == null ? R.string.apple_link_expired : R.string.apple_link_help;
        Dialogs.Modal modal = Dialogs.builder(activity).setTitle(R.string.apple_link)
                .setMessage(accountHelp(Kernel.generation(), help)).setView(input)
                .setPositiveButton(R.string.apple_link_open, null)
                .setNegativeButton(android.R.string.cancel, null).create();
        modal.setOnShowListener(d -> modal.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    byte[] message = AppleLink.command(input.getText().toString());
                    if (message == null) {
                        input.setError(activity.getString(R.string.apple_link_invalid));
                        return;
                    }
                    if (!active || restarting || !panel.isHomeReady()
                            || !Installer.openAppleLink(activity, message)) {
                        unavailable();
                        return;
                    }
                    input.getText().clear();
                    modal.dismiss();
                }));
        track(modal);
        modal.show();
    }

    private int dp(int size) {
        return ui.dp(size);
    }

    private GradientDrawable background(int radius, int top, int bottom) {
        return background(radius, top, bottom, activity.getColor(R.color.glass_line));
    }

    private GradientDrawable background(int radius, int top, int bottom, int stroke) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{top, bottom});
        g.setCornerRadius(dp(radius));
        g.setStroke(dp(1), stroke);
        return g;
    }

    private LinearLayout.LayoutParams cell() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(84), dp(58));
        lp.setMargins(dp(5), dp(5), dp(5), dp(5));
        return lp;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER);
        parent.addView(row);
        return row;
    }

    private ImageButton button(LinearLayout row, int icon, int label, Runnable action) {
        ImageButton b = new ImageButton(activity);
        b.setContentDescription(activity.getString(label));
        b.setTooltipText(activity.getString(label));
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setColorFilter(ui.textPrimary);
        GradientDrawable tile = background(18,
                activity.getColor(R.color.quick_tile_top),
                activity.getColor(R.color.quick_tile_bottom),
                activity.getColor(R.color.quick_tile_stroke));
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(activity.getColor(R.color.quick_ripple)), tile, null));
        b.setOnClickListener(v -> { close(); action.run(); });
        row.addView(b, cell());
        return b;
    }

    private void unavailable() {
        Toast.makeText(activity, R.string.nav_unavailable, Toast.LENGTH_SHORT).show();
    }

    private void guest(char command) {
        if (!Installer.quickAction(activity, (byte)command)) unavailable();
    }

    private void mediaOutput() {
        try {
            if (android.media.MediaRouter2.getInstance(activity).showSystemOutputSwitcher()) return;
        } catch (SecurityException denied) {
            // The system may restrict the picker.
        }
        unavailable();
    }

    private String network() {
        ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (n == null) return activity.getString(R.string.nav_offline);
        String transport = n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                : n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? activity.getString(R.string.nav_mobile)
                : n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? activity.getString(R.string.nav_ethernet) : activity.getString(R.string.nav_network);
        if (n.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport += " · VPN";
        return transport + " · " + activity.getString(n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ? R.string.nav_online : R.string.nav_limited);
    }

    void show() {
        if (restarting || (dialog != null && dialog.isShowing())) return;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(14), dp(14), dp(10));
        TextView net = new TextView(activity);
        net.setGravity(Gravity.CENTER);
        net.setTextSize(12);
        net.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        net.setTextColor(ui.textSecondary);
        net.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable statusPill = new GradientDrawable();
        statusPill.setColor(activity.getColor(R.color.dialog_input_fill));
        statusPill.setCornerRadius(dp(14));
        net.setBackground(statusPill);
        LinearLayout.LayoutParams netLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        netLp.bottomMargin = dp(10);
        box.addView(net, netLp);
        Runnable refresh = new Runnable() {
            public void run() {
                net.setText("Android · " + network());
                net.postDelayed(this, 2000);
            }
        };
        refresh.run();
        dialog.setOnDismissListener(d -> {
            net.removeCallbacks(refresh);
            if (d == dialog) dialog = null;
            updateButton();
        });
        LinearLayout navigation = row(box);
        button(navigation, R.drawable.ic_tray_back, R.string.nav_back, () -> {
            if (panel.backStart(0, panel.getHeight() / 2f)) panel.backEnd(true);
        });
        button(navigation, R.drawable.ic_tray_switcher, R.string.nav_switcher, panel::appSwitcher);
        LinearLayout top = row(box);
        button(top, R.drawable.nav_assist, R.string.nav_enable_assist, () -> guest('E'));
        ImageButton control = button(top, R.drawable.nav_control, R.string.nav_control, () -> guest('C'));
        control.setContentDescription(activity.getString(R.string.nav_control_hint));
        control.setOnLongClickListener(v -> { close(); guest('N'); return true; });
        LinearLayout middle = row(box);
        button(middle, R.drawable.nav_wifi, R.string.nav_wifi, () -> guest('W'));
        button(middle, R.drawable.nav_location, R.string.nav_location, () -> guest('L'));
        LinearLayout mediaRow = row(box);
        if (Build.VERSION.SDK_INT >= 34)
            button(mediaRow, R.drawable.nav_output, R.string.nav_output, this::mediaOutput);
        boolean pinned = activity.isScreenPinned();
        ImageButton pin = button(mediaRow, R.drawable.nav_pin,
                pinned ? R.string.nav_unpin : R.string.nav_pin, activity::toggleScreenPin);
        if (pinned) pin.setColorFilter(activity.getColor(R.color.accent));
        if (WatchActivity.available(activity)) {
            LinearLayout companion = row(box);
            button(companion, R.drawable.nav_watch, R.string.companion_open, () -> {
                activity.unpinIfPinned();
                activity.startActivity(new Intent(activity, WatchActivity.class));
            });
            button(companion, R.drawable.nav_remote, R.string.companion_remote,
                    () -> CompanionRemote.show(activity, Device.WATCH));
        }
        textButton(box, R.string.catalog_title, this::findApps);
        textButton(box, R.string.apple_apps, () -> showApps(null));
        LinearLayout bottom = row(box);
        button(bottom, R.drawable.nav_switch, R.string.nav_switch, () -> {
            activity.unpinIfPinned();
            activity.startActivity(new Intent(activity, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        });
        bottom.addView(new HoldPower(), cell());
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.addView(box);
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(ui.sheet(dp(28)));
        if (Build.VERSION.SDK_INT >= 31) w.setBackgroundBlurRadius(dp(24));
        w.setLayout(dp(220), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        dialog.show();
        updateButton();
    }

    private void textButton(LinearLayout box, int label, Runnable action) {
        TextView button = new TextView(activity);
        button.setText(label);
        button.setTextSize(14);
        button.setTextColor(ui.textPrimary);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(8), dp(12), dp(8), dp(12));
        button.setMinHeight(dp(48));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(activity.getColor(R.color.quick_ripple)),
                background(18, activity.getColor(R.color.quick_tile_top), activity.getColor(R.color.quick_tile_bottom),
                        activity.getColor(R.color.quick_tile_stroke)), null));
        button.setOnClickListener(v -> { close(); action.run(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(5), dp(5), dp(5), dp(5));
        box.addView(button, lp);
    }

    private void restart() {
        if (restarting) return;
        restarting = true;
        close();
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            Kernel.restartPhone(app);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) activity.recreate();
            });
        }, "restart guest").start();
    }

    /** Release, leaving the tile, a second pointer or closing the dialog cancels the hold. */
    private final class HoldPower extends ImageButton {
        private static final long HOLD_MS = 1500;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long since;
        private final Runnable fire = () -> {
            if (since == 0 || !isShown()) return;
            cancel();
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            if (Kernel.companionRunning(activity)) confirm(true);
            else restart();
        };

        HoldPower() {
            super(activity);
            setContentDescription(activity.getString(R.string.nav_restart));
            setScaleType(ScaleType.CENTER);
            setBackground(background(18,
                    activity.getColor(R.color.quick_power_top),
                    activity.getColor(R.color.quick_power_bottom),
                    activity.getColor(R.color.quick_tile_stroke)));
            setImageResource(R.drawable.nav_restart);
            setColorFilter(activity.getColor(R.color.quick_power_icon));
            // Keyboard and accessibility users confirm in a dialog instead of holding the screen.
            setOnClickListener(v -> confirm(Kernel.companionRunning(activity)));
        }

        private void confirm(boolean both) {
            Dialogs.danger(Dialogs.builder(activity)
                    .setMessage(both ? R.string.companion_restart : R.string.nav_confirm_restart)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, which) -> restart()).show());
        }

        private void cancel() {
            since = 0;
            removeCallbacks(fire);
            invalidate();
        }

        @Override protected void onDetachedFromWindow() { cancel(); super.onDetachedFromWindow(); }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    since = SystemClock.uptimeMillis();
                    postDelayed(fire, HOLD_MS);
                    invalidate();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (e.getX() < 0 || e.getY() < 0 || e.getX() >= getWidth() || e.getY() >= getHeight()) cancel();
                    break;
                default: cancel();
            }
            return true;
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float r = dp(19), x = getWidth() / 2f, y = getHeight() / 2f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(activity.getColor(R.color.quick_power_ring));
            c.drawCircle(x, y, r, paint);
            if (since != 0) {
                paint.setColor(activity.getColor(R.color.quick_power_progress));
                c.drawArc(x-r, y-r, x+r, y+r, -90, Math.min(360f,
                        (SystemClock.uptimeMillis()-since) * 360f / HOLD_MS), false, paint);
                postInvalidateOnAnimation();
            }
        }
    }
}
