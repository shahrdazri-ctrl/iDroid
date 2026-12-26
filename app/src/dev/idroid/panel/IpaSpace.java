// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.IOException;
import java.util.function.LongSupplier;
import java.util.zip.ZipEntry;

/** The inbox only receives Payload/. The source may be a one-shot stream with no known size. */
final class IpaSpace {
    static final long RESERVE = 8L << 20; // leave room for receipts and cleanup, even on a failed update
    private static final long INTERVAL = 1L << 20;
    private final LongSupplier available;
    private long remaining;
    private int entries;

    IpaSpace(LongSupplier available) {
        this.available = available;
    }

    static final class Full extends IOException {
        private static final long serialVersionUID = 1L;
        final long needed, free;

        Full(long bytes, long free, boolean knownPayload) {
            super("Insufficient storage to unpack IPA");
            // 流式解包只知道下一块的大小，不把它当作整个安装的空间需求。
            needed = knownPayload ? (bytes > Long.MAX_VALUE - RESERVE ? Long.MAX_VALUE : bytes + RESERVE) : -1;
            this.free = free;
        }
    }

    static long addPayloadBytes(long bytes, ZipEntry e) {
        if (IpaPayload.sidecar(e.getName())) return bytes;
        int start = 0;
        while (e.getName().startsWith("./", start)) start += 2;
        if (e.isDirectory() || !e.getName().startsWith("Payload/", start)) return bytes;
        long size = e.getSize();
        return size > Long.MAX_VALUE - bytes ? Long.MAX_VALUE : bytes + size;
    }

    interface Progress {
        void copied(long bytes) throws IOException;
    }

    static void copyArchive(java.io.InputStream input, java.io.RandomAccessFile tmp,
                            long declared, IpaSpace space, Progress progress) throws IOException {
        space.check(Math.max(0, declared));
        byte[] buf = new byte[65536];
        long remaining = declared, total = 0;
        int stalled = 0;
        while (remaining != 0) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            int n = input.read(buf, 0, remaining < 0 ? buf.length : (int) Math.min(buf.length, remaining));
            if (n < 0 && remaining < 0) break;
            if (n < 0) throw new java.io.EOFException("Incomplete IPA");
            if (n == 0) {
                // Some document providers briefly return zero while filling a
                // stream. Retry with bounded backoff and honour cancellation.
                if (++stalled > 8) throw new IOException("Stalled IPA stream");
                try {
                    Thread.sleep(1L << (stalled - 1));
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException();
                }
                continue;
            }
            stalled = 0;
            space.beforeWrite(n);
            tmp.write(buf, 0, n);
            total += n;
            progress.copied(total);
            if (remaining > 0) remaining -= n;
        }
    }

    void check(long bytes) throws Full {
        refresh(bytes, bytes > 0);
    }

    private void refresh(long bytes, boolean knownPayload) throws Full {
        long free = available.getAsLong();
        if (free < RESERVE || bytes > free - RESERVE) throw new Full(bytes, free, knownPayload);
        remaining = Math.min(INTERVAL, free - RESERVE);
        entries = 0;
    }

    void entry() throws Full {
        // 小文件、空目录也会占用磁盘块，不能只根据已写入的字节数复查。
        if (++entries >= 128) check(0);
    }

    void beforeWrite(int count) throws Full {
        if (remaining < count) refresh(count, false);
        remaining -= count;
    }
}
