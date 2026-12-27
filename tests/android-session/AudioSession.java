// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.File;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Disposable AVD only. Exercise AudioTrack with silence and no recording permission. */
final class AudioSession {
    static void verify(Context context) throws Exception {
        volume(context);
        AudioVolumeReconnectTest.main(new String[0]);
        AudioEofTest.main(new String[0]);
        File path = new File(context.getCacheDir(), "music.sock");
        if (path.exists()) throw new AssertionError("Expected a fresh speaker socket");
        SharedPreferences settings = context.getSharedPreferences("panel", 0);
        AudioLink link = new AudioLink();
        try (LocalSocket listener = new LocalSocket(LocalSocket.SOCKET_STREAM)) {
            listener.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            LocalServerSocket server = new LocalServerSocket(listener.getFileDescriptor());
            select(settings, false);
            link.start(context, path);
            // Same worker throughout. Enter music mode, reconnect in music
            // mode and switch back. The middle three tracks share counters.
            for (int step = 0; step < 5; ++step) {
                StructPollfd poll = new StructPollfd();
                poll.fd = listener.getFileDescriptor();
                poll.events = (short) OsConstants.POLLIN;
                if (Os.poll(new StructPollfd[]{poll}, 6000) == 0)
                    throw new AssertionError("No speaker connection at step " + step);
                try (LocalSocket peer = server.accept()) {
                    int bits = step % 2 == 0 ? 16 : 32;
                    OutputStream out = peer.getOutputStream();
                    out.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(0x55414449).putInt(48000).putInt(2).putInt(bits).array());
                    boolean longer = step == 1 || step == 2;
                    byte[] silence = new byte[(longer ? 1024 : 480) * 2 * (bits / 8)];
                    if (longer) {
                        out.write(silence);  // one complete guest mix in the socket
                    } else {
                        out.write(silence, 0, 1);
                        out.write(silence, 1, silence.length - 1);
                    }
                    long until = SystemClock.elapsedRealtime() + 4000;
                    while (link.outputLatencyMs() == 0 && SystemClock.elapsedRealtime() < until)
                        Thread.sleep(2);
                    if (link.outputLatencyMs() == 0)
                        throw new AssertionError("No AudioTrack start at step " + step);
                    // The first mix has already started. Supply three more
                    // complete mixes to the running 16- or 32-bit track. Keep
                    // the total below the backlog threshold even if coalesced.
                    if (longer) {
                        for (int i = 0; i < 3; i++) out.write(silence);
                    }
                    while ((link.outputLatencyMs() != 0 || link.playing()) && SystemClock.elapsedRealtime() < until)
                        Thread.sleep(5);
                    if (link.outputLatencyMs() != 0 || link.playing())
                        throw new AssertionError("Speaker did not drain at step " + step);
                    String report = AudioLink.musicReport();
                    if (step >= 1 && step <= 3) {
                        if (!report.contains("starts=" + step + " ·") || !report.contains("errors=0 ·")
                                || report.contains("start frames=0 ·") || !report.endsWith("ms ago")
                                || !report.contains("leading frames=" + (longer ? 32 : 576) + " ·"))
                            throw new AssertionError("Music mode did not follow reconnect at step " + step + " " + report);
                    } else if (!report.isEmpty()) {
                        throw new AssertionError("Stale music settings at step " + step);
                    }
                    if (step < 4) {
                        select(settings, step < 3);
                        link.reconnect();
                    }
                }
            }
        } finally {
            link.stop();
            path.delete();
            settings.edit().remove(AudioLink.MUSIC).remove(MainActivity.AUDIO_EFFECTS).apply();
        }
    }

    // Only exchange synthetic levels on the private socket. Do not
    // read or set any volume on the user's speakers or headphones.
    private static void volume(Context context) throws Exception {
        File path = new File(context.getCacheDir(), "levels.sock");
        if (path.exists()) throw new AssertionError("Expected a fresh volume socket");
        int current = 0x4C564449, replay = 0x52564449;
        LinkedBlockingQueue<Runnable> work = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<Float> levels = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<Integer> readings = new LinkedBlockingQueue<>();
        VolumePoll poll = new VolumePoll(work::add, Runnable::run, () -> 4, readings::add);
        VolumeLink link = new VolumeLink(path.getPath(),
                (level, old) -> levels.add(old ? -level : level), null, poll);
        try (LocalSocket listener = new LocalSocket(LocalSocket.SOCKET_STREAM)) {
            listener.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            LocalServerSocket server = new LocalServerSocket(listener.getFileDescriptor());
            link.start();
            for (int pass = 0; pass < 2; pass++) {
                StructPollfd wait = new StructPollfd();
                wait.fd = listener.getFileDescriptor();
                wait.events = (short) OsConstants.POLLIN;
                if (Os.poll(new StructPollfd[]{wait}, 6000) == 0)
                    throw new AssertionError("Missing volume connection " + pass);
                try (LocalSocket peer = server.accept()) {
                    peer.setSoTimeout(3000);
                    OutputStream out = peer.getOutputStream();
                    ByteBuffer records = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN);
                    records.putInt(replay).putFloat(.25f).putInt(current).putFloat(Float.NaN)
                            .putInt(current).putFloat(2f).putInt(0).putFloat(1f)
                            .putInt(current).putFloat(-1f).putInt(current).putFloat(.75f);
                    out.write(records.array(), 0, 3);
                    out.write(records.array(), 3, 45);
                    if (!Float.valueOf(-.25f).equals(levels.poll(3, TimeUnit.SECONDS)) ||
                            !Float.valueOf(.75f).equals(levels.poll(3, TimeUnit.SECONDS)))
                        throw new AssertionError("Invalid volume or replay on pass " + pass);
                    poll.request();
                    if (work.size() != 1) throw new AssertionError("No connected volume read");
                    work.remove().run();
                    if (!Integer.valueOf(4).equals(readings.poll())) throw new AssertionError("No current level");
                    poll.request();  // hold across disconnect or stop
                    if (work.size() != 1) throw new AssertionError("Missing pending volume read");
                    DataInputStream in = new DataInputStream(new LocalSocketInput(peer.getInputStream()));
                    byte[] packet = new byte[8];
                    for (float value : new float[]{0f, .5f, 1f}) {
                        link.set(value);
                        in.readFully(packet);
                        ByteBuffer answer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
                        if (answer.getInt() != current || answer.getFloat() != value)
                            throw new AssertionError("Stale volume write");
                    }
                    if (pass == 1) link.stop();
                }
                if (pass == 0) {
                    // Wait for a new connection before completing the old read.
                    if (Os.poll(new StructPollfd[]{wait}, 6000) == 0) throw new AssertionError("No reconnect");
                }
                work.remove().run();
                if (!readings.isEmpty()) throw new AssertionError("Old volume survived reconnect or stop");
            }
        } finally {
            link.stop();
            path.delete();
        }
    }

    private static void select(SharedPreferences prefs, boolean music) {
        prefs.edit().putBoolean(AudioLink.MUSIC, music).putBoolean(MainActivity.AUDIO_EFFECTS, !music).apply();
    }
}
