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
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Disposable AVD only. Exercise AudioTrack with silence and no recording permission. */
final class AudioSession {
    static void verify(Context context) throws Exception {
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
            // mode and switch back. The middle two tracks share counters.
            for (int step = 0; step < 4; ++step) {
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
                    byte[] silence = new byte[480 * 2 * (bits / 8)];
                    out.write(silence, 0, 1);
                    out.write(silence, 1, silence.length - 1);
                    long until = SystemClock.elapsedRealtime() + 4000;
                    while (link.outputLatencyMs() == 0 && SystemClock.elapsedRealtime() < until)
                        Thread.sleep(2);
                    if (link.outputLatencyMs() == 0)
                        throw new AssertionError("No AudioTrack start at step " + step);
                    while ((link.outputLatencyMs() != 0 || link.playing()) && SystemClock.elapsedRealtime() < until)
                        Thread.sleep(5);
                    if (link.outputLatencyMs() != 0 || link.playing())
                        throw new AssertionError("Speaker did not drain at step " + step);
                    String report = AudioLink.musicReport();
                    if (step == 1 || step == 2) {
                        if (!report.contains("starts=" + step + " ·") || !report.contains("errors=0 ·")
                                || report.contains("start frames=0 ·") || !report.endsWith("ms ago"))
                            throw new AssertionError("Music mode did not follow reconnect at step " + step + " " + report);
                    } else if (!report.isEmpty()) {
                        throw new AssertionError("Stale music settings at step " + step);
                    }
                    if (step < 3) {
                        select(settings, step < 2);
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

    private static void select(SharedPreferences prefs, boolean music) {
        prefs.edit().putBoolean(AudioLink.MUSIC, music).putBoolean(MainActivity.AUDIO_EFFECTS, !music).apply();
    }
}
