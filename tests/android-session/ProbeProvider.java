// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.*;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;

public final class ProbeProvider extends ContentProvider {
    public boolean onCreate() { return true; }
    public Cursor query(Uri uri, String[] cols, String sel, String[] args, String order) { return null; }
    public String getType(Uri u) { return "application/octet-stream"; }
    public Uri insert(Uri u, ContentValues values) { throw new UnsupportedOperationException(); }
    public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }

    @Override public AssetFileDescriptor openAssetFile(Uri u, String mode) throws FileNotFoundException {
        if (!mode.equals("r")) throw new FileNotFoundException("read only");
        String part = u.getLastPathSegment();
        try {
            if ("slice".equals(part)) return getContext().getAssets().openFd("DevProbe.ipa");
            if ("pipe".equals(part) || "broken".equals(part) || "truncated".equals(part)) {
                final ParcelFileDescriptor[] pair = ParcelFileDescriptor.createReliablePipe();
                final boolean truncated = "truncated".equals(part);
                final boolean broken = "broken".equals(part);
                new Thread(() -> {
                    try (InputStream input = getContext().getAssets().open("CameraProbe.ipa");
                         OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pair[1])) {
                        byte[] buf = new byte[701];
                        for (int n; (n = input.read(buf)) > 0;) {
                            output.write(buf, 0, n);
                            if (truncated) break;
                        }
                        if (broken) pair[1].closeWithError("fixture interrupted");
                    } catch (IOException ignored) { }
                }, "fixture provider").start();
                return new AssetFileDescriptor(pair[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH);
            }
        } catch (IOException e) { throw new FileNotFoundException("delivery failed"); }
        throw new FileNotFoundException("unknown fixture");
    }
}
