// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;

/** Android reports its own capabilities. Only idroid-installd can supply the guest checks. */
final class NetworkCheck {
    // 主线程管理同一次检查。重新打开对话框只订阅现有任务，不再发出网络请求。
    private static NetworkCheck current;
    private final Device device;
    private final ArrayList<WeakReference<Dialogs.Modal>> dialogs = new ArrayList<>();
    private String unseen;

    private final boolean apple;
    private final int boot = Kernel.generation();
    private final long network = NetworkLink.defaultGeneration();
    private boolean missingHelper;

    private NetworkCheck(Device device, boolean apple) {
        this.device = device;
        this.apple = apple;
    }

    private boolean expired() {
        return apple && (boot != Kernel.generation() || network != NetworkLink.defaultGeneration());
    }

    private static String androidNetwork(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return c.getString(R.string.net_unknown);
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null) return c.getString(R.string.net_offline);
            String dns = c.getString(R.string.net_unknown);
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                try {
                    LinkProperties links = cm.getLinkProperties(network);
                    if (links != null) dns = c.getString(NetworkLink.privateDnsActive(links)
                            ? R.string.net_enabled : R.string.net_disabled);
                } catch (RuntimeException ignored) {
                    // Keep the validation and VPN result if the network disappeared.
                }
            }
            String vpn = c.getString(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ? R.string.net_enabled : R.string.net_disabled);
            return c.getString(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ? R.string.net_validated : R.string.net_unverified)
                    + "\n" + c.getString(R.string.net_context, vpn, dns);
        } catch (RuntimeException e) {
            return c.getString(R.string.net_unknown);
        }
    }

    private static String host(Context c) {
        return c.getString(R.string.net_host, androidNetwork(c)) + "\n\n";
    }

    static void show(Activity a, Device device) { show(a, device, false); }

    static void showApple(Activity a) { show(a, Device.PHONE, true); }

    private static boolean running(Activity a, Device device, boolean apple) {
        if (current != null && current.unseen != null && current.expired()) current = null;
        if (current == null || current.unseen != null) return false;
        if (current.device == device && current.apple == apple && !current.expired()) current.observe(a);
        else Dialogs.builder(a).setMessage(a.getString(R.string.net_busy, current.device.system))
                .setPositiveButton(android.R.string.ok, null).show();
        return true;
    }

    private static void show(Activity a, Device device, boolean apple) {
        if (running(a, device, apple)) return;
        Dialogs.Builder dialog = Dialogs.builder(a).setTitle(apple ? R.string.apple_check : R.string.net_check)
                .setNegativeButton(android.R.string.cancel, null);
        if (current != null && current.device == device && current.apple == apple) {
            current.offerRepair(a, dialog);
            selectable(dialog.setMessage(a.getString(R.string.net_previous, current.unseen)).show());
            current = null;
            return;
        }
        if (!device.installed(a)) {
            dialog.setMessage(host(a) + a.getString(R.string.net_not_running)).show();
            return;
        }
        String consent = apple ? a.getString(R.string.apple_consent) + "\n\n" + a.getString(R.string.apple_tls_consent)
                + "\n\n" + a.getString(R.string.apple_content_consent)
                : a.getString(R.string.net_consent, device.system);
        dialog.setMessage(host(a) + consent)
                .setPositiveButton(R.string.net_run, (d, w) -> run(a, device, apple)).show();
    }

    private void observe(Activity a) {
        Dialogs.Modal dialog = Dialogs.builder(a).setTitle(apple ? R.string.apple_check : R.string.net_check)
                .setMessage(host(a) + a.getString(R.string.net_in_progress, device.system))
                .setPositiveButton(android.R.string.ok, null).show();
        dialog.setOwnerActivity(a);
        dialogs.add(new WeakReference<>(dialog));
    }

    private static void run(Activity a, Device device, boolean apple) {
        if (running(a, device, apple)) return;
        current = new NetworkCheck(device, apple);
        current.observe(a);
        current.start(a.getApplicationContext());
    }

    private void start(Context app) {
        new Thread(() -> {
            String result;
            try {
                result = check(app);
            } catch (IOException | ErrnoException | RuntimeException e) {
                result = app.getString(R.string.net_unavailable);
            }
            String guest = result;
            new Handler(Looper.getMainLooper()).post(() -> finish(host(app) + guest));
        }, "guest network check").start();
    }

    private static void selectable(Dialogs.Modal dialog) {
        android.widget.TextView text = dialog.findViewById(android.R.id.message);
        if (text != null) text.setTextIsSelectable(true);
    }

    private void offerRepair(Activity activity, Dialogs.Builder builder) {
        if (apple && missingHelper && !expired())
            builder.setNeutralButton(R.string.apple_repair, (d, w) -> SignInRepair.confirm(activity, boot));
    }

    private void finish(String message) {
        boolean shown = false;
        for (WeakReference<Dialogs.Modal> ref : dialogs) {
            Dialogs.Modal dialog = ref.get();
            if (dialog == null || !dialog.isShowing()) continue;
            Activity a = dialog.getOwnerActivity();
            if (a == null || a.isDestroyed() || a.isFinishing()) continue;
            if (expired()) {
                dialog.setMessage(a.getString(R.string.apple_check_changed));
            } else if (missingHelper && boot == Kernel.generation()) {
                dialog.dismiss();
                Dialogs.Builder builder = Dialogs.builder(a).setTitle(R.string.apple_check)
                        .setMessage(message).setPositiveButton(android.R.string.ok, null);
                offerRepair(a, builder);
                selectable(builder.show());
            } else {
                dialog.setMessage(message);
                selectable(dialog);
            }
            shown = true;
        }
        dialogs.clear();
        if (shown || expired()) current = null;
        else unseen = message;
    }

    private String check(Context c) throws IOException, ErrnoException {
        if (expired() || Device.current(c) != device || !device.ios() || !device.installed(c))
            return c.getString(R.string.net_not_running);
        // 只读取本次独占创建的文件描述符，旧进程的迟到结果无法写入下一次检查。
        File file = new File(device.home(c), "network-check.report");
        Files.deleteIfExists(file.toPath());
        FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW
                | OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0600);
        try {
            if (!Installer.checkNetwork(c, device, apple)) return c.getString(R.string.net_not_running);
            long deadline = SystemClock.elapsedRealtime() + 22000;
            byte[] codes = new byte[apple ? NetworkReport.APPLE_SIZE : 3];
            int n = 0;
            while (SystemClock.elapsedRealtime() < deadline) {
                // After a handover keep ownership until the guest finishes.
                // An earlier request must never write into a new report.
                if (Device.current(c) != device || (apple && boot != Kernel.generation()))
                    return c.getString(R.string.net_unavailable);
                int bytes = Os.read(fd, codes, n, codes.length - n);
                if (bytes > 0) n += bytes;
                if (apple ? NetworkReport.appleComplete(codes, n) : NetworkReport.complete(codes, n)) break;
                SystemClock.sleep(150);
            }
            String payload = new String(codes, 0, n, StandardCharsets.US_ASCII);
            if (apple && !"B".equals(payload)) return appleReport(c, payload);
            return report(c, device.system, payload);
        } finally {
            try { Os.close(fd); } finally { Files.deleteIfExists(file.toPath()); }
        }
    }

    private static String report(Context c, String system, String codes) {
        if ("B".equals(codes)) return c.getString(R.string.net_busy, system);
        String stages = NetworkReport.stages(codes);
        if (stages == null) return c.getString(R.string.net_unavailable);
        return c.getString(R.string.net_report, system, status(c, stages.charAt(0)),
                status(c, stages.charAt(1)), status(c, stages.charAt(2)));
    }

    private String appleReport(Context c, String payload) {
        String codes = NetworkReport.appleStages(payload);
        if (codes == null) return c.getString(R.string.net_unavailable);
        missingHelper = codes.charAt(0) == '-';
        String details = c.getString(R.string.apple_report,
                c.getString(codes.charAt(0) == '+' ? R.string.apple_agent_ok : R.string.apple_agent_missing),
                registration(c, codes.charAt(1)), registration(c, codes.charAt(2)),
                status(c, codes.charAt(3)), status(c, codes.charAt(4)),
                status(c, codes.charAt(5)), status(c, codes.charAt(6)));
        boolean store = NetworkReport.hasStoreChecks(codes);
        if (store) {
            String hardware = codes.substring(NetworkReport.STORE_STAGES);
            details += "\n\n" + c.getString(R.string.apple_profile_report,
                    status(c, hardware.charAt(0)), status(c, hardware.charAt(1)));
            if (hardware.indexOf('-') >= 0) details += "\n\n" + c.getString(R.string.apple_profile_help);
        }
        if (NetworkReport.hasAccountTLS(codes)) {
            String tls = codes.substring(NetworkReport.APPLE_PATH_STAGES, NetworkReport.ACCOUNT_STAGES);
            details += "\n\n" + c.getString(R.string.apple_tls_report, status(c, tls.charAt(0)),
                    status(c, tls.charAt(1)), status(c, tls.charAt(2)), status(c, tls.charAt(3)));
            boolean issue = !"++++".equals(tls);
            if (store) {
                String content = codes.substring(NetworkReport.ACCOUNT_STAGES, NetworkReport.STORE_STAGES);
                details += "\n\n" + c.getString(R.string.apple_content_report, status(c, content.charAt(0)),
                        status(c, content.charAt(1)), status(c, content.charAt(2)), status(c, content.charAt(3)));
                issue |= !"++++".equals(content);
            }
            if (issue) details += "\n\n" + c.getString(R.string.apple_tls_help);
        }
        if (codes.length() >= NetworkReport.APPLE_PATH_STAGES) {
            boolean v4 = codes.charAt(9) == '+', v6 = codes.charAt(10) == '+';
            String ip = v4 && v6 ? "IPv4 + IPv6" : v4 ? "IPv4" : v6 ? "IPv6" : c.getString(R.string.net_unknown);
            details += "\n\n" + c.getString(R.string.apple_path_report, status(c, codes.charAt(7)),
                    pathStatus(c, codes.charAt(8)), ip, pathStatus(c, codes.charAt(11)),
                    pathStatus(c, codes.charAt(12)), pathStatus(c, codes.charAt(13)), pathStatus(c, codes.charAt(14)));
            if (NetworkReport.routeIssue(codes)) details += "\n\n" + c.getString(R.string.apple_path_help);
        }
        if (codes.charAt(0) == '-') details += "\n\n" + c.getString(R.string.apple_agent_help);
        // The catalog can answer even when the native app is missing.
        // Only offer the TestFlight page if iOS can route it to the store.
        if (codes.charAt(1) == '-') details += "\n\n" + c.getString(R.string.apple_store_help);
        else if (codes.charAt(1) == '+' && codes.charAt(2) == '-')
            details += "\n\n" + c.getString(R.string.apple_testflight_help);
        File root = new File(device.home(c), "root");
        android.content.SharedPreferences prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        PackageBootstrap.ExtensionState ext = PackageBootstrap.inspectExtensions(root);
        boolean pkgEnabled = prefs.getBoolean(PackageBootstrap.ENABLED + device.model, false);
        boolean tweaksEnabled = pkgEnabled && ext.bootstrapInstalled
                && prefs.getBoolean(PackageBootstrap.TWEAKS_ENABLED + device.model, false);
        String pkgState = c.getString(!ext.bootstrapInstalled ? R.string.apple_extensions_not_installed
                : pkgEnabled ? R.string.net_enabled : R.string.net_disabled);
        String tweakState = c.getString(tweaksEnabled ? R.string.net_enabled : R.string.net_disabled);
        details += "\n\n" + c.getString(R.string.apple_extensions_report, pkgState, tweakState,
                ext.launchDaemons, ext.iokitServices, ext.tweakLibraries, ext.daemonTargets);
        details += "\n\n" + c.getString(R.string.apple_facetime_note);
        return details;
    }

    private static String registration(Context c, char code) {
        return c.getString(code == '+' ? R.string.apple_registered :
                code == '-' ? R.string.apple_unregistered : R.string.net_unknown);
    }

    private static String pathStatus(Context c, char code) {
        if (code == '?') return c.getString(R.string.net_unknown);
        if (code == 'C') return c.getString(R.string.apple_connection_required);
        return status(c, code);
    }

    private static String status(Context c, char code) {
        switch (code) {
            case '+': return c.getString(R.string.net_ok);
            case '-': return c.getString(R.string.net_failed);
            case 'D': return c.getString(R.string.apple_dns);
            case 'N': return c.getString(R.string.apple_offline);
            case 'R': return c.getString(R.string.apple_redirect);
            case 'H': return c.getString(R.string.net_http);
            case 'S': return c.getString(R.string.net_tls);
            case 'T': return c.getString(R.string.net_timeout);
            default: return c.getString(R.string.net_skipped);
        }
    }
}
