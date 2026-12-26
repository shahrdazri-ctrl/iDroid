// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

public class AppCrashesTest {
    private static final String APPS = "/Applications/";
    private static final String INSTALLED =
            "/private/var/containers/Bundle/Application/10000000-1234-1234-bcde-0123456789AB/";

    private static String report(String path, int signal) {
        String why = signal == 5 ? "breakpoint (brk)" : signal == 4 ? "illegal instruction" : "fault";
        return "ikernel: guest " + why + " (" + path + " pid 42): signal " + signal
                + " code -1 pc 0xabcdef lr 0x40 sp 0x120 fault 0\n";
    }

    private static List<AppCrashes.Entry> read(Path file, String data) throws IOException {
        Files.write(file, data.getBytes(StandardCharsets.UTF_8));
        return AppCrashes.read(file.toFile());
    }

    private static void expect(AppCrashes.Entry e, String name, boolean extension, String signal, int count) {
        if (!name.equals(e.process) || extension != e.extension || !signal.equals(e.signal) || count != e.count)
            throw new AssertionError("wrong group");
    }

    public static void main(String[] args) throws IOException {
        Path file = Files.createTempFile("app-crash-test", ".log");
        try {
            String app = report(INSTALLED + "Test.app/Test", 11);
            String ext = report(APPS + "Other.app/PlugIns/Test.appex/Test", 5);
            List<AppCrashes.Entry> groups = read(file, app + ext + report(APPS + "Test.app/Test", 5)
                    + "ikernel: guest process ends on signal 5\n"
                    + "ikernel: pid 42 (/Applications/Test.app/Test) exits, status 0x5\n"
                    + ext.replace("pid 42", "pid 43"));
            if (groups.size() != 3) throw new AssertionError();
            expect(groups.get(0), "Test", true, "SIGTRAP", 2);
            expect(groups.get(1), "Test", false, "SIGTRAP", 1);
            expect(groups.get(2), "Test", false, "SIGSEGV", 1);
            String path = "/System/Applications/Some App.app/Some App";
            groups = read(file, report(path, 4) + report(path, 7) + report(path, 8));
            if (groups.size() != 3) throw new AssertionError();
            expect(groups.get(0), "Some App", false, "SIGFPE", 1);
            expect(groups.get(1), "Some App", false, "SIGBUS", 1);
            expect(groups.get(2), "Some App", false, "SIGILL", 1);

            for (String name : new String[]{"3DViewer", "Client.Dev", "Client (Debug)", "Client++", "Εφαρμογή", "测试"}) {
                if (read(file, report(INSTALLED + name + ".app/Runner", 11)).size() != 1)
                    throw new AssertionError("unreported application");
            }
            String invalid = "a message: " + app + report("/usr/libexec/helper", 11)
                    + report("/tmp/Test.app/Test", 7) + report(APPS + "Test.app/other", 11)
                    + app.replace("fault 0", "fault 0 extra") + ext.replace("signal 5", "signal 11")
                    + ext.replace("breakpoint (brk)", "exit") + report(path, 9)
                    + "ikernel: guest process ends on signal 11\n";
            for (String name : new String[]{"mail@example.org", "a/b", "Data0x123", "a123456789",
                    "Row\u202eTest", "Test%p", "abcDE1234567", "App\nOther", "Person\tName"})
                invalid += report(APPS + name + ".app/" + name, 11);
            if (!read(file, invalid + app.trim()).isEmpty()) throw new AssertionError("unsafe or partial input");

            String exe = INSTALLED + "Demo.app/Runner";
            String pid = "(pid 42 " + exe + ")";
            String abort = "ikernel: abort_with_payload " + pid + " namespace 6 code ";
            String lines = report(exe, 11)
                    + "ikernel: app mapped " + pid + "\n"
                    + "ikernel: cannot load " + exe + ": errno 8\n"
                    + abort + "0x1: private library path\n" + abort + "0x4: private symbol\n"
                    + "ikernel: watchdog request " + pid + "\n"
                    + "ikernel: uncaught exception " + pid + "\n"
                    + "ikernel: app exit " + pid + " status 0x100\n"
                    + "ikernel: jetsam: pid 42 (" + exe + ", host 93) shed at memory level 5 (available 42 of 99 kB)\n"
                    + "ikernel: pid 42 (" + exe + ", host 93) ended without notice: host signal 9\n"
                    + "ikernel: pid 42 (" + exe + ", host 93) ended by pid 1 (launchd): signal 9\n";
            groups = read(file, lines);
            String[] events = {"GUEST 9", "HOST 9", "MEMORY", "EXIT 1", "EXCEPTION", "WATCHDOG",
                    "SYMBOL", "LIBRARY", "LOAD 8", "MAPPED", "SIGSEGV"};
            if (groups.size() != events.length) throw new AssertionError(groups.size());
            for (int i = 0; i < events.length; i++) expect(groups.get(i), "Demo", false, events[i], 1);
            String suspended = "ikernel: jetsam: pid 42 (" + APPS + "Preferences.app/Preferences, host 98) "
                    + "shed suspended app at memory level 5 (available 42 of 99 kB, swap 32 of 50 kB)\n";
            expect(read(file, suspended).get(0), "Preferences", false, "MEMORY", 1);
            if (!read(file, suspended.replace("suspended app ", "unknown ")).isEmpty())
                throw new AssertionError("invalid memory event");
            String shared = AppCrashes.anonymous(groups, read(file, abort + "0x2: private text\n"));
            if (!shared.contains("app-1 LIBRARY x1") || !shared.contains("previous\napp-1 DYLD")
                    || shared.contains("private") || shared.contains("Runner") || shared.contains("Demo")
                    || shared.contains("/") || shared.contains("42")) throw new AssertionError(shared);

            String exit = "ikernel: app exit " + pid + " status ";
            groups = read(file, exit + "0x6\n" + exit + "0xf\n" + exit + "0\n" + exit + "0xffffffffffffffff\n");
            if (groups.size() != 2) throw new AssertionError("expected signal-only exits");
            expect(groups.get(0), "Demo", false, "GUEST 15", 1);
            expect(groups.get(1), "Demo", false, "SIGABRT", 1);
            String reaped = "ikernel: pid 42 (" + exe + ", host 93) ended without notice: exit status ";
            groups = read(file, reaped + "127\n" + reaped + "0\n" + reaped + "256\n"
                    + reaped + "2 untrusted text\n" + reaped + "134\n");
            if (groups.size() != 2) throw new AssertionError("reaped exit");
            expect(groups.get(0), "Demo", false, "EXIT 134", 1);
            expect(groups.get(1), "Demo", false, "EXIT 127", 1);
            String spoof = abort.replace(exe, APPS + "Other.app/Runner") + "0x1: " + exe + "\n";
            if (!read(file, spoof).isEmpty()) throw new AssertionError("matched path in payload");

            String pad = String.join("", Collections.nCopies(AppCrashes.LIMIT - ext.length(), "x"));
            if (!read(file, app + "msg:" + ext + pad).isEmpty()) throw new AssertionError("partial first line");
            expect(read(file, app + ext + pad).get(0), "Test", true, "SIGTRAP", 1);
            StringBuilder many = new StringBuilder();
            for (int i = 0; i <= AppCrashes.GROUPS; i++)
                many.append(report(APPS + "App" + i + ".app/App" + i, 11));
            groups = read(file, many.toString());
            if (groups.size() != AppCrashes.GROUPS) throw new AssertionError();
            expect(groups.get(0), "App" + AppCrashes.GROUPS, false, "SIGSEGV", 1);
            if (!read(file, "").isEmpty()) throw new AssertionError("empty log");
        } finally {
            Files.deleteIfExists(file);
        }
        if (!AppCrashes.read(file.toFile()).isEmpty()) throw new AssertionError("missing log");
        System.out.println("AppCrashes OK");
    }
}
