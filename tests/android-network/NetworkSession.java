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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Manual Android emulator test. No guest, account, HTTP requests or stored credentials. */
public final class NetworkSession extends Instrumentation {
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
        start();
    }

    @Override public void onStart() {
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
