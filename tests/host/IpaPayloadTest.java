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
            if (args.length == 1 && args[0].equals("--decoder")) {
                // Also run the shared-inflater cases on Android's own libcore.
                // No JNI, app installation, symlink or guest image required.
                checkDecoderReuse(home);
                checkConcurrentAssets(home);
                checkDirectoryBoundaries(home);
                checkDirectoryRuns(home);
                System.out.println("IPA concurrent asset and directory boundary checks passed");
                System.out.println("IPA decoder reuse and CRC checks passed");
                return;
            }
            // Both property list formats name the same app: nothing to report.
            for (boolean binary : new boolean[]{false, true}) {
                File staging = new File(home, binary ? "binary" : "xml");
                File app = app(staging, "Reader.app");
                write(new File(app, "Info.plist"), binary
                        ? IpaPayloadTest.binary("com.example.reader", "Reader")
                        : xml("com.example.reader", "Reader").getBytes(StandardCharsets.UTF_8));
                check("Reader".equals(IpaPayload.plistString(new File(app, "Info.plist").toPath(),
                        "CFBundleExecutable")));
                check(IpaPayload.plistString(new File(app, "Info.plist").toPath(), "ProductBuildVersion") == null);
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

            // Valid UTF-16BE bplist00 Info.plist passes check().
            File utf16Ok = new File(home, "utf16-ok");
            dir = app(utf16Ok, "Reader.app");
            write(new File(dir, "Info.plist"), binaryUtf16("com.example.reader", "Reader"));
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.check(utf16Ok) == null);

            // UTF-16BE string length 0x4000_0000_0000_0001 overflows length * 2 to +2 if unchecked.
            File utf16Overflow = new File(home, "utf16-overflow");
            dir = app(utf16Overflow, "Reader.app");
            write(new File(dir, "Info.plist"), binaryUtf16Overflow());
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(utf16Overflow)));

            // Dictionary key/value refs spilling past the offset table start (into offsets <= trailer).
            File dictSpill = new File(home, "dict-spill");
            dir = app(dictSpill, "Reader.app");
            write(new File(dir, "Info.plist"), binaryDictSpill());
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(dictSpill)));

            // CFBundleExecutable containing NUL must be rejected as NO_NAMES.
            File nulExe = new File(home, "nul-exe");
            dir = app(nulExe, "Reader.app");
            write(new File(dir, "Info.plist"), binary("com.example.reader", "Read\0er"));
            write(new File(dir, "Reader"), "Mach-O");
            check(IpaPayload.NO_NAMES.equals(IpaPayload.check(nulExe)));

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
            checkDecoderReuse(home);
            checkConcurrentAssets(home);
            checkDirectoryWindows(home);
            checkDirectoryRuns(home);
            checkDirectoryBoundaries(home);
            checkProviderSlices(home);
            checkExtraction(home);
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

            // check() must not follow symlinks for Payload/, the .app bundle, Info.plist, or the executable.
            File external = new File(home, "external");
            File externalApp = new File(external, "Reader.app");
            check(externalApp.mkdirs());
            File externalPlist = new File(externalApp, "Info.plist");
            File externalExe = new File(externalApp, "Reader");
            write(externalPlist, xml("com.example.reader", "Reader"));
            write(externalExe, "Mach-O");

            File symPayload = new File(home, "sym-payload");
            check(symPayload.mkdirs());
            Files.createSymbolicLink(new File(symPayload, "Payload").toPath(), external.toPath());
            check(IpaPayload.ONE_APP.equals(IpaPayload.check(symPayload)));

            File symApp = new File(home, "sym-app");
            check(new File(symApp, "Payload").mkdirs());
            Files.createSymbolicLink(new File(symApp, "Payload/Reader.app").toPath(), externalApp.toPath());
            check(IpaPayload.ONE_APP.equals(IpaPayload.check(symApp)));

            File symPlist = new File(home, "sym-plist");
            File symPlistApp = app(symPlist, "Reader.app");
            Files.createSymbolicLink(new File(symPlistApp, "Info.plist").toPath(), externalPlist.toPath());
            write(new File(symPlistApp, "Reader"), "Mach-O");
            check(IpaPayload.BAD_INFO.equals(IpaPayload.check(symPlist)));

            File symExe = new File(home, "sym-exe");
            File symExeApp = app(symExe, "Reader.app");
            write(new File(symExeApp, "Info.plist"), xml("com.example.reader", "Reader"));
            Files.createSymbolicLink(new File(symExeApp, "Reader").toPath(), externalExe.toPath());
            check(IpaPayload.NO_EXECUTABLE.equals(IpaPayload.check(symExe)));

            check(IpaPayload.check(null).equals(IpaPayload.ONE_APP));
            check(IpaPayload.readBounded(externalPlist.toPath(), 16) == null);
            check(IpaPayload.readBounded(externalExe.toPath(), 6).length == 6);
            check(IpaPayload.readBounded(new File(symExeApp, "Reader").toPath(), 1024) == null);

            // Standard predefined XML entities still decode; an entity expansion bomb is refused or ignored.
            File ampAppStaging = new File(home, "amp-xml");
            File ampApp = app(ampAppStaging, "Reader.app");
            write(new File(ampApp, "Info.plist"), xml("com.example.a&amp;b", "Reader"));
            write(new File(ampApp, "Reader"), "Mach-O");
            check(IpaPayload.check(ampAppStaging) == null);

            File bombStaging = new File(home, "bomb-xml");
            File bombApp = app(bombStaging, "Reader.app");
            write(new File(bombApp, "Info.plist"),
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist [\n"
                    + "<!ENTITY a \"aaaaaaaaaa\">\n"
                    + "<!ENTITY b \"&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;\">\n"
                    + "<!ENTITY c \"&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;\">\n"
                    + "<!ENTITY d \"&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;\">\n"
                    + "<!ENTITY e \"&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;\">\n"
                    + "<!ENTITY f \"&e;&e;&e;&e;&e;&e;&e;&e;&e;&e;\">\n"
                    + "]>\n"
                    + "<plist version=\"1.0\"><dict>"
                    + "<key>CFBundleIdentifier</key><string>&f;</string>"
                    + "<key>CFBundleExecutable</key><string>Reader</string>"
                    + "</dict></plist>\n");
            write(new File(bombApp, "Reader"), "Mach-O");
            String bombResult = IpaPayload.check(bombStaging);
            check(IpaPayload.BAD_INFO.equals(bombResult) || IpaPayload.NO_NAMES.equals(bombResult));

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

    private static void checkExtraction(File home) throws IOException {
        File part = new File(home, "assets.part");
        check(part.mkdir());
        InstallJobs jobs = new InstallJobs(home);
        InstallJobs.Job job = new InstallJobs.Job(InstallJobs.newId(), "assets.ipa");
        File zip = new File(home, "assets.ipa");
        String resources = "Payload/Studio.app/Resources/";
        write(zip, zipWithEntries(new Object[][]{
                {resources + "Audio/One.caf", 3, 0100644, "one"},
                {"./" + resources + "Audio/Two.caf", 3, 0100644, "two"},
                {resources + "Audio/._Two.caf", 3, 0100644, "sidecar"},
                {resources + "Audio/Selected.caf", 3, 0120777, "Two.caf"},
                {resources + "Art/", 3, 0040755, ""},
                {resources + "Art/Cover.png", 3, 0100644, "cover"},
                {resources + "Audio/Three.caf", 3, 0100644, "three"},
                {resources + "Audio/One.caf", 3, 0100644, "updated"},
        }, true));
        try (RandomAccessFile input = new RandomAccessFile(zip, "r")) {
            IpaPayload.CdEntries entries = new IpaPayload.CdEntries(input.getChannel());
            check(IpaExtraction.extract(part, jobs, job, entries, new IpaSpace(() -> Long.MAX_VALUE),
                    () -> 0L, (file, target) -> Files.createSymbolicLink(file.toPath(), new File(target).toPath())) == 0);
        }
        check(job.bytes == 3 + 3 + 5 + 5 + 7);
        Path dir = new File(part, resources).toPath();
        check(new String(Files.readAllBytes(dir.resolve("Audio/One.caf")), StandardCharsets.UTF_8).equals("updated"));
        check(Files.isSameFile(dir.resolve("Audio/Selected.caf"), dir.resolve("Audio/Two.caf")));
        check(!Files.exists(dir.resolve("Audio/._Two.caf")));
        check(Files.size(dir.resolve("Audio/Three.caf")) == 5 && Files.size(dir.resolve("Art/Cover.png")) == 5);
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

    private static void checkProviderSlices(File home) throws IOException {
        byte[] block = new byte[135791];
        new java.util.Random(17).nextBytes(block);
        ByteArrayOutputStream large = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(large)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("Payload/Reader.app/db"));
            zip.write(block);
            zip.closeEntry();
        }
        byte[] small = zipWithEntries(new Object[][]{
                {"Payload/Reader.app/Link", 19, 0120777, "Frameworks/Reader"}}, true);
        // Two independent provider documents on one descriptor. A large base
        // catches 32-bit truncation without allocating a 4 GiB data buffer.
        long start = (1L << 32) + 17;
        try (RandomAccessFile tmp = new RandomAccessFile(new File(home, "sparse"), "rw")) {
            tmp.seek(start);
            tmp.write(large.toByteArray());
            tmp.write(small);
            tmp.seek(13);
            IpaPayload.CdEntries first = new IpaPayload.CdEntries(tmp.getChannel(), start, large.size());
            IpaPayload.CdEntries second = new IpaPayload.CdEntries(tmp.getChannel(), start + large.size(), small.length);
            check(first.payloadBytes == block.length);
            IpaPayload.CdEntries.CdEntry link = second.next();
            check(link.symlink && second.next() == null);
            try (InputStream in = second.open(link)) {
                for (byte b : "Frameworks/Reader".getBytes(StandardCharsets.UTF_8)) check(in.read() == b);
                check(in.read() == -1);
            }
            try (InputStream in = first.open(first.next())) {
                byte[] out = new byte[block.length];
                for (int pos = 0; pos < out.length;) {
                    int n = in.read(out, pos, Math.min(4017, out.length - pos));
                    check(n > 0);
                    pos += n;
                }
                check(in.read() == -1 && java.util.Arrays.equals(out, block));
            }
            check(first.next() == null && tmp.getFilePointer() == 13);
            for (long[] bounds : new long[][]{{-1, 7}, {0, -2}, {start, -1}, {start, Long.MAX_VALUE},
                    {Long.MAX_VALUE, 1}, {start + 1, large.size() - 1}, {start, large.size() - 1}}) {
                try {
                    new IpaPayload.CdEntries(tmp.getChannel(), bounds[0], bounds[1]);
                    throw new AssertionError("accepted invalid slice " + java.util.Arrays.toString(bounds));
                } catch (IOException expected) { }
            }
            check(tmp.getFilePointer() == 13);
            tmp.setLength(0);
            IpaSpace space = new IpaSpace(() -> 1L << 30);
            InputStream intermittent = new ByteArrayInputStream(small) {
                boolean waiting;
                @Override public int read(byte[] b, int off, int len) {
                    waiting = !waiting;
                    return waiting ? 0 : super.read(b, off, Math.min(32, len));
                }
            };
            IpaSpace.copyArchive(intermittent, tmp, small.length, space, total -> check(total > 0));
            check(tmp.length() == small.length);
            check(new IpaPayload.CdEntries(tmp.getChannel()).next().symlink);
            InputStream stalled = new ByteArrayInputStream(small) {
                @Override public int read(byte[] b, int off, int len) { return 0; }
            };
            try {
                IpaSpace.copyArchive(stalled, tmp, -1, space, total -> check(false));
                throw new AssertionError("stalled provider was accepted");
            } catch (IOException expected) { check(tmp.length() == small.length); }
        }
    }

    private static void checkDecoderReuse(File home) throws IOException {
        File file = new File(home, "compressed.ipa");
        byte[] large = new byte[200001];
        new java.util.Random(19).nextBytes(large);
        byte[][] data = {large, new byte[0], {42}, new byte[250000], large};
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            for (int n = 0; n < data.length; ++n) {
                out.putNextEntry(new java.util.zip.ZipEntry("Payload/Studio.app/track" + n));
                out.write(data[n]);
                out.closeEntry();
            }
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r");
             IpaPayload.CdEntries.Decoder decoder = new IpaPayload.CdEntries.Decoder()) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            IpaPayload.CdEntries.CdEntry e = cd.next();
            // A short read, an overlapping open or a stale close must not
            // leak into the next file. Non-pooled streams can run alongside.
            InputStream first = cd.open(e, decoder);
            check(first.read() == (large[0] & 255));
            try {
                cd.open(e, decoder).close();
                throw new AssertionError("overlapping use of decoder");
            } catch (IOException expected) { }
            first.close();
            try (InputStream next = cd.open(e, decoder); InputStream independent = cd.open(e)) {
                first.close();
                try {
                    first.read();
                    throw new AssertionError("stale stream read a later entry");
                } catch (IOException expected) { }
                try {
                    first.read(new byte[2]);
                    throw new AssertionError("stale stream read the shared buffer");
                } catch (IOException expected) { }
                try {
                    first.skip(2);
                    throw new AssertionError("stale stream skipped into the next entry");
                } catch (IOException expected) { }
                for (int i = 0; i < 37; ++i) {
                    check(next.read() == (large[i] & 255));
                    check(independent.read() == (large[i] & 255));
                }
            }
            IpaPayload.CdEntries.CdEntry bad = new IpaPayload.CdEntries.CdEntry(e.getName(), e.method,
                    e.crc ^ 1, e.size, e.compressedSize, e.localOffset, false);
            byte[] buffer = new byte[8192];
            try (InputStream in = cd.open(bad, decoder)) {
                while (in.read(buffer) >= 0) { }
                throw new AssertionError("corrupt entry passed CRC check");
            } catch (IOException expected) {
                check(expected.getMessage().contains("CRC mismatch"));
            }
            for (byte[] expected : data) {
                try (InputStream in = cd.open(e, decoder)) {
                    ByteArrayOutputStream decoded = new ByteArrayOutputStream();
                    for (int n; (n = in.read(buffer)) != -1;) decoded.write(buffer, 0, n);
                    check(java.util.Arrays.equals(decoded.toByteArray(), expected));
                }
                e = cd.next();
            }
            check(e == null);
            checkDecoderDisposal(cd, decoder, bad);
        }
    }

    private static void checkDecoderDisposal(IpaPayload.CdEntries cd, IpaPayload.CdEntries.Decoder decoder,
                                             IpaPayload.CdEntries.CdEntry entry) throws IOException {
        InputStream last = cd.open(entry, decoder);
        decoder.close();
        try (InputStream stale = last) {
            stale.read();
            throw new AssertionError("read a disposed inflater");
        } catch (IOException expected) { }
        try {
            cd.open(entry, decoder).close();
            throw new AssertionError("reopened disposed decoder");
        } catch (IOException expected) { }
    }

    private static void checkConcurrentAssets(File home) throws Exception {
        // Each local header and its data live in a different 64 KiB
        // window. Refill while other streams are open on the same archive.
        File file = new File(home, "concurrent.ipa");
        int count = 4;
        Object[][] specs = new Object[count * 2][];
        String padding = new String(new char[65536]);
        for (int i = 0; i < count; ++i) {
            specs[2*i] = new Object[]{"Payload/Studio.app/Track" + i, 3, 0100644,
                    new String(new char[8192]).replace('\0', (char) ('A' + i))};
            specs[2*i + 1] = new Object[]{"Payload/Studio.app/Pad" + i, 3, 0100644, padding};
        }
        write(file, zipWithEntries(specs, false));
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            java.util.concurrent.ExecutorService readers = java.util.concurrent.Executors.newFixedThreadPool(count);
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<Void>> jobs = new java.util.ArrayList<>();
            try {
                for (int i = 0; i < count; ++i) {
                    int expected = 'A' + i;
                    IpaPayload.CdEntries.CdEntry entry = cd.next();
                    cd.next();
                    jobs.add(readers.submit(() -> {
                        byte[] chunk = new byte[257];
                        start.await();
                        for (int j = 0; j < 16; ++j) {
                            try (InputStream in = cd.open(entry)) {
                                int total = 0;
                                for (int n; (n = in.read(chunk)) > 0; ) {
                                    for (int k = 0; k < n; k++) check(chunk[k] == expected);
                                    total += n;
                                }
                                check(total == 8192);
                            }
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (java.util.concurrent.Future<Void> job : jobs) job.get(30, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                readers.shutdownNow();
            }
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
        try (RandomAccessFile input = new RandomAccessFile(file, "r");
             IpaPayload.CdEntries.Decoder decoder = new IpaPayload.CdEntries.Decoder()) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            check(cd.payloadBytes == 4096);
            for (int i = 0; i < 4096; i++) {
                IpaPayload.CdEntries.CdEntry e = cd.next();
                check(e.getName().equals("Payload/Reader.app/data/" + i));
                try (InputStream in = cd.open(e, decoder)) {
                    check(in.read() == (i & 255) && in.read() == -1);
                }
            }
            check(cd.next() == null);
        }
    }

    // The first physical group appears backwards in the second half
    // of the directory. Both halves span multiple 64 KiB read windows.
    private static void checkDirectoryRuns(File home) throws IOException {
        int count = 3072;
        String prefix = "Payload/Reader.app/Assets/";
        Object[][] entries = new Object[count][];
        for (int i = 0; i < count; i++) {
            entries[i] = new Object[]{prefix + (10000 + i), 3, i % 97 == 0 ? 0120777 : 0100644,
                                      String.valueOf((char)('A' + i % 26))};
        }
        byte[] zip = zipWithEntries(entries, false);
        int size = 46 + prefix.length() + 5, first = zip.length - 22 - size * count;
        byte[] records = java.util.Arrays.copyOfRange(zip, first, first + size * count);
        for (int i = 0; i < count; i++) {
            int to = i < count / 2 ? count - 1 - i : i - count / 2;
            System.arraycopy(records, i * size, zip, first + to * size, size);
        }
        File file = new File(home, "runs.ipa");
        write(file, zip);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            check(cd.payloadBytes == count);
            for (int i = 0; i < count; i++) {
                IpaPayload.CdEntries.CdEntry entry = cd.next();
                check(entry.getName().equals(prefix + (10000 + i)) && entry.symlink == (i % 97 == 0));
                try (InputStream in = cd.open(entry)) {
                    check(in.read() == 'A' + i % 26 && in.read() == -1);
                }
            }
            check(cd.next() == null);
        }
    }

    private static void checkDirectoryBoundaries(File home) throws IOException {
        File file = new File(home, "boundaries.ipa");
        // Leave exactly one header in the first window. Its macOS mode is
        // needed after a refill for the UTF-8 name.
        String pad = new String(new char[65536 - 2 * 46]).replace('\0', 'x');
        String link = "Payload/Reader.app/音";
        String target = "Payload/Reader.app/data";
        String last = "Payload/Reader.app/end";
        byte[] z64 = new byte[12];
        java.nio.ByteBuffer.wrap(z64).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putShort((short)1).putShort((short)8).putLong(3);
        byte[] extra = new byte[65535];
        java.nio.ByteBuffer.wrap(extra).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putShort((short)0xcafe).putShort((short)(extra.length - 4));
        byte[] zip = zipWithEntries(new Object[][]{
                {pad, 3, 0100644, ""}, {link, 19, 0120777, "data"},
                {target, 3, 0100644, "abc", z64}, {last, 3, 0100644, "d", extra}}, false);
        int endHeader = zip.length - 22 - extra.length - last.length() - 46;
        int targetHeader = endHeader - 46 - target.length() - z64.length;
        java.nio.ByteBuffer.wrap(zip).putInt(targetHeader + 24, -1);
        write(file, zip);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            IpaPayload.CdEntries cd = new IpaPayload.CdEntries(input.getChannel());
            IpaPayload.CdEntries.CdEntry a = cd.next(), b = cd.next(), c = cd.next(), d = cd.next();
            check(cd.next() == null && cd.payloadBytes == 8);
            check(a.getName().equals(pad) && !a.symlink);
            check(b.getName().equals(link) && b.symlink && b.getSize() == 4);
            check(c.getName().equals(target) && !c.symlink && c.getSize() == 3);
            check(d.getName().equals(last) && !d.symlink && d.getSize() == 1);
            try (InputStream in = cd.open(c)) {
                check(in.read() == 'a' && in.read() == 'b' && in.read() == 'c' && in.read() == -1);
            }
        }
        // A large refill must still enforce the exact extra-field boundary.
        zip[endHeader + 46 + last.length() + 2]++;
        write(file, zip);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            new IpaPayload.CdEntries(input.getChannel());
            throw new AssertionError("oversized extra field");
        } catch (IOException expected) {
            check("bad extra field".equals(expected.getMessage()));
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

            // Central directory header (46 bytes) + name + optional extra
            byte[] extra = spec.length > 4 ? (byte[]) spec[4] : new byte[0];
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
            put16(cd, extra.length);
            put16(cd, 0);
            put16(cd, 0);
            put16(cd, 0);
            put32(cd, ((long) mode) << 16);
            put32(cd, localOffset);
            cd.write(nameBytes);
            cd.write(extra);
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

    private static byte[] binaryUtf16(String bundle, String exe) {
        ByteArrayOutputStream objects = new ByteArrayOutputStream();
        java.util.List<Integer> offsets = new java.util.ArrayList<>();
        offsets.add(objects.size());
        objects.write(0xd2);  // 2 entries: keys (1, 2), values (3, 4)
        objects.write(1); objects.write(2); objects.write(3); objects.write(4);
        offsets.add(objects.size());
        ascii(objects, "CFBundleIdentifier");
        offsets.add(objects.size());
        ascii(objects, "CFBundleExecutable");
        offsets.add(objects.size());
        utf16(objects, bundle);
        offsets.add(objects.size());
        utf16(objects, exe);
        byte[] body = objects.toByteArray();
        int table = 8 + body.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'b', 'p', 'l', 'i', 's', 't', '0', '0'}, 0, 8);
        out.write(body, 0, body.length);
        for (int off : offsets) out.write(off + 8);
        for (int i = 0; i < 6; i++) out.write(0);
        out.write(1); out.write(1);
        put64be(out, offsets.size());
        put64be(out, 0);
        put64be(out, table);
        return out.toByteArray();
    }

    private static byte[] binaryUtf16Overflow() {
        ByteArrayOutputStream objs = new ByteArrayOutputStream();
        java.util.List<Integer> offsets = new java.util.ArrayList<>();
        offsets.add(objs.size());
        objs.write(0xd1); objs.write(1); objs.write(2);
        offsets.add(objs.size());
        ascii(objs, "CFBundleIdentifier");
        offsets.add(objs.size());
        objs.write(0x6f);
        objs.write(0x13);  // 8-byte int count
        put64be(objs, 0x4000000000000001L);
        objs.write(0x00); objs.write('x');
        byte[] body = objs.toByteArray();
        int table = 8 + body.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'b', 'p', 'l', 'i', 's', 't', '0', '0'}, 0, 8);
        out.write(body, 0, body.length);
        for (int off : offsets) out.write(off + 8);
        for (int i = 0; i < 6; i++) out.write(0);
        out.write(1); out.write(1);
        put64be(out, offsets.size());
        put64be(out, 0);
        put64be(out, table);
        return out.toByteArray();
    }

    private static byte[] binaryDictSpill() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'b', 'p', 'l', 'i', 's', 't', '0', '0'}, 0, 8);
        // Object 0 at offset 8: dict with 2 entries (needs 4 ref bytes -> offsets 9..12),
        // but table starts at offset 10 so refs spill into the offset table before trailer.
        out.write(0xd2);
        out.write(0);
        int table = out.size();  // 10
        out.write(8);            // offset[0] = 8
        out.write(0);            // pad
        out.write(0);
        for (int i = 0; i < 6; i++) out.write(0);
        out.write(1); out.write(1);
        put64be(out, 1);
        put64be(out, 0);
        put64be(out, table);
        return out.toByteArray();
    }

    private static void utf16(ByteArrayOutputStream out, String s) {
        byte[] data = s.getBytes(StandardCharsets.UTF_16BE);
        if (s.length() < 15) {
            out.write(0x60 | s.length());
        } else {
            out.write(0x6f);
            out.write(0x10);
            out.write(s.length());
        }
        out.write(data, 0, data.length);
    }

    private static void put64be(ByteArrayOutputStream out, long v) {
        for (int i = 56; i >= 0; i -= 8) out.write((int) ((v >>> i) & 0xff));
    }

    private static void put64(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) out.write((int) ((v >>> (i * 8)) & 0xff));
    }
}
