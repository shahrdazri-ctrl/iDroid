// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/** Prepare the iPhone's missing App cryptex without changing an active iOS session. */
final class SignInRepair {
    private SignInRepair() {}

    static void confirm(Activity activity, int boot) {
        Dialogs.builder(activity).setTitle(R.string.apple_repair)
                .setMessage(R.string.apple_repair_explain)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.apple_repair_prepare, (d, w) -> prepare(activity, boot)).show();
    }

    private static void prepare(Activity activity, int boot) {
        Context app = activity.getApplicationContext();
        Dialogs.Modal progress = Dialogs.builder(activity).setTitle(R.string.apple_repair)
                .setMessage(R.string.apple_repair_running)
                .setNegativeButton(android.R.string.ok, null).show();
        progress.setOwnerActivity(activity);
        WeakReference<Dialogs.Modal> target = new WeakReference<>(progress);
        new Thread(() -> {
            AppCryptex.Repair result;
            try {
                result = GuestFiles.prepareSignIn(app, boot);
            } catch (RuntimeException unavailable) {
                result = AppCryptex.Repair.FAILED;
            }
            AppCryptex.Repair outcome = result;
            new Handler(Looper.getMainLooper()).post(() -> finish(target.get(), boot, outcome));
        }, "prepare-sign-in").start();
    }

    private static void finish(Dialogs.Modal progress, int boot, AppCryptex.Repair result) {
        if (progress == null || !progress.isShowing()) return;
        Activity activity = progress.getOwnerActivity();
        progress.dismiss();
        if (activity == null || activity.isDestroyed() || activity.isFinishing()) return;
        if (boot != Kernel.generation() || Device.current(activity) != Device.PHONE)
            result = AppCryptex.Repair.UNAVAILABLE;
        Dialogs.Builder dialog = Dialogs.builder(activity).setTitle(R.string.apple_repair);
        if (result == AppCryptex.Repair.READY) {
            Dialogs.danger(dialog.setMessage(R.string.apple_repair_ready)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.apple_repair_restart, (d, w) -> restart(activity, boot)).show());
            return;
        }
        int message = result == AppCryptex.Repair.NO_SPACE ? R.string.apple_repair_space
                : result == AppCryptex.Repair.NO_NETWORK ? R.string.apple_repair_network
                : result == AppCryptex.Repair.WRONG_BUILD ? R.string.apple_repair_build
                : result == AppCryptex.Repair.UNAVAILABLE ? R.string.apple_repair_unavailable
                : R.string.apple_repair_failed;
        dialog.setMessage(message).setPositiveButton(android.R.string.ok, null).show();
    }

    private static void restart(Activity activity, int boot) {
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            boolean restarted = !DownloadService.running() && !Installer.busy()
                    && Kernel.restartPhoneIfCurrent(app, boot);
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (restarted) activity.recreate();
                else Toast.makeText(app, R.string.apple_repair_unavailable, Toast.LENGTH_LONG).show();
            });
        }, "restart-after-repair").start();
    }
}
