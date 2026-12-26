// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * An IPA file shared to iDroid (ACTION_SEND, SEND_MULTIPLE) or opened with it (ACTION_VIEW),
 * from a file manager or any app: handed to MainActivity, which comes to the front (starting
 * iOS if it is not running) and has it installed (Installer). Slow providers show
 * a cancellable progress dialog while we check the file names.
 */
public final class InstallActivity extends Activity {
    private static final int PICK_IPA = 0x4950;
    private static final String SELECTION = "dev.idroid.panel.IPA_SELECTION";
    // Main thread only. The latest share can hand its provider metadata
    // to MainActivity without sending file names through an exported intent.
    // If delivery is delayed or superseded, the installer queries as usual.
    private static String pendingKey;
    private static Map<Uri, String> pendingNames;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CancellationSignal lookup = new CancellationSignal();
    private Dialogs.Modal progress;

    static Map<Uri, String> takeNames(Intent intent) {
        if (pendingKey == null || !pendingKey.equals(intent.getStringExtra(SELECTION))) return null;
        Map<Uri, String> names = pendingNames;
        pendingNames = null;
        pendingKey = null;
        return names;
    }

    static void pick(Activity source) {
        // Providers disagree on the MIME type of an IPA. Check the name and contents as for shared files.
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .setType("*/*");
        try {
            source.startActivityForResult(pick, PICK_IPA);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(source, R.string.ipa_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    static void picked(Activity source, int request, int result, Intent data) {
        if (request != PICK_IPA || result != RESULT_OK) return;
        ArrayList<Uri> selected = new ArrayList<>();
        if (data != null && data.getClipData() != null) {
            selected = SharedFiles.clipFiles(data.getClipData(), false);
        } else if (data != null && data.getData() != null && "content".equals(data.getData().getScheme())) {
            selected.add(data.getData());
        }
        if (selected.isEmpty()) {
            Toast.makeText(source, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show();
            return;
        }
        Intent open = new Intent(source, InstallActivity.class)
                .setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, selected)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData grants = ClipData.newRawUri(null, selected.get(0));
        for (int i = 1; i < selected.size(); i++) grants.addItem(new ClipData.Item(selected.get(i)));
        open.setClipData(grants);
        try {
            source.startActivity(open);
        } catch (SecurityException e) {
            Toast.makeText(source, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        // Apps are installed on iPhone, iPad, and Apple TV through idroid-installd.
        Device device = Device.current(this);
        if (!device.supportsIpa()) {
            Toast.makeText(this, R.string.ipa_phone_only, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        ArrayList<Uri> files = SharedFiles.files(getIntent());
        if (files.isEmpty()) {
            finish();
            return;
        }
        // Querying even one document name can wait on a cloud provider.
        // Keep this activity's grants until MainActivity can receive them.
        main.postDelayed(() -> {
            if (!isDestroyed() && !isFinishing()) {
                progress = Dialogs.builder(this).setTitle(R.string.ipa_checking)
                        .setNegativeButton(android.R.string.cancel, (d, w) -> finish())
                        .setOnCancelListener(d -> finish()).show();
            }
        }, 500);
        new Thread(() -> {
            Map<Uri, String> names = new LinkedHashMap<>();
            for (Uri uri : files) {
                if (lookup.isCanceled()) return;
                names.put(uri, Installer.displayName(getApplicationContext(), uri, lookup));
            }
            if (!lookup.isCanceled()) main.post(() -> deliver(device, names));
        }, "ipa-names").start();
    }

    @Override protected void onDestroy() {
        lookup.cancel();
        main.removeCallbacksAndMessages(null);
        if (progress != null) progress.dismiss();
        super.onDestroy();
    }

    private void deliver(Device device, Map<Uri, String> names) {
        if (isDestroyed() || isFinishing()) return;
        if (progress != null) progress.dismiss();
        finish();
        if (device != Device.current(this) || !device.installed(this)) return;
        ClipData clip = null;
        Iterator<Map.Entry<Uri, String>> entries = names.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<Uri, String> entry = entries.next();
            Uri u = entry.getKey();
            String name = entry.getValue();
            // A provider that does not say the name: the contents decide (Installer).
            if (name != null && !InstallJobs.packageName(name)) {
                Toast.makeText(this, getString(R.string.ipa_not_ipa, name), Toast.LENGTH_LONG).show();
                entries.remove();
                continue;
            }
            if (clip == null) clip = ClipData.newRawUri(null, u);
            else clip.addItem(new ClipData.Item(u));
        }
        if (clip == null) return;
        // The permission to read the files goes with the clip to MainActivity, which keeps it
        // while it lives (this activity is gone by the time they are read).
        Intent i = new Intent(this, MainActivity.class)
                .setAction(Installer.ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(clip);
        String key = UUID.randomUUID().toString();
        pendingKey = key;
        pendingNames = names;
        i.putExtra(SELECTION, key);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (key.equals(pendingKey)) {
                pendingNames = null;
                pendingKey = null;
            }
        }, 30_000);
        try {
            startActivity(i);
        } catch (SecurityException e) {  // the sender did not let iDroid read them
            takeNames(i);
            Toast.makeText(this, getString(R.string.ipa_read_failed, clip.getItemAt(0).getUri()), Toast.LENGTH_LONG).show();
        }
    }

}
