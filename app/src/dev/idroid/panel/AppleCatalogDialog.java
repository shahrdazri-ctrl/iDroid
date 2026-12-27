// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.format.Formatter;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Signed-out public catalog on Android. Installation always stays in iOS. */
final class AppleCatalogDialog {
    interface Source {
        List<AppleCatalog.Item> load(AppleCatalog request) throws IOException;
    }

    private final Activity activity;
    private final Consumer<Dialogs.Modal> track;
    private final Consumer<String> open;
    private final Source source;
    private String region, term = "";

    AppleCatalogDialog(Activity activity, Consumer<Dialogs.Modal> track,
                       Consumer<String> open, Source source) {
        this.activity = activity;
        this.track = track;
        this.open = open;
        this.source = source;
        region = AppleCatalog.initialRegion(Locale.getDefault());
    }

    private EditText field(String value, int hint, int limit, boolean code) {
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setTextColor(ThemePrefs.textPrimary(activity));
        input.setHintTextColor(ThemePrefs.textSecondary(activity));
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | (code ? InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS : 0));
        // Keep one extra code point so pasting an overlong value (e.g. USA)
        // cannot silently turn into a valid request for a different region.
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit + 2)});
        input.setImeOptions((code ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_SEARCH)
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        input.setText(value);
        if (code) input.selectAll();
        else input.setSelection(input.length());
        return input;
    }

    private void showInput(Dialogs.Modal modal, EditText input, Runnable submit) {
        modal.setOnShowListener(d -> modal.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(v -> submit.run()));
        input.setOnEditorActionListener((v, id, event) -> {
            if (id != EditorInfo.IME_ACTION_SEARCH && id != EditorInfo.IME_ACTION_DONE) return false;
            if (modal.isShowing()) submit.run();
            return true;
        });
        track.accept(modal);
        modal.show();
    }

    void show() {
        EditText input = field(term, R.string.catalog_hint, AppleCatalog.MAX_TERM, false);
        AppleCatalog.Page[] pages = {AppleCatalog.Page.FREE, AppleCatalog.Page.PAID,
                AppleCatalog.Page.TESTFLIGHT, AppleCatalog.Page.GARAGEBAND};
        CharSequence[] choices = {activity.getString(R.string.catalog_free),
                activity.getString(R.string.catalog_paid), AppleCatalog.Page.TESTFLIGHT.title,
                AppleCatalog.Page.GARAGEBAND.title, activity.getString(R.string.catalog_sections)};
        Dialogs.Modal modal = Dialogs.builder(activity).setTitle(R.string.catalog_title)
                .setMessage(activity.getString(R.string.catalog_help, region)).setView(input)
                .setItems(choices, (d, i) -> {
                    term = input.getText().toString();
                    if (i == pages.length) sections();
                    else load(pages[i]);
                })
                .setNeutralButton(activity.getString(R.string.catalog_region, region), (d, i) -> {
                    term = input.getText().toString();
                    chooseRegion();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.catalog_search, null).create();
        showInput(modal, input, () -> {
            String text = input.getText().toString();
            if (!AppleCatalog.validTerm(text)) {
                input.setError(activity.getString(R.string.catalog_hint));
                return;
            }
            term = text.trim();
            modal.dismiss();
            load(AppleCatalog.Page.SEARCH);
        });
    }

    private void sections() {
        String[] paths = {"today", "apps", "games"};
        String[] labels = {activity.getString(R.string.catalog_today), activity.getString(R.string.catalog_apps),
                activity.getString(R.string.catalog_games)};
        track.accept(Dialogs.builder(activity).setTitle("apps.apple.com · " + region)
                .setItems(labels, (d, i) -> website("https://apps.apple.com/" + region.toLowerCase(Locale.ROOT)
                        + "/iphone/" + paths[i]))
                .setNegativeButton(R.string.back, (d, i) -> show()).show());
    }

    private void chooseRegion() {
        EditText input = field(region, R.string.catalog_code, 2, true);
        Dialogs.Modal modal = Dialogs.builder(activity).setTitle(R.string.catalog_code)
                .setMessage(R.string.catalog_region_help).setView(input)
                .setNegativeButton(R.string.back, (d, i) -> show())
                .setPositiveButton(android.R.string.ok, null).create();
        showInput(modal, input, () -> {
            String code = input.getText().toString();
            if (!AppleCatalog.validRegion(code)) {
                input.setError(activity.getString(R.string.catalog_region_help));
                return;
            }
            region = code.toUpperCase(Locale.ROOT);
            modal.dismiss();
            show();
        });
    }

    private void load(AppleCatalog.Page page) {
        AppleCatalog request = new AppleCatalog(page, region, term);
        Dialogs.Modal busy = Dialogs.builder(activity).setTitle(R.string.catalog_title)
                .setMessage(R.string.catalog_loading).setNegativeButton(android.R.string.cancel, null).create();
        Handler main = new Handler(Looper.getMainLooper());
        Thread worker = new Thread(() -> {
            try {
                List<AppleCatalog.Item> items = source.load(request);
                main.post(() -> finish(busy, page, items, R.string.catalog_empty));
            } catch (IOException | RuntimeException failure) {
                int text = message(AppleCatalog.issue(failure));
                main.post(() -> finish(busy, page, null, text));
            }
        }, "apple-catalog");
        busy.onClose(worker::interrupt);
        track.accept(busy);
        busy.show();
        if (busy.isShowing()) worker.start();
    }

    private static int message(AppleCatalog.Issue issue) {
        switch (issue) {
            case LIMIT: return R.string.catalog_limit;
            case DNS:
            case CONNECTION: return R.string.catalog_network;
            case TIMEOUT: return R.string.catalog_timeout;
            case TLS: return R.string.catalog_security;
            case SERVER: return R.string.catalog_server;
            default: return R.string.catalog_unavailable;
        }
    }

    private void finish(Dialogs.Modal busy, AppleCatalog.Page page, List<AppleCatalog.Item> items, int error) {
        // Closing the menu, including on pause or a new intent, retires
        // this particular request. A late reply cannot open another UI.
        if (!busy.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
        busy.dismiss();
        if (page.id != null) {
            // A failed metadata request must not strand the user or send them
            // to a similarly named app. The link comes from the fixed ID.
            String url = "https://apps.apple.com/" + region.toLowerCase(Locale.ROOT) + "/app/id" + page.id;
            if (items != null && items.size() == 1 && url.equals(items.get(0).url)) {
                review(items.get(0), this::show);
            } else {
                product(page.title, activity.getString(error), url, this::show);
            }
            return;
        }
        if (items != null && !items.isEmpty()) {
            results(page, items);
            return;
        }
        Dialogs.Builder alert = Dialogs.builder(activity).setTitle(R.string.catalog_title).setMessage(error)
                .setNegativeButton(android.R.string.cancel, null);
        if (items == null && error != R.string.catalog_limit &&
                error != R.string.catalog_security) {
            alert.setNeutralButton(R.string.back, (d, i) -> show())
                 .setPositiveButton(R.string.retry, (d, i) -> load(page));
        } else {
            alert.setPositiveButton(R.string.back, (d, i) -> show());
        }
        track.accept(alert.show());
    }

    private void results(AppleCatalog.Page page, List<AppleCatalog.Item> items) {
        CharSequence[] names = new CharSequence[items.size()];
        for (int i = 0; i < items.size(); ++i) {
            AppleCatalog.Item item = items.get(i);
            SpannableString row = new SpannableString(item.name + "\n" + item.developer
                    + (item.price == null ? "" : " · " + item.price));
            int start = item.name.length() + 1;
            row.setSpan(new ForegroundColorSpan(ThemePrefs.textSecondary(activity)),
                    start, row.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            row.setSpan(new RelativeSizeSpan(0.86f), start, row.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            names[i] = row;
        }
        int heading = page == AppleCatalog.Page.SEARCH ? R.string.catalog_results
                : page == AppleCatalog.Page.FREE ? R.string.catalog_free : R.string.catalog_paid;
        track.accept(Dialogs.builder(activity).setTitle(activity.getString(heading) + " · " + region)
                .setItems(names, (d, i) -> review(items.get(i), () -> results(page, items)))
                .setNegativeButton(R.string.back, (d, i) -> show()).show());
    }

    private void review(AppleCatalog.Item item, Runnable back) {
        StringBuilder details = new StringBuilder(item.developer);
        if (item.genre != null) details.append(" · ").append(item.genre);
        if (item.price != null) details.append(" · ").append(item.price);
        if (item.version != null)
            details.append('\n').append(activity.getString(R.string.settings_version, item.version));
        if (item.minimumIOS != null)
            details.append(item.version == null ? "\n" : " · ").append("iOS ≥ ").append(item.minimumIOS);
        if (item.bytes > 0) details.append('\n').append(activity.getString(R.string.welcome_download,
                Formatter.formatShortFileSize(activity, item.bytes)));
        product(item.name, details.toString(), item.url, back);
    }

    private void product(String name, String details, String url, Runnable back) {
        track.accept(Dialogs.builder(activity).setTitle(name)
                .setMessage(details + "\n" + url + "\n\n" + activity.getString(R.string.catalog_review))
                .setPositiveButton(R.string.apple_link_open, (d, i) -> open.accept(url))
                .setNeutralButton(R.string.catalog_web, (d, i) -> website(url))
                .setNegativeButton(R.string.back, (d, i) -> back.run()).show());
    }

    private void website(String url) {
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
        Intent chooser = Intent.createChooser(view, activity.getString(R.string.catalog_web));
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                new ComponentName[]{new ComponentName(activity, SendActivity.class)});
        try {
            activity.startActivity(chooser);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(activity, R.string.catalog_unavailable, Toast.LENGTH_SHORT).show();
        }
    }
}
