// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Foreground test host for CameraLink on the workflow's software cameras.
 * Never saves a frame. The production APK excludes this activity.
 * The local instrumentation package has no camera permission.
 */
public final class CameraSession extends Activity {
    static void verify(Instrumentation runner, boolean display) throws Exception {
        Context context = runner.getTargetContext();
        if (!Build.HARDWARE.startsWith("ranchu") ||
                context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            throw new AssertionError("Expected the disposable Android emulator with synthetic cameras");
        Intent intent = new Intent(context, CameraSession.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity camera = runner.startActivitySync(intent);
        try {
            runner.waitForIdleSync();
            try (CameraLink link = new CameraLink(camera)) {
                File socket = new File(Kernel.home(context), "camera.sock");
                capture(socket, 5, runner, link);
                capture(socket, 7, runner, link);
            }
            // Keep the activity foreground for Android's media focus rules.
            AudioSession.verify(camera);
            if (display) DisplaySession.verify(runner, camera);
        } finally {
            runner.runOnMainSync(camera::finish);
        }
    }

    private static int pixels(DataInputStream input) throws IOException {
        int width = Integer.reverseBytes(input.readInt());
        int height = Integer.reverseBytes(input.readInt());
        if (width < 2 || height < 2 || width > 4096 || height > 4096 ||
                ((width | height) & 1) != 0 || width * height > 4096 * 3072)
            throw new AssertionError("Invalid dimensions");
        return width * height;
    }

    private static void capture(File address, int lens, Instrumentation runner, CameraLink link) throws Exception {
        try (LocalSocket channel = new LocalSocket(LocalSocket.SOCKET_STREAM)) {
            channel.connect(new LocalSocketAddress(address.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            channel.setSoTimeout(20000);
            DataInputStream input = new DataInputStream(new LocalSocketInput(channel.getInputStream()));
            OutputStream control = channel.getOutputStream();
            control.write(lens);
            int preview = pixels(input), photo = pixels(input);
            byte[] frame = new byte[Math.max(preview, photo) * 3 / 2];
            long previous = 0, end = SystemClock.elapsedRealtime() + 45000;
            int previews = 0, photos = 0, requested = 0;
            boolean varied = false;
            while (SystemClock.elapsedRealtime() < end) {
                int tag = input.readUnsignedByte();
                if (tag > 1) throw new AssertionError("Unexpected camera packet type");
                long timestamp = Long.reverseBytes(input.readLong());
                if (timestamp <= previous) throw new AssertionError("Non-monotonic camera timestamps");
                previous = timestamp;
                int samples = tag == 0 ? preview : photo;
                input.readFully(frame, 0, samples * 3 / 2);
                for (int i = 1; !varied && i < samples; i += 67)
                    if (frame[i] != frame[0]) varied = true;
                if (tag == 0) {
                    if (++previews >= 4 && requested == 0) {
                        control.write(CameraFlash.CMD_STILL_FLASH_OFF);
                        requested++;
                    }
                    if (photos == 2 && varied) return;
                } else {
                    if (++photos > requested) throw new AssertionError("Unexpected still frame");
                    if (photos == 1) {
                        runner.runOnMainSync(link::pause);
                        SystemClock.sleep(250);
                        runner.runOnMainSync(link::resume);
                        // The pending shutter must survive the camera reopening.
                        control.write(CameraFlash.CMD_STILL_FLASH_OFF);
                        requested++;
                    }
                }
            }
            throw new AssertionError("Missing preview or still after resume");
        } catch (IOException | AssertionError problem) {
            throw new AssertionError("Software camera " + lens + " " + CameraLink.report(), problem);
        }
    }
}
