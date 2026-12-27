// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Manual Android emulator test. No guest, account or stored credentials. */
public final class NetworkSession extends Instrumentation {
    private boolean publicCatalog;
    private static final String[] HOSTS = {
            "account.apple.com", "appleid.cdn-apple.com", "idmsa.apple.com", "gsa.apple.com",
            "apps.apple.com", "itunes.apple.com",
            "amp-api-edge.apps.apple.com", "testflight.apple.com"
    };

    private static native byte[] answers(String host);

    private static boolean published(File home) throws IOException {
        File v4 = new File(home, "network-v4"), path = new File(home, "network-path");
        if (!v4.isFile() || !path.isFile() || !new File(home, "network-dns").isFile()) return false;
        byte[] stamp = Files.readAllBytes(path.toPath());
        if (stamp.length != 8 || ByteBuffer.wrap(stamp).getInt() != 0x49584e48 ||
                ByteBuffer.wrap(stamp).getInt(4) == 0) return false;
        // Android's stock AVD has an IPv4 default route. Do not require
        // plaintext nameservers when Private DNS has taken over.
        byte[] routes = Files.readAllBytes(v4.toPath());
        if (routes.length % 16 != 0) return false;
        ByteBuffer records = ByteBuffer.wrap(routes);
        for (int p = 0; p < routes.length; p += 16)
            if (records.getInt(p) != 0 && (records.getInt(p + 12) & 1) != 0) return true;
        return false;
    }

