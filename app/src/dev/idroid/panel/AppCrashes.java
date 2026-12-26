// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded process reports. Never retain arbitrary log fields, exception text, paths or addresses. */
final class AppCrashes {
    static final int LIMIT = 256 * 1024;
    static final int GROUPS = 12;

    static final class Entry {
        final boolean extension;
        final String process, signal;
        int count;

        Entry(boolean extension, String process, String signal) {
            this.extension = extension;
            this.process = process;
            this.signal = signal;
        }
    }

    private static final String WORD = "(?:0|0x[0-9a-f]{1,16})";
    private static final String UUID = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final String NAME = "[\\p{L}\\p{Nd}_][\\p{L}\\p{M}\\p{Nd}_. +()-]{0,63}";
    private static final String PID = "[1-9][0-9]{0,9}";
    private static final String PATH = "(?:/Applications|/System/Applications|/(?:private/)?var/containers/Bundle/Application/"
            + UUID + ")/(" + NAME + ")\\.app/(?:PlugIns/(" + NAME + ")\\.appex/)?(" + NAME + ")";
    private static final Pattern CRASH = Pattern.compile(
            "ikernel: guest (fault|breakpoint \\(brk\\)|illegal instruction) \\(" + PATH
            + " pid " + PID + "\\): signal (4|5|7|8|11)"
            + " code -?[0-9]{1,10} pc " + WORD + " lr " + WORD + " sp " + WORD + " fault " + WORD);
    private static final Pattern LOAD = Pattern.compile("ikernel: cannot load (dyld for )?" + PATH + ": errno ([0-9]{1,4})");
    private static final Pattern ABORT = Pattern.compile("ikernel: (?:abort|terminate)_with_payload \\(pid "
            + PID + " " + PATH + "\\) namespace ([0-9]{1,20}) code (" + WORD + "): .*");
    private static final Pattern EVENT = Pattern.compile("ikernel: (app mapped|watchdog request|uncaught exception) \\(pid "
            + PID + " " + PATH + "\\)");
    private static final Pattern EXIT = Pattern.compile("ikernel: app exit \\(pid " + PID + " " + PATH + "\\) status (" + WORD + ")");
    private static final Pattern JETSAM = Pattern.compile("ikernel: jetsam: pid " + PID + " \\(" + PATH
            + ", host " + PID + "\\) shed (?:suspended app )?at memory level [0-9]+ .*");
    // The parent may reap a failed launch before the guest publishes a
    // Darwin wait status. Linux reports a plain exit code in this record.
    private static final Pattern REAPED = Pattern.compile("ikernel: pid " + PID + " \\(" + PATH + ", host "
            + PID + "\\) ended without notice: exit status ([1-9][0-9]{0,2})");
    private static final Pattern KILL = Pattern.compile("ikernel: pid " + PID + " \\(" + PATH + ", host " + PID
            + "\\) (ended without notice: host signal|ended by pid " + PID + " \\([^\\r\\n]{1,64}\\): signal) ([0-9]{1,2})");
    private static final Pattern IDENTIFIER = Pattern.compile("0[xX]|[0-9]{7}|[0-9a-fA-F]{12}");

    // Linux signals at the point of the report, before trap::guest_crashed maps them to Darwin.
    private static String signal(String reason, String number) {
        if (reason.equals("breakpoint (brk)")) return number.equals("5") ? "SIGTRAP" : null;
        if (reason.equals("illegal instruction")) return number.equals("4") ? "SIGILL" : null;
        switch (number) {
            case "7": return "SIGBUS";
            case "8": return "SIGFPE";
            case "11": return "SIGSEGV";
            default: return null;
        }
    }

