// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/**
 * "Send to iOS" in Android's share sheet. Files go to the "From Android" folder of
 * On My iPhone in iOS's Files app (IosFiles). Nothing of its own shows; a toast says what
 * happened. iOS need not be running. Apple product and invitation URLs go to panel review.
 */
public final class SendActivity extends Activity {
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Recreated (the manifest keeps it through rotation and resizing; this is for the rest):
        // the first instance's copy is still running, and the share is not taken twice.
        if (savedInstanceState != null) {
            finish();
            return;
        }
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Intent intent = getIntent();
        // Never feed a browser link (including an explicitly targeted intent
        // from another app) to the generic file sender or its content resolver.
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())) {
            String address = AppleLink.fromView(intent.getDataString());
            if (address != null && unambiguous(intent)
                    && Device.current(this) == Device.PHONE && Device.PHONE.installed(this))
                GuestQuickActions.shareLink(this, address);
            finish();
            return;
        }
        ArrayList<Uri> files = SharedFiles.files(intent);
        if (files.isEmpty()) {
            if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())
                    && "text/plain".equals(Intent.normalizeMimeType(intent.getType()))
                    && !intent.hasExtra(Intent.EXTRA_STREAM)
                    && Device.current(this) == Device.PHONE && Device.PHONE.installed(this)) {
                // Files always win over accompanying text. Do not read the clipboard,
                // HTML, the subject or any arbitrary URI supplied by the sender.
                CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (text == null && intent.getClipData() != null && intent.getClipData().getItemCount() == 1)
                    text = intent.getClipData().getItemAt(0).getText();
                GuestQuickActions.shareLink(this, text);
            }
            finish();
            return;
        }
        File storage = IosFiles.localStorage(this);
        if (storage == null) {
            Toast.makeText(this, R.string.send_no_files_app, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        // Read while this activity lives: the permission to read the files is its.
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            File dir = new File(storage, getString(R.string.send_folder));
            dir.mkdirs();
            IosFiles.shared(dir);
            int done = 0;
            for (Uri u : files) if (copy(u, dir)) done++;
            int n = done;
            main.post(() -> {
                Toast.makeText(this, getResources().getQuantityString(R.plurals.send_files_done, n, n, files.size()),
                        Toast.LENGTH_LONG).show();
                finish();
            });
        }, "send").start();
    }

    private static boolean unambiguous(Intent intent) {
        if (intent.hasExtra(Intent.EXTRA_STREAM) || intent.hasExtra(Intent.EXTRA_TEXT)
                || intent.hasExtra(Intent.EXTRA_HTML_TEXT)) return false;
        ClipData clip = intent.getClipData();
        if (clip == null) return true;
        if (clip.getItemCount() != 1) return false;
        ClipData.Item item = clip.getItemAt(0);
        return intent.getData().equals(item.getUri()) && item.getIntent() == null && item.getText() == null;
    }

    private boolean copy(Uri u, File dir) {
        String name = Installer.displayName(this, u);
        if (name == null || name.isEmpty()) name = u.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "file";
        name = name.replace('/', '_');
        if (name.startsWith(".")) name = "_" + name;
        File f = new File(dir, name);
        for (int k = 2; f.exists(); k++) {
            int dot = name.lastIndexOf('.');
            f = new File(dir, (dot > 0 ? name.substring(0, dot) : name) + " (" + k + ")" + (dot > 0 ? name.substring(dot) : ""));
        }
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(f)) {
            if (in == null) throw new IOException("no stream");
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        } catch (IOException | SecurityException e) {
            f.delete();
            return false;
        }
        IosFiles.shared(f);
        return true;
    }
}