    private static String tls(String host, InetAddress address) {
        boolean connected = false;
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(address, 443), 4000);
            connected = true;
            raw.setSoTimeout(4000);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket socket = (SSLSocket) factory.createSocket(raw, host, 443, true)) {
                SSLParameters params = socket.getSSLParameters();
                // The underlying TCP socket was opened by address. Request
                // the same named service we validate in the handshake.
                params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                params.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(params);
                socket.startHandshake();
                return "TLS ok";
            }
        } catch (IOException failure) {
            return TlsReport.failureLabel(failure, connected);
        }
    }

    private static String probe(String host) throws IOException {
        byte[] reply = answers(host);
        if (reply == null) return "resolver socket unavailable";
        if (reply.length != 328) return "unexpected record";
        ByteBuffer header = ByteBuffer.wrap(reply).order(ByteOrder.nativeOrder());
        int v4 = header.getInt(), v6 = header.getInt();
        if (v4 < 0 || v6 < 0 || v4 > 16 || v6 > 16) return "invalid counts";
        if (v4 + v6 == 0) {
            try {
                if (InetAddress.getAllByName(host).length > 0) return "no guest answers, Android resolved";
            } catch (IOException ignored) { }
            return "no guest or Android answers";
        }
        String family = v4 == 0 ? "IPv6" : v6 == 0 ? "IPv4" : "dual";
        String first = null;
        for (int i = 0; i < 2; ++i) {
            if (i < v4) {
                String result = tls(host, InetAddress.getByAddress(Arrays.copyOfRange(reply, 8 + i * 4, 12 + i * 4)));
                if ("TLS ok".equals(result)) return family + " TLS ok";
                if (first == null) first = result;
            }
            if (i < v6) {
                String result = tls(host, InetAddress.getByAddress(Arrays.copyOfRange(reply, 72 + i * 16, 88 + i * 16)));
                if ("TLS ok".equals(result)) return family + " TLS ok";
                if (first == null) first = result;
            }
        }
        // Compare with Android's normal resolver. A successful control
        // cannot make a failed kernel-path check pass.
        try {
            return family + " " + first + ", Android control " + tls(host, InetAddress.getByName(host));
        } catch (IOException ignored) {
            return family + " " + first + ", Android control no answer";
        }
    }

    @Override public void onCreate(Bundle params) {
        super.onCreate(params);
        publicCatalog = params != null && "1".equals(params.getString("public_catalog"));
        start();
    }

    private boolean catalogPage(StringBuilder lines, AppleCatalog.Page page, String term, String id) {
        String label = page == AppleCatalog.Page.SEARCH ? term : page.name();
        long start = SystemClock.elapsedRealtime();
        try {
            List<AppleCatalog.Item> items = new AppleCatalog(page, "us", term).fetch();
            lines.append("Android public catalog  ").append(label).append("  ").append(items.size()).append(" rows\n");
            boolean found = false;
            for (AppleCatalog.Item item : items) {
                byte[] command = AppleLink.command(item.url);
                if (command == null || command[1] != 's') return false;
                if (id != null && term.equals(item.name) && "Apple".equals(item.developer) &&
                        Arrays.equals(command, ("[s" + id + "]").getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                    if (item.minimumIOS == null || item.version == null || item.bytes <= 0 ||
                            item.price == null || item.genre == null) return false;
                    lines.append("Verified public version, size, requirement, price and category for ").append(label).append('\n');
                    found = true;
                }
            }
            if (id == null) return items.size() >= 5;
            if (found) lines.append("Verified Apple listing and iPhone command for ").append(label).append('\n');
            return found;
        } catch (IOException | RuntimeException failure) {
            lines.append("Android public catalog unavailable  ").append(label).append("  ")
                    .append(AppleCatalog.issue(failure)).append(" after ")
                    .append(SystemClock.elapsedRealtime() - start).append(" ms\n");
            return false;
        }
    }

    private void checkCatalog() {
        StringBuilder lines = new StringBuilder();
        boolean ok = catalogPage(lines, AppleCatalog.Page.SEARCH, "TestFlight", "899247664");
        // The TestFlight request may have waited for DNS to recover.
        long first = SystemClock.elapsedRealtime();
        ok &= catalogPage(lines, AppleCatalog.Page.FREE, "", null);
        ok &= catalogPage(lines, AppleCatalog.Page.PAID, "", null);
        // Observe Apple's documented Search API rate limit even on a fast route.
        long delay = first + 3300 - SystemClock.elapsedRealtime();
        if (delay > 0) SystemClock.sleep(delay);
        ok &= catalogPage(lines, AppleCatalog.Page.SEARCH, "GarageBand", "408709785");
        for (AppleCatalog.Page shortcut : new AppleCatalog.Page[]{
                AppleCatalog.Page.TESTFLIGHT, AppleCatalog.Page.GARAGEBAND}) {
            SystemClock.sleep(3300);
            ok &= catalogPage(lines, shortcut, shortcut.title, shortcut.id);
        }
        if (ok) lines.append("Passed Android public iPhone catalog checks");
        Bundle report = new Bundle();
        report.putString("stream", lines.toString());
        finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }

    @Override public void onStart() {
        if (publicCatalog) {
            checkCatalog();
            return;
        }
        Context context = getTargetContext();
        StringBuilder lines = new StringBuilder();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        boolean ok = false;
        try {
            System.loadLibrary("dnsprobe");
            File home = context.getFilesDir();
            NetworkLink.start(context, home);
            for (int i = 0; i < 50 && !published(home); ++i) SystemClock.sleep(200);
            if (!published(home)) throw new IllegalStateException();
            lines.append("Android published the IPv4 default route, path stamp and DNS policy\n");
            List<Future<String>> checks = new ArrayList<>();
            for (String host : HOSTS) checks.add(pool.submit(() -> probe(host)));
            ok = true;
            for (int i = 0; i < HOSTS.length; ++i) {
                String result = checks.get(i).get(50, TimeUnit.SECONDS);
                lines.append("Android resolver  ").append(HOSTS[i]).append("  ").append(result).append('\n');
                ok &= TlsReport.passed(result);
            }
        } catch (Exception | LinkageError failure) {
            ok = false;
            lines.append("Android network test stopped during setup or connection\n");
        } finally {
            pool.shutdownNow();
        }
        if (ok) lines.append("Passed Android resolver and eight Apple TLS handshakes");
        Bundle report = new Bundle();
        report.putString("stream", lines.toString());
        finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }
}