    private static void count(String line, LinkedHashMap<String, Entry> groups) {
        Matcher m = CRASH.matcher(line);
        int first = 1;
        String signal;
        if (m.matches()) {
            first = 2;
            signal = signal(m.group(1), m.group(5));
        } else if ((m = LOAD.matcher(line)).matches()) {
            first = 2;
            signal = (m.group(1) == null ? "LOAD " : "DYLD ") + m.group(5);
        } else if ((m = ABORT.matcher(line)).matches()) {
            // Darwin OS_REASON_DYLD and dyld_priv.h termination codes.
            signal = "ABORT";
            if ("6".equals(m.group(4))) {
                signal = "DYLD";
                if ("0x1".equals(m.group(5))) signal = "LIBRARY";
                if ("0x4".equals(m.group(5))) signal = "SYMBOL";
            }
        } else if ((m = JETSAM.matcher(line)).matches()) {
            signal = "MEMORY";
        } else if ((m = REAPED.matcher(line)).matches()) {
            if (Integer.parseInt(m.group(4)) > 255) return;
            signal = "EXIT " + m.group(4);
        } else if ((m = KILL.matcher(line)).matches()) {
            signal = (m.group(4).startsWith("ended by") ? "GUEST " : "HOST ") + m.group(5);
        } else if ((m = EVENT.matcher(line)).matches()) {
            first = 2;
            signal = m.group(1).equals("app mapped") ? "MAPPED"
                    : m.group(1).equals("watchdog request") ? "WATCHDOG" : "EXCEPTION";
        } else if ((m = EXIT.matcher(line)).matches()) {
            if (m.group(4).length() > 6) return;
            int status = Integer.decode(m.group(4));
            // Darwin wait status. A terminal signal can arrive without a fault
            // report, for example SIGABRT from the process itself.
            int number = status & 127;
            if (number != 0) {
                if (number > 31 || status > 255) return;
                signal = number == 6 ? "SIGABRT" : "GUEST " + number;
            } else {
                if (status < 256 || (status & 255) != 0) return;
                signal = "EXIT " + (status >> 8);
            }
        } else return;
        if (signal == null) return;
        boolean extension = m.group(first + 1) != null;
        String name = m.group(extension ? first + 1 : first);
        // For user-installed apps use the bundle stem even for a generic executable
        // like Runner. Keep the stronger name match for system processes.
        if (!name.equals(m.group(first + 2)) &&
                line.lastIndexOf("/var/containers/Bundle/Application/", m.start(first)) < 0) return;
        if (name.endsWith(" ") || IDENTIFIER.matcher(name).find()) return;
        String key = (extension ? "e" : "a") + name + "/" + signal;
        Entry e = groups.get(key);
        if (e == null) groups.put(key, e = new Entry(extension, name, signal));
        e.count++;
    }

    // Stable only within this export. No executable, container, path or guest text.
    static String anonymous(List<Entry> current, List<Entry> previous) {
        StringBuilder text = new StringBuilder("iDroid launch events v1\n");
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            List<Entry> entries = i == 0 ? current : previous;
            text.append(i == 0 ? "current\n" : "previous\n");
            for (Entry e : entries) {
                String key = (e.extension ? "E" : "A") + e.process;
                if (!names.contains(key)) names.add(key);
                text.append(e.extension ? "extension-" : "app-").append(names.indexOf(key) + 1)
                        .append(' ').append(e.signal).append(" x").append(e.count).append('\n');
            }
        }
        return text.toString();
    }

    static List<Entry> read(File log) throws IOException {
        if (Files.notExists(log.toPath(), LinkOption.NOFOLLOW_LINKS)) return Collections.emptyList();
        if (!Files.isRegularFile(log.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        byte[] tail;
        try (SeekableByteChannel in = Files.newByteChannel(log.toPath(),
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = in.size();
            int length = (int) Math.min(size, LIMIT);
            long from = size - length;
            // Include one boundary byte to tell a complete first line from the end of another.
            tail = new byte[length + 1];
            if (from == 0) tail[0] = '\n';
            in.position(Math.max(0, from - 1));
            ByteBuffer bytes = ByteBuffer.wrap(tail);
            if (from == 0) bytes.position(1);
            while (bytes.hasRemaining()) if (in.read(bytes) <= 0) throw new IOException();
        }

        // The log has no event timestamps. Order groups by the last complete report we saw.
        LinkedHashMap<String, Entry> groups = new LinkedHashMap<>(16, 0.75f, true);
        int start = -1;
        for (int i = 0; i < tail.length; i++) {
            if (tail[i] != '\n') continue;
            if (start >= 0 && i > start && i - start <= 1400 && tail[start] == 'i')
                count(new String(tail, start, i - start, StandardCharsets.UTF_8), groups);
            start = i + 1;
        }
        List<Entry> recent = new ArrayList<>(groups.values());
        Collections.reverse(recent);
        return recent.subList(0, Math.min(GROUPS, recent.size()));
    }
}
