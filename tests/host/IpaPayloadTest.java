// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.io.RandomAccessFile;
import java.io.InputStream;

public final class IpaPayloadTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    static void write(File f, byte[] data) throws IOException {
        Files.createDirectories(f.getParentFile().toPath());
        Files.write(f.toPath(), data);
    }

    static void write(File f, String data) throws IOException {
        write(f, data.getBytes(StandardCharsets.UTF_8));
    }

    static File app(File staging, String name) throws IOException {
        File app = new File(staging, "Payload/" + name);
        check(app.mkdirs());
        return app;
    }

    static String xml(String bundle, String exe) {
        StringBuilder s = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                + "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n<dict>\n");
        if (bundle != null) s.append("\t<key>CFBundleIdentifier</key>\n\t<string>").append(bundle).append("</string>\n");
        if (exe != null) s.append("\t<key>CFBundleExecutable</key>\n\t<string>").append(exe).append("</string>\n");
        return s.append("\t<key>CFBundleShortVersionString</key>\n\t<string>1.0</string>\n"
                + "\t<key>UISupportedInterfaceOrientations</key>\n\t<array>\n\t\t<string>UIInterfaceOrientationPortrait</string>\n"
                + "\t</array>\n\t<key>LSRequiresIPhoneOS</key>\n\t<true/>\n</dict>\n</plist>\n").toString();
    }

    /** The same dictionary in bplist00, so the parser that takes both is exercised in both. */
    static byte[] binary(String bundle, String exe) {
        java.io.ByteArrayOutputStream objects = new java.io.ByteArrayOutputStream();
        java.util.List<Integer> offsets = new java.util.ArrayList<>();
        // 0: the top-level dictionary of four pairs, its keys and values after it.
        int keys = 1, values = 5;
        offsets.add(objects.size());
        objects.write(0xd4);
        for (int i = 0; i < 4; i++) objects.write(keys + i);
        for (int i = 0; i < 4; i++) objects.write(values + i);
        String[] key = {"CFBundleIdentifier", "CFBundleExecutable", "CFBundleVersion", "LSRequiresIPhoneOS"};
        for (String k : key) {
            offsets.add(objects.size());
            ascii(objects, k);
        }
        offsets.add(objects.size());
        ascii(objects, bundle);
        offsets.add(objects.size());
        ascii(objects, exe);
        offsets.add(objects.size());
        ascii(objects, "1.0");
        offsets.add(objects.size());
        objects.write(0x09);  // true
        byte[] body = objects.toByteArray();
        int table = 8 + body.length;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(new byte[]{'b', 'p', 'l', 'i', 's', 't', '0', '0'}, 0, 8);
        out.write(body, 0, body.length);
        for (int offset : offsets) out.write(offset + 8);  // one byte each: absolute, past the header
        for (int i = 0; i < 6; i++) out.write(0);      // unused
        out.write(1);                                  // offsetIntSize = 1
        out.write(1);                                  // objectRefSize = 1
        out.write(new byte[]{0, 0, 0, 0, 0, 0, 0, (byte) offsets.size()}, 0, 8);
        out.write(new byte[]{0, 0, 0, 0, 0, 0, 0, 0}, 0, 8);  // top object 0
        out.write(new byte[]{0, 0, 0, 0, (byte) (table >> 24), (byte) (table >> 16), (byte) (table >> 8), (byte) table},
                0, 8);  // offset table starts here, big-endian like every other trailer field
        return out.toByteArray();
    }

    /** An ASCII string: a short one in the marker, a long one behind an inline integer count. */
    static void ascii(java.io.ByteArrayOutputStream out, String s) {
        byte[] data = s.getBytes(StandardCharsets.US_ASCII);
        if (data.length < 15) {
            out.write(0x50 | data.length);
        } else {
            out.write(0x5f);
            out.write(0x10);  // a one-byte integer
            out.write(data.length);
        }
        out.write(data, 0, data.length);
    }

    static java.util.List<IpaPayload.CdEntries.CdEntry> directory(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            java.util.List<IpaPayload.CdEntries.CdEntry> entries = new java.util.ArrayList<>();
            for (IpaPayload.CdEntries.CdEntry e; (e = cd.next()) != null;) entries.add(e);
            return entries;
        }
    }

    public static void main(String[] args) throws Exception {
        File home = Files.createTempDirectory("ipa-payload-test").toFile();
        try {
            // Both property list formats name the same app: nothing to report.
            for (boolean binary : new boolean[]{false, true}) {
                File staging = new File(home, binary ? "binary" : "xml");
                File app = app(staging, "Reader.app");
                write(new File(app, "Info.plist"), binary
                        ? IpaPayloadTest.binary("com.example.reader", "Reader")
                        : xml("com.example.reader", "Reader").getBytes(StandardCharsets.UTF_8));
                write(new File(app, "Reader"), "Mach-O");
                check(IpaPayload.check(staging) == null);
                check(IpaPayload.extensionWarning(staging).isEmpty());
                File widget = new File(app, "PlugIns/Widget.appex");
                write(new File(widget, "Info.plist"), xml("com.example.reader.widget", "Widget"));
                check("extension_incomplete".equals(IpaPayload.extensionWarning(staging)));
                check(IpaPayload.check(staging) == null);
            }

            // An archive that ended early: Payload/Reader.app is there, its Info.plist is not.
            File truncated = new File(home, "truncated");
            File app = app(truncated, "Reader.app");
            write(new File(app, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(truncated)));

            // A stream cut inside Info.plist: the file exists, its bytes are not a property list.
            File cut = new File(home, "cut");
            app = app(cut, "Reader.app");
            write(new File(app, "Info.plist"), xml("com.example.reader", "Reader").substring(0, 220));
            write(new File(app, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(cut)));

            // An empty file, and one that is a property list but not a dictionary.
            File empty = new File(home, "empty");
            app = app(empty, "Reader.app");
            write(new File(app, "Info.plist"), "");
            write(new File(app, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(empty)));
            File array = new File(home, "array");
            app = app(array, "Reader.app");
            write(new File(app, "Info.plist"), "<?xml version=\"1.0\"?>\n<plist version=\"1.0\"><array/></plist>\n");
            write(new File(app, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(array)));

            // Neither name, then an executable name that is a path, then an executable not in the bundle.
            for (String[] names : new String[][]{{null, "Reader"}, {"com.example.reader", null},
                    {"com.example.reader", "../Reader"}, {"com.example.reader", "bin/Reader"}}) {
                File bad = new File(home, "names-" + (names[0] == null ? "bundle" : names[1]));
                File dir = app(bad, "Reader.app");
                write(new File(dir, "Info.plist"), xml(names[0], names[1]));
                write(new File(dir, "Reader"), "Mach-O");
                check(IpaPayload.NO_NAMES.equals(IpaPayload.check(bad)));
            }
            File missing = new File(home, "missing");
            app = app(missing, "Reader.app");
            write(new File(app, "Info.plist"), xml("com.example.reader", "Reader"));
            check(IpaPayload.NO_EXECUTABLE.equals(IpaPayload.check(missing)));
            File emptyExe = new File(home, "empty-exe");
            app = app(emptyExe, "Reader.app");
            write(new File(app, "Info.plist"), xml("com.example.reader", "Reader"));
            write(new File(app, "Reader"), "");
            check(IpaPayload.NO_EXECUTABLE.equals(IpaPayload.check(emptyExe)));

            // Payload/ with no app, with two, and with only the AppleDouble of one.
            File none = new File(home, "none");
            check(new File(none, "Payload").mkdirs());
            write(new File(none, "Payload/readme.txt"), "no app here");
            check(IpaPayload.ONE_APP.equals(IpaPayload.check(none)));
            File two = new File(home, "two");
            for (String name : new String[]{"One.app", "Two.app"}) {
                File dir = app(two, name);
                write(new File(dir, "Info.plist"), xml("com.example." + name, name.substring(0, name.length() - 4)));
                write(new File(dir, name.substring(0, name.length() - 4)), "Mach-O");
            }
            check(IpaPayload.ONE_APP.equals(IpaPayload.check(two)));
            // macOS leaves ._Name beside Name when it zips: the installer drops those before it
            // publishes, so the daemon counts the one app. What it keeps, the check refuses.
            check(IpaPayload.sidecar("Payload/._Reader.app"));
            check(IpaPayload.sidecar("Payload/Reader.app/._CodeSignature"));
            check(IpaPayload.sidecar("Payload/._Reader.app/"));
            check(!IpaPayload.sidecar("Payload/Reader.app"));
            check(!IpaPayload.sidecar("Payload/Reader.app/Reader"));
            check(!IpaPayload.sidecar("Payload/Reader.app/Reader.app"));
            // A .app that is a file, not a directory.
            File file = new File(home, "file-app");
            write(new File(file, "Payload/Reader.app"), "not a directory");
            check(IpaPayload.ONE_APP.equals(IpaPayload.check(file)));

            // An XML dictionary that parses but is not a property list: a key with no value
            // before the next one, a value with no key, and a key left at the end.
            for (String body : new String[]{
                    "<key>CFBundleIdentifier</key><key>CFBundleExecutable</key><string>Reader</string>",
                    "<string>Reader</string><key>CFBundleIdentifier</key><string>com.example.reader</string>",
                    "<key>CFBundleIdentifier</key><string>com.example.reader</string><key>CFBundleExecutable</key>"}) {
                File malformed = new File(home, "malformed-" + Math.abs(body.hashCode()));
                File dir = app(malformed, "Reader.app");
                write(new File(dir, "Info.plist"), "<?xml version=\"1.0\"?>\n<plist version=\"1.0\"><dict>"
                        + body + "</dict></plist>\n");
                write(new File(dir, "Reader"), "Mach-O");
                check(IpaPayload.BAD_INFO.equals(IpaPayload.check(malformed)));
            }

            // The offset table of a binary property list stops before the trailer, so a count
            // larger than the table holds, or a reference past the last object, is not readable.
            File shortTable = new File(home, "short-table");
            File dir = app(shortTable, "Reader.app");
            byte[] counted = binary("com.example.reader", "Reader");
            counted[counted.length - 32 + 15]++;  // one more object than the table has offsets for
            write(new File(dir, "Info.plist"), counted);
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(shortTable)));
            File badRef = new File(home, "bad-ref");
            dir = app(badRef, "Reader.app");
            byte[] referenced = binary("com.example.reader", "Reader");
            referenced[8 + 1] = (byte) 200;  // the first key of the dictionary points at no object
            write(new File(dir, "Info.plist"), referenced);
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(badRef)));
            // A reference that names an existing object whose offset is past the object region:
            // the last offset belongs to LSRequiresIPhoneOS, whose value nothing here wants, but
            // an offset that points nowhere is not the same as a value that is not a string.
            File badOffset = new File(home, "bad-offset");
            dir = app(badOffset, "Reader.app");
            byte[] offset = binary("com.example.reader", "Reader");
            offset[offset.length - 32 - 9 + 8] = (byte) 0xff;  // the ninth of nine one-byte offsets
            write(new File(dir, "Info.plist"), offset);
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(badOffset)));

            // No Payload/ at all is the caller's own failure, not this check's.
            File bare = new File(home, "bare");
            check(bare.mkdirs());
            check(IpaPayload.ONE_APP.equals(IpaPayload.check(bare)));

            // Central-directory UNIX S_IFLNK discovery and ZIP64/error fallback.
            File symlinkZip = new File(home, "symlinks.ipa");
            write(symlinkZip, zipWithEntries(new Object[][]{
                    {"Payload/Reader.app/Reader", 3, 0100755, "Mach-O"},
                    {"Payload/Reader.app/Frameworks/", 3, 0040755, ""},
                    {"Payload/Reader.app/dos-mode", 0, 0120777, "ignored"},
                    {"Payload/Reader.app/Frameworks/Bar.framework/Bar", 3, 0120777, "Versions/Current/Bar"},
                    {"./Payload/Reader.app/Frameworks/Bar.framework/Versions/Current", 3, 0120777, "A"},
            }, false));
            java.util.List<IpaPayload.CdEntries.CdEntry> symlinks = directory(symlinkZip);
            Set<String> symlinkNames = new java.util.HashSet<>();
            for (IpaPayload.CdEntries.CdEntry e : symlinks) if (e.symlink) symlinkNames.add(e.getName());
            check(symlinkNames.size() == 2);
            check(symlinkNames.contains("Payload/Reader.app/Frameworks/Bar.framework/Bar"));
            check(symlinkNames.contains("./Payload/Reader.app/Frameworks/Bar.framework/Versions/Current"));
            check(!symlinkNames.contains("Payload/Reader.app/dos-mode"));
            check(!symlinks.get(2).symlink);
            check(symlinks.get(3).symlink);
            check(symlinks.get(4).symlink);

            checkDirectoryOrder(home);
            checkDirectoryWindows(home);
            checkClassicLimit(home);

            // Mixed-type duplicate ZIP names track each occurrence in stream order.
            File dupZip = new File(home, "mixed-dups.ipa");
            write(dupZip, zipWithEntries(new Object[][]{
                    {"Payload/Reader.app/item", 3, 0120777, "Target"},
                    {"Payload/Reader.app/item", 3, 0100644, "regular-bytes"},
                    {"Payload/Reader.app/item2", 3, 0100644, "regular-first"},
                    {"Payload/Reader.app/item2", 3, 0120777, "Target"},
            }, false));
            java.util.List<IpaPayload.CdEntries.CdEntry> dupLinks = directory(dupZip);
            check(dupLinks.get(0).symlink);
            check(!dupLinks.get(1).symlink);
            check(!dupLinks.get(2).symlink);
            check(dupLinks.get(3).symlink);

            File zip64 = new File(home, "zip64.ipa");
            write(zip64, zipWithEntries(new Object[][]{
                    {"Payload/Reader.app/Link", 3, 0120777, "Target"},
            }, true));
            java.util.List<IpaPayload.CdEntries.CdEntry> z64Links = directory(zip64);
            check(z64Links.size() == 1 && z64Links.get(0).symlink);

            File brokenZip = new File(home, "broken.ipa");
            write(brokenZip, "not a zip");
            for (File bad : new File[]{brokenZip, new File(home, "does-not-exist.ipa")}) {
                try { directory(bad); throw new AssertionError(); }
                catch (IOException expected) { }
            }

            // Symlink target containment within the owning .app bundle (not sibling Payload/ paths).
            File payloadRoot = new File(home, "links/Payload");
            File fwLink = new File(payloadRoot, "Reader.app/Frameworks/Bar.framework/Bar");
            File curLink = new File(payloadRoot, "Reader.app/Frameworks/Bar.framework/Versions/Current");
            File extLink = new File(payloadRoot, "Reader.app/PlugIns/Ext.appex/Frameworks");
            File appChildLink = new File(payloadRoot, "Reader.app/Link");
            File subLink = new File(payloadRoot, "Reader.app/Sub/Link");
            check(IpaPayload.symlinkTargetSafe(payloadRoot, fwLink, "Versions/Current/Bar"));
            check(IpaPayload.symlinkTargetSafe(payloadRoot, curLink, "A"));
            check(IpaPayload.symlinkTargetSafe(payloadRoot, extLink, "../../Frameworks"));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, fwLink, null));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, fwLink, ""));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, fwLink, "a\0b"));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, fwLink, "/etc/passwd"));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, fwLink, "../../../../outside"));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, appChildLink, "../Other.app/X"));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, appChildLink, "../readme.txt"));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, appChildLink, "."));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, subLink, ".."));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, appChildLink, ".."));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, new File(payloadRoot, "top"), "."));
            check(!IpaPayload.symlinkTargetSafe(payloadRoot, new File(home, "outside/Link"), "Target"));

            // Extraction + container relocation: relative framework symlinks survive moving the .app.
            File relocZip = new File(home, "reloc.ipa");
            byte[] relocBytes = zipWithEntries(new Object[][]{
                    {"Payload/Reader.app/Frameworks/Bar.framework/Versions/A/Bar", 3, 0100755, "framework-bin"},
                    {"Payload/Reader.app/Frameworks/Bar.framework/Versions/Current", 19, 0120777, "A"},
                    {"Payload/Reader.app/Frameworks/Bar.framework/Bar", 3, 0120777, "Versions/Current/Bar"},
                    {"Payload/Reader.app/SiblingEscape", 3, 0120777, "../Other.app/Secret"},
            }, false);
            write(relocZip, relocBytes);
            File staging = new File(home, "reloc-staging");
            File relocPayload = new File(staging, "Payload");
            check(relocPayload.mkdirs());
            Map<File, String> pending = new LinkedHashMap<>();
            IpaSpace space = new IpaSpace(() -> 1L << 30);
            try (RandomAccessFile tmp = new RandomAccessFile(new File(home, "scratch"), "rw")) {
                byte[] framed = java.util.Arrays.copyOf(relocBytes, relocBytes.length + 16);
                IpaSpace.copyArchive(new ByteArrayInputStream(framed), tmp, relocBytes.length, space, bytes -> check(bytes <= relocBytes.length));
                check(tmp.length() == relocBytes.length);
                tmp.setLength(0);
                IpaSpace.copyArchive(new ByteArrayInputStream(relocBytes), tmp, -1, space, bytes -> check(bytes > 0));
                IpaPayload.CdEntries cd = new IpaPayload.CdEntries(tmp.getChannel());
                for (IpaPayload.CdEntries.CdEntry ze; (ze = cd.next()) != null;) {
                    File dst = new File(staging, ze.getName());
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try (InputStream zin = cd.open(ze)) {
                        byte[] b = new byte[256];
                        for (int n; (n = zin.read(b)) > 0; ) bytes.write(b, 0, n);
                    }
                    if (ze.symlink) {
                        String target = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                        if (IpaPayload.symlinkTargetSafe(relocPayload, dst, target)) pending.put(dst, target);
                    } else if (!ze.isDirectory()) write(dst, bytes.toByteArray());
                }
                try {
                    IpaSpace.copyArchive(new ByteArrayInputStream(relocBytes), tmp, framed.length, space, bytes -> check(bytes < framed.length));
                    throw new AssertionError("accepted a short slice");
                } catch (java.io.EOFException expected) { }
            }
            for (Map.Entry<File, String> pe : pending.entrySet()) {
                Path lp = pe.getKey().toPath();
                Files.createDirectories(lp.getParent());
                Files.createSymbolicLink(lp, lp.getFileSystem().getPath(pe.getValue()));
            }
            check(!Files.exists(new File(relocPayload, "Reader.app/SiblingEscape").toPath(),
                    LinkOption.NOFOLLOW_LINKS));
            File container = new File(home, "container");
            check(container.mkdirs());
            File movedApp = new File(container, "Reader.app");
            Files.move(new File(relocPayload, "Reader.app").toPath(), movedApp.toPath());
            byte[] resolved = Files.readAllBytes(new File(movedApp, "Frameworks/Bar.framework/Bar").toPath());
            check("framework-bin".equals(new String(resolved, StandardCharsets.UTF_8)));

            System.out.println("IpaPayloadTest passed: XML and binary Info.plist, truncation, missing app and executable, symlinks");
        } finally {
            delete(home);
        }
    }

    static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File child : children) delete(child);
        f.delete();
    }

    private static void checkDirectoryOrder(File home) throws IOException {
        String path = "Payload/Reader.app/same";
        byte[] zip = zipWithEntries(new Object[][]{
                {path, 3, 0100644, "ABC"}, {path, 3, 0120777, "DEF"}}, false);
        int record = 46 + path.length(), first = zip.length - 22 - 2 * record;
        for (int i = 0; i < record; ++i) {
            byte b = zip[first+i];
            zip[first+i] = zip[first+record+i];
            zip[first+record+i] = b;
        }
        File file = new File(home, "reversed.ipa");
        write(file, zip);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            IpaPayload.CdEntries.CdEntry one = cd.next(), two = cd.next();
            check(cd.payloadBytes == 6 && cd.next() == null && !one.symlink && two.symlink);
            try (InputStream a = cd.open(one); InputStream b = cd.open(two)) {
                check(a.read() == 'A' && b.read() == 'D');
                check(a.read() == 'B' && b.read() == 'E');
                check(a.read() == 'C' && b.read() == 'F');
                check(a.read() == -1 && b.read() == -1);
            }
        }
        // Do not write the excess, even when a declared length is too small.
        zip[first+record+24] = 2;
        write(file, zip);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            try (InputStream in = cd.open(cd.next())) {
                try { in.read(new byte[8]); throw new AssertionError("oversized entry"); }
                catch (IOException e) { check(e.getMessage().contains("declared size")); }
            }
        }
    }

    // Classic ZIPs can have exactly 65535 entries and no ZIP64 locator.
    private static void checkClassicLimit(File home) throws IOException {
        File file = new File(home, "classic.ipa");
        byte[] single = zipWithEntries(new Object[][]{{"x", 3, 0100644, ""}}, false);
        try (RandomAccessFile input = new RandomAccessFile(file, "rw")) {
            // One-byte names, no extras or comments, empty stored entries.
            int n = 65535, header = 31, record = 47;
            check(single.length == header + record + 22);
            byte[] entry = java.util.Arrays.copyOfRange(single, header, header + record);
            java.nio.ByteBuffer values = java.nio.ByteBuffer.wrap(entry).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < n; i++) input.write(single, 0, header);
            for (int i = 0; i < n; i++) {
                values.putInt(42, i * header);
                input.write(entry);
            }
            byte[] end = java.util.Arrays.copyOfRange(single, header + record, single.length);
            java.nio.ByteBuffer.wrap(end).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(8, -1).putInt(12, n * record).putInt(16, n * header);
            input.write(end);
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            for (int i = 0; i < n; i++) check(cd.next().localOffset == i * header);
            check(cd.next() == null);
        }
    }

    private static void checkDirectoryWindows(File home) throws IOException {
        File file = new File(home, "windows.ipa");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                new java.io.BufferedOutputStream(new java.io.FileOutputStream(file)))) {
            for (int i = 0; i < 4096; i++) {
                zip.putNextEntry(new java.util.zip.ZipEntry("Payload/Reader.app/data/" + i));
                zip.write(i);
                zip.closeEntry();
            }
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            check(cd.payloadBytes == 4096);
            for (int i = 0; i < 4096; i++) {
                IpaPayload.CdEntries.CdEntry e = cd.next();
                check(e.getName().equals("Payload/Reader.app/data/" + i));
                try (InputStream in = cd.open(e)) {
                    check(in.read() == (i & 255) && in.read() == -1);
                }
            }
            check(cd.next() == null);
        }
    }

    /** Builds a stored ZIP (or ZIP64 EOCD) central directory with configurable creator OS and mode. */
    static byte[] zipWithEntries(Object[][] entries, boolean zip64) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream cd = new ByteArrayOutputStream();
        for (Object[] spec : entries) {
            String name = (String) spec[0];
            int os = (Integer) spec[1];
            int mode = (Integer) spec[2];
            byte[] data = ((String) spec[3]).getBytes(StandardCharsets.UTF_8);
            byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            CRC32 crc = new CRC32();
            crc.update(data);
            long crcVal = crc.getValue();
            int localOffset = out.size();

            // Local file header (30 bytes) + name + data
            put32(out, 0x04034b50L);
            put16(out, 20);
            put16(out, 0x0800);
            put16(out, 0);
            put16(out, 0);
            put16(out, 0);
            put32(out, crcVal);
            put32(out, data.length);
            put32(out, data.length);
            put16(out, nameBytes.length);
            put16(out, 0);
            out.write(nameBytes);
            out.write(data);

            // Central directory header (46 bytes) + name
            put32(cd, 0x02014b50L);
            put16(cd, (os << 8) | 20);
            put16(cd, 20);
            put16(cd, 0x0800);
            put16(cd, 0);
            put16(cd, 0);
            put16(cd, 0);
            put32(cd, crcVal);
            put32(cd, data.length);
            put32(cd, data.length);
            put16(cd, nameBytes.length);
            put16(cd, 0);
            put16(cd, 0);
            put16(cd, 0);
            put16(cd, 0);
            put32(cd, ((long) mode) << 16);
            put32(cd, localOffset);
            cd.write(nameBytes);
        }

        int cdOffset = out.size();
        byte[] cdBytes = cd.toByteArray();
        out.write(cdBytes);

        if (zip64) {
            int z64Offset = out.size();
            put32(out, 0x06064b50L);
            put64(out, 44);
            put16(out, 45);
            put16(out, 45);
            put32(out, 0);
            put32(out, 0);
            put64(out, entries.length);
            put64(out, entries.length);
            put64(out, cdBytes.length);
            put64(out, cdOffset);

            put32(out, 0x07064b50L);
            put32(out, 0);
            put64(out, z64Offset);
            put32(out, 1);
        }

        put32(out, 0x06054b50L);
        put16(out, 0);
        put16(out, 0);
        put16(out, zip64 ? 0xffff : entries.length);
        put16(out, zip64 ? 0xffff : entries.length);
        put32(out, zip64 ? 0xffffffffL : cdBytes.length);
        put32(out, zip64 ? 0xffffffffL : cdOffset);
        put16(out, 0);
        return out.toByteArray();
    }

    private static void put16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >>> 8) & 0xff);
    }

    private static void put32(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 4; i++) out.write((int) ((v >>> (i * 8)) & 0xff));
    }

    private static void put64(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) out.write((int) ((v >>> (i * 8)) & 0xff));
    }
}
