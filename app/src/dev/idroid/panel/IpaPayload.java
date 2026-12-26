// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/**
 * The app an unpacked IPA holds, checked before iOS is asked to install it.
 *
 * The daemon that installs (guest/installer/idroid-installd.m, installEntry) refuses the same
 * things, but only after the whole IPA has been copied into the inbox: a stream that ended early,
 * or an archive whose Payload/ holds the app without the files that make it one, is published as
 * a finished job and fails in iOS. Saying so here fails the job in the panel instead, and the
 * reasons are the daemon's own words, so the install history localizes them the same way.
 */
final class IpaPayload {
    static final String ONE_APP = "The IPA file does not have one app in it.";
    static final String BAD_INFO = "Its Info.plist cannot be read (it is not a property list).";
    static final String NO_NAMES = "Its Info.plist has no bundle identifier or executable.";
    static final String NO_EXECUTABLE = "Its executable is missing.";
    private static final long MAX_INFO = 16L << 20;

    private IpaPayload() { }

    /**
     * macOS's ._NAME beside NAME: the extended attributes of NAME, not a file of the app.
     *
     * The installer leaves those out of what it publishes (Installer.extract), because the daemon
     * counts every entry of Payload/ whose extension is app: Payload/._Name.app is a second app to
     * it, and the install fails. scripts/install-ipa.sh leaves them out the same way.
     */
    static boolean sidecar(String name) {
        int end = name.endsWith("/") ? name.length() - 1 : name.length();
        int slash = name.lastIndexOf('/', end - 1);
        return name.startsWith("._", slash + 1);
    }

    /** What the daemon would say about the app in `staging`, or null when it can install it. */
    static String check(File staging) {
        return check(staging, null);
    }

    private static String version(String value) {
        return value != null && value.length() <= 32 && value.matches("[0-9]+([.][0-9]+)*") ? value : "?";
    }

    static String check(File staging, InstallJobs.Job job) {
        if (staging == null) return ONE_APP;
        File payload = new File(staging, "Payload");
        if (!Files.isDirectory(payload.toPath(), LinkOption.NOFOLLOW_LINKS)) return ONE_APP;
        String[] names = payload.list();
        if (names == null) return ONE_APP;
        File app = null;
        int apps = 0;
        for (String name : names) {
            if (!name.endsWith(".app")) continue;
            if (++apps > 1) return ONE_APP;
            app = new File(payload, name);
        }
        if (apps != 1 || app == null || !Files.isDirectory(app.toPath(), LinkOption.NOFOLLOW_LINKS)) return ONE_APP;
        byte[] plistBytes = readBounded(new File(app, "Info.plist").toPath(), MAX_INFO);
        if (plistBytes == null || plistBytes.length == 0) return BAD_INFO;
        Map<String, String> info = read(plistBytes);
        if (info == null) return BAD_INFO;
        String bundle = info.get("CFBundleIdentifier"), exe = info.get("CFBundleExecutable");
        if (bundle == null || bundle.isEmpty()) return NO_NAMES;
        // The daemon builds the executable's path from this name: it has to be a name.
        if (exe == null || exe.isEmpty() || exe.equals(".") || exe.equals("..")
                || exe.indexOf('/') >= 0 || exe.indexOf('\0') >= 0)
            return NO_NAMES;
        File binary = new File(app, exe);
        if (!isRegularFileNoFollow(binary.toPath())) return NO_EXECUTABLE;
        int[] audio = new int[1];
        String issue = IpaPreflight.check(app, binary, audio);
        if (job != null) {
            String linked = IpaPreflight.linkedAudio(audio[0]);
            String appVersion = version(info.get("CFBundleShortVersionString"));
            if ("?".equals(appVersion)) appVersion = version(info.get("CFBundleVersion"));
            job.summary = "v" + appVersion + " · iOS ≥ " + version(info.get("MinimumOSVersion"))
                    + (linked.isEmpty() ? "" : " · " + linked);
        }
        return issue;
    }

    // Extension executables launch independently and may use the parent's
    // Frameworks directory. Keep the parent installable and report a warning.
    static String extensionWarning(File staging) {
        File[] apps = new File(staging, "Payload").listFiles(f -> f.getName().endsWith(".app"));
        if (apps == null || apps.length != 1) return "";
        File plugins = new File(apps[0], "PlugIns");
        if (Files.isSymbolicLink(plugins.toPath())) return "extension_incomplete";
        File[] children = plugins.listFiles(f -> f.getName().endsWith(".appex"));
        if (children == null) return "";
        for (File child : children) {
            File plist = new File(child, "Info.plist");
            try {
                if (!Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) return "extension_incomplete";
                byte[] metadata = readBounded(plist.toPath(), MAX_INFO);
                if (metadata == null) return "extension_incomplete";
                Map<String, String> info = read(metadata);
                String exe = info == null ? null : info.get("CFBundleExecutable");
                if (exe == null || exe.isEmpty() || exe.contains("/") || exe.equals(".") || exe.equals(".."))
                    return "extension_incomplete";
                File binary = new File(child, exe);
                if (!isRegularFileNoFollow(binary.toPath()) || IpaPreflight.check(apps[0], binary, null) != null)
                    return "extension_incomplete";
            } catch (RuntimeException error) { return "extension_incomplete"; }
        }
        return "";
    }

    private static boolean isRegularFileNoFollow(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && attrs.size() > 0;
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    /** Reads a non-symlink regular file up to {@code maxBytes}, or returns null if rejected or unreadable. */
    static byte[] readBounded(Path path, long maxBytes) {
        if (path == null || maxBytes < 0) return null;
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() > maxBytes) return null;
            try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
                 ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(attrs.size(), 64L), 65536L))) {
                byte[] buf = new byte[8192];
                long total = 0;
                for (int n; (n = in.read(buf)) >= 0; ) {
                    if (n == 0) continue;
                    total += n;
                    if (total > maxBytes) return null;
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Read one string from a small system property list with the same XML and binary checks as an IPA. */
    static String plistString(Path path, String key) {
        byte[] data = readBounded(path, 64L << 10);
        if (data == null) return null;
        Map<String, String> strings = read(data);
        String value = strings == null ? null : strings.get(key);
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    /** The top-level dictionary of a property list, in either of the two formats. */
    private static Map<String, String> read(byte[] data) {
        byte[] binary = {'b', 'p', 'l', 'i', 's', 't', '0', '0'};
        boolean binaryFormat = data.length > binary.length;
        for (int i = 0; binaryFormat && i < binary.length; i++) binaryFormat = data[i] == binary[i];
        return binaryFormat ? binary(data) : xml(data);
    }

    /** Only the strings of the top-level dictionary are wanted: the rest is skipped by reference. */
    private static Map<String, String> xml(byte[] data) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setExpandEntityReferences(false);
            try {
                factory.setXIncludeAware(false);
            } catch (UnsupportedOperationException unsupported) {
                // Parsers differ in XInclude support.
            }
            feature(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true);
            feature(factory, "http://xml.org/sax/features/external-general-entities", false);
            feature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            feature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // Every real Info.plist declares Apple's DTD; none needs what it points at.
            builder.setEntityResolver((id, system) -> new InputSource(new ByteArrayInputStream(new byte[0])));
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
                @Override public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                    throw e;
                }
            });
            Document document = builder.parse(new ByteArrayInputStream(data));
            Element dict = dictionary(document.getDocumentElement());
            if (dict == null) return null;
            Map<String, String> values = new HashMap<>();
            String key = null;
            for (Node n = dict.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n.getNodeType() != Node.ELEMENT_NODE) continue;
                Element e = (Element) n;
                if (e.getTagName().equals("key")) {
                    // Two keys in a row: the first has no value, so this is not a property list.
                    if (key != null) return null;
                    key = e.getTextContent();
                } else {
                    if (key == null) return null;  // a value with no key
                    if (e.getTagName().equals("string")) values.put(key, e.getTextContent());
                    key = null;
                }
            }
            if (key != null) return null;  // a key left without a value
            return values;
        } catch (Exception unreadable) {
            return null;  // not a property list this parser takes, or not one at all
        }
    }

    private static void feature(DocumentBuilderFactory factory, String name, boolean value) {
        try {
            factory.setFeature(name, value);
        } catch (Exception unknown) {
            // Parsers differ in which of these they know; the resolver above still refuses entities.
        }
    }

    private static Element dictionary(Element root) {
        if (root == null) return null;
        Element top = root;
        if (root.getTagName().equals("plist")) {
            for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n.getNodeType() == Node.ELEMENT_NODE) { top = (Element) n; break; }
            }
        }
        return top.getTagName().equals("dict") ? top : null;
    }

    /** bplist00: an offset table in the trailer, then objects by reference. */
    private static Map<String, String> binary(byte[] data) {
        int trailer = data.length - 32;
        if (trailer < 8) return null;
        int offsetSize = data[trailer + 6] & 0xff, refSize = data[trailer + 7] & 0xff;
        if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8) return null;
        long objects = unsigned(data, trailer + 8, 8), top = unsigned(data, trailer + 16, 8),
                table = unsigned(data, trailer + 24, 8);
        // The offset table ends where the trailer begins, and holds one entry per object.
        if (objects < 1 || top < 0 || top >= objects || table < 8 || table > trailer) return null;
        if (objects > (trailer - table) / offsetSize) return null;
        long start = position(data, table, offsetSize, top);
        if (start < 0) return null;
        int marker = data[(int) start] & 0xff;
        if ((marker & 0xf0) != 0xd0) return null;
        int[] next = new int[1];
        long count = length(data, marker, (int) start + 1, next);
        if (count < 0 || next[0] < 0 || next[0] > table || count > (table - next[0]) / refSize / 2) return null;
        int keys = next[0], values = keys + (int) count * refSize;
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < count; i++) {
            long keyRef = unsigned(data, keys + i * refSize, refSize);
            long valueRef = unsigned(data, values + i * refSize, refSize);
            // A reference outside the object count makes the whole list unreadable, not just a pair.
            if (keyRef < 0 || keyRef >= objects || valueRef < 0 || valueRef >= objects) return null;
            long keyAt = position(data, table, offsetSize, keyRef);
            if (keyAt < 0) return null;  // the offset table names no object for this key
            String key = string(data, table, keyAt);
            if (key == null) return null;  // keys are strings, and this one is not one
            long valueAt = position(data, table, offsetSize, valueRef);
            if (valueAt < 0) return null;  // the table names no object for this value either
            int valueMarker = data[(int) valueAt] & 0xff, type = valueMarker & 0xf0;
            // A value that is a well-formed object of another type (a bool, a number, an array)
            // is a valid property list, and is not wanted here.
            if (type != 0x50 && type != 0x60) continue;
            String value = string(data, table, valueAt);
            if (value == null) return null;  // a string whose length or bytes run past the objects
            out.put(key, value);
        }
        return out;
    }

    /** Where object `ref` starts, or -1 when the offset table gives no object of the region. */
    private static long position(byte[] data, long table, int offsetSize, long ref) {
        if (ref < 0) return -1;
        long at = table + ref * offsetSize;
        if (at < 0 || at + offsetSize > data.length) return -1;
        long pos = unsigned(data, (int) at, offsetSize);
        return pos >= 8 && pos < table ? pos : -1;
    }

    /** The string at `pos`, or null when it is not one or its bytes run past the objects. */
    private static String string(byte[] data, long table, long pos) {
        int marker = data[(int) pos] & 0xff, type = marker & 0xf0;
        if (type != 0x50 && type != 0x60) return null;
        int[] next = new int[1];
        long length = length(data, marker, (int) pos + 1, next);
        if (length < 0 || next[0] < 0 || next[0] > table) return null;
        long avail = table - next[0];
        if (type == 0x60 ? length > avail / 2 : length > avail) return null;
        int bytes = (int) (type == 0x60 ? length * 2 : length);
        return new String(data, next[0], bytes,
                type == 0x60 ? StandardCharsets.UTF_16BE : StandardCharsets.US_ASCII);
    }

    /** A count: the marker's low nibble, or the integer object that 0xf points at. */
    private static long length(byte[] data, int marker, int pos, int[] next) {
        int n = marker & 0x0f;
        if (n != 0x0f) { next[0] = pos; return n; }
        if (pos < 0 || pos >= data.length) return -1;
        int extended = data[pos] & 0xff, power = extended & 0x0f;
        if ((extended & 0xf0) != 0x10 || power > 3) return -1;
        int width = 1 << power;
        long value = unsigned(data, pos + 1, width);
        if (value < 0) return -1;
        next[0] = pos + 1 + width;
        return value;
    }

    /**
     * Central-directory reader over a seekable channel. Reopening
     * /proc/self/fd for ZipFile can answer EACCES, and streaming local
     * headers reject TrollDecrypt entries whose local header declares
     * size 0 (the real size lives in a data descriptor and here). The
     * central directory carries every entry's method, compressed size and
     * local-header offset, which is all extraction needs.
     */
    static final class CdEntries {
        static final class CdEntry extends ZipEntry {
            final int method;
            final long crc;
            final long size;
            final long compressedSize;
            final long localOffset;
            final boolean symlink;
            CdEntry(String name, int method, long crc, long size,
                    long compressedSize, long localOffset, boolean symlink) {
                super(name);
                this.method = method;
                this.crc = crc;
                this.size = size;
                this.compressedSize = compressedSize;
                this.localOffset = localOffset;
                this.symlink = symlink;
            }
        }

        private final java.nio.channels.FileChannel channel;
        // Ordinary archives need one primitive offset per asset to verify
        // the second pass. Only shuffled directories need random access.
        private static final class Location {
            final long at, local;
            final int readSize;
            Location(long at, long local, int readSize) {
                this.at = at;
                this.local = local;
                this.readSize = readSize;
            }
        }
        private final long[] offsets;
        private final Location[] sorted;
        private final long base, length, cdOffset, cdEnd;
        final long payloadBytes;
        private byte[] window = new byte[65536];
        private long windowStart = -1;
        private int windowSize;
        private final byte[] local = new byte[65536];
        private long localStart = -1;
        private int localSize;
        private int at;

        CdEntries(java.nio.channels.FileChannel channel) throws IOException {
            this(channel, 0, -1);
        }

        // An AssetFileDescriptor can be a slice of a larger seekable file.
        // ZIP offsets are relative to that slice, including the ZIP64 locator.
        // Never borrow bytes from a neighbouring asset or change a shared
        // file position, even on a provider that cannot reopen its descriptor.
        CdEntries(java.nio.channels.FileChannel channel, long offset, long declared) throws IOException {
            long fileSize = channel.size();
            if (offset < 0 || offset > fileSize || declared > fileSize - offset
                    || (declared < 0 && (declared != -1 || offset != 0)))
                throw new IOException("bad archive bounds");
            this.channel = channel;
            base = offset;
            length = declared < 0 ? fileSize : declared;
            long len = length;
            if (len < 22) throw new IOException("not a zip");
            int tailLen = (int) Math.min(len, 22L + 65535L);
            byte[] tail = readAt(len - tailLen, tailLen);
            int eocd = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (le32(tail, i) == 0x06054b50L && i + 22 + le16(tail, i + 20) == tailLen) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) throw new IOException("no end of central directory");
            if (le16(tail, eocd + 4) != 0 || le16(tail, eocd + 6) != 0)
                throw new IOException("multi-disk archive");
            long count = le16(tail, eocd + 10);
            if (count != le16(tail, eocd + 8))
                throw new IOException("multi-disk archive");
            long cdSize = le32(tail, eocd + 12);
            long start = le32(tail, eocd + 16);
            // Exactly 65535 records can fit in a classic ZIP (e.g. Python zipfile).
            long locPos = len - tailLen + eocd - 20;
            if (cdSize == 0xffffffffL || start == 0xffffffffL ||
                    (count == 0xffff && locPos >= 0 && locPos >= start + cdSize
                            && le32(readAt(locPos, 4), 0) == 0x07064b50L)) {
                if (locPos < 0) throw new IOException("no zip64 locator");
                byte[] loc = readAt(locPos, 20);
                if (le32(loc, 0) != 0x07064b50L) throw new IOException("bad zip64 locator");
                byte[] z64 = readAt(le64(loc, 8), 56);
                if (le32(z64, 0) != 0x06064b50L) throw new IOException("bad zip64 record");
                if (le32(z64, 16) != 0 || le32(z64, 20) != 0
                        || le64(z64, 24) != le64(z64, 32))
                    throw new IOException("multi-disk archive");
                count = le64(z64, 32);
                cdSize = le64(z64, 40);
                start = le64(z64, 48);
            }
            cdOffset = start;
            if (cdOffset < 0 || cdSize <= 0 || cdOffset > len || cdSize > len - cdOffset
                    || count <= 0 || count > cdSize / 46
                    // Bound retained metadata.
                    || count > 1_000_000)
                throw new IOException("central directory out of range");
            cdEnd = cdOffset + cdSize;
            long[] locals = new long[(int)count];
            boolean sequential = true;
            long nameBytes = 0, bytes = 0;
            nextRecord = cdOffset;
            for (int i = 0; i < locals.length; i++) {
                long pos = nextRecord;
                DirectoryRecord entry = record(pos, 46);
                if ((nameBytes += entry.nameLength) > (64L << 20)) throw new IOException("bad central directory entry");
                bytes = IpaSpace.addPayloadBytes(bytes, entry.name, entry.size);
                locals[i] = entry.localOffset;
                if (i > 0 && entry.localOffset < locals[i-1]) sequential = false;
            }
            payloadBytes = bytes;
            if (nextRecord <= cdEnd - 4 && le32(readAt(nextRecord, 4), 0) == 0x02014b50L)
                throw new IOException("more entries than declared");
            nextRecord = cdOffset;
            windowStart = -1;
            if (sequential) {
                offsets = locals;
                sorted = null;
            } else {
                offsets = null;
                sorted = new Location[locals.length];
                for (int i = 0; i < locals.length; i++) {
                    long pos = nextRecord;
                    DirectoryRecord entry = record(pos, 46);
                    if (entry.localOffset != locals[i]) throw new IOException("IPA changed during extraction");
                    sorted[i] = new Location(pos, locals[i], entry.readSize);
                }
                windowStart = -1;
                // Stable local-header order keeps the later duplicate authoritative.
                java.util.Arrays.sort(sorted, (a, b) -> Long.compare(a.local, b.local));
            }
        }

        private long nextRecord;
        // Reuse one decoded record during preflight. Only next() exposes
        // entries, which must stay independent of subsequent reads.
        private static final class DirectoryRecord {
            String name;
            int nameLength, method, readSize;
            long crc, size, compressed, localOffset;
            boolean link;

            CdEntry toEntry() {
                CdEntry e = new CdEntry(name, method, crc, size, compressed, localOffset, link);
                e.setSize(size);
                e.setCompressedSize(compressed);
                e.setCrc(crc);
                return e;
            }
        }
        private final DirectoryRecord scratch = new DirectoryRecord();

        private DirectoryRecord record(long pos, int readSize) throws IOException {
            if (pos > cdEnd - 46) throw new IOException("bad central directory entry");
            // One read for a shuffled entry. Revalidate every length against
            // this header even if the archive changed since indexing.
            int h = directoryOffset(pos, readSize);
            if (le32(window, h) != 0x02014b50L)
                throw new IOException("bad central directory entry");
            int flags = le16(window, h + 8);
            if ((flags & 1) != 0 || le16(window, h + 34) != 0)
                throw new IOException("encrypted or multi-disk entry");
            scratch.method = le16(window, h + 10);
            scratch.crc = le32(window, h + 16);
            long compressed = le32(window, h + 20);
            long size = le32(window, h + 24);
            int nameLen = le16(window, h + 28);
            int extraLen = le16(window, h + 30);
            int commentLen = le16(window, h + 32);
            long localOffset = le32(window, h + 42);
            if (nameLen == 0 || pos > cdEnd - 46L - nameLen - extraLen - commentLen)
                throw new IOException("bad central directory entry");
            // UNIX and macOS store the POSIX mode only in this occurrence's
            // header. Reading the name below may refill the entire window.
            int creator = window[h + 5] & 255;
            scratch.link = (creator == 3 || creator == 19) && (le16(window, h + 40) & 0170000) == 0120000;
            int body = directoryOffset(pos + 46, nameLen + extraLen);
            byte[] rest = window;
            // ZIP64 extra field carries the real values, in order, for
            // whichever of size/compressed/offset are 0xffffffff.
            int extraAt = body + nameLen;
            int extraEnd = extraAt + extraLen;
            for (int x = extraAt; x + 4 <= extraEnd; ) {
                int tag = le16(rest, x);
                int fieldLen = le16(rest, x + 2);
                int v = x + 4;
                if (fieldLen > extraEnd - v)
                    throw new IOException("bad extra field");
                if (tag == 0x0001) {
                    int end = v + fieldLen;
                    if (size == 0xffffffffL) {
                        if (end - v < 8) throw new IOException("bad zip64 extra");
                        size = le64(rest, v); v += 8;
                    }
                    if (compressed == 0xffffffffL) {
                        if (end - v < 8) throw new IOException("bad zip64 extra");
                        compressed = le64(rest, v); v += 8;
                    }
                    if (localOffset == 0xffffffffL) {
                        if (end - v < 8) throw new IOException("bad zip64 extra");
                        localOffset = le64(rest, v);
                    }
                }
                x += 4 + fieldLen;
            }
            if (size < 0 || compressed < 0 || localOffset < 0
                    || localOffset > cdOffset - 30)
                throw new IOException("entry out of range");
            scratch.name = new String(rest, body, nameLen, StandardCharsets.UTF_8);
            scratch.nameLength = nameLen;
            scratch.readSize = 46 + nameLen + extraLen;
            scratch.size = size;
            scratch.compressed = compressed;
            scratch.localOffset = localOffset;
            nextRecord = pos + 46L + nameLen + extraLen + commentLen;
            return scratch;
        }

        // The slice is valid until the next call. The two variable-length
        // fields are each at most 65535 bytes, including on ZIP64.
        private int directoryOffset(long pos, int size) throws IOException {
            if (size > window.length) {
                window = new byte[46 + 2 * 65535];
                windowStart = -1;
            }
            if (windowStart < 0 || pos < windowStart || pos - windowStart > windowSize - size) {
                // A repacker can move a group of records or reverse the
                // directory. Read adjacent records together in either
                // direction, without reading the gaps in a random order.
                long start = pos;
                int count = sorted != null && at > 0 ? size : (int)Math.min(window.length, cdEnd - pos);
                if (sorted != null && at > 0 && pos == sorted[at].at && size == sorted[at].readSize) {
                    for (int i = at + 1; i < sorted.length; i++) {
                        Location next = sorted[i];
                        if (next.readSize > window.length - count) break;
                        if (next.at + next.readSize == start) start = next.at;
                        else if (next.at != start + count) break;
                        count += next.readSize;
                    }
                }
                windowStart = -1;
                readFully(start, window, count);
                windowSize = count;
                windowStart = start;
            }
            return (int)(pos - windowStart);
        }

        CdEntry next() throws IOException {
            if (at == (sorted == null ? offsets.length : sorted.length)) return null;
            long expected = sorted == null ? offsets[at] : sorted[at].local;
            DirectoryRecord entry = sorted == null ? record(nextRecord, 46)
                    : record(sorted[at].at, sorted[at].readSize);
            if (entry.localOffset != expected) throw new IOException("IPA changed during extraction");
            at++;
            return entry.toEntry();
        }

        // A directory full of tiny assets otherwise needs at least two
        // positional reads per file. Keep this window separate from the CD.
        // Streams have independent positions. Hold the window lock through
        // the copy or header decode so another stream cannot refill it.
        private int localOffset(long pos, int size, boolean prefetch) throws IOException {
            if (pos < 0 || pos > cdOffset - size) throw new IOException("truncated entry");
            if (localStart < 0 || pos < localStart || pos - localStart > localSize - size) {
                localStart = -1;
                int count = prefetch ? (int)Math.min(local.length, cdOffset - pos) : size;
                readFully(pos, local, count);
                localSize = count;
                localStart = pos;
            }
            return (int)(pos - localStart);
        }

        private void localRead(long pos, byte[] dst, int off, int size) throws IOException {
            synchronized (local) {
                System.arraycopy(local, localOffset(pos, size, true), dst, off, size);
            }
        }

        private long dataOffset(CdEntry e, boolean small) throws IOException {
            synchronized (local) {
                int h = localOffset(e.localOffset, 30, small);
                if (le32(local, h) != 0x04034b50L || le16(local, h + 8) != e.method
                        || (le16(local, h + 6) & 1) != 0)
                    throw new IOException("bad local header");
                return e.localOffset + 30 + le16(local, h + 26) + le16(local, h + 28);
            }
        }

        // Extraction consumes one entry at a time. Keep a native zlib
        // context and a single input buffer for the lifetime of that
        // extraction. Independent archive readers still own their streams.
        static final class Decoder implements AutoCloseable {
            private java.util.zip.Inflater inflater;
            private byte[] compressed;
            private boolean inUse;
            private boolean closed;

            private InputStream open(InputStream source) throws IOException {
                if (closed) throw new IOException("IPA decoder closed");
                if (inUse) throw new IOException("Previous IPA entry still open");
                if (inflater == null) {
                    inflater = new java.util.zip.Inflater(true);
                    compressed = new byte[65536];
                } else {
                    inflater.reset();
                }
                inUse = true;
                return new java.util.zip.InflaterInputStream(source, inflater, 1) {
                    // Use the protected input buffer. Construct a fresh
                    // stream so EOF and close flags never span entries.
                    { buf = compressed; }
                    private boolean released;
                    private void requireOpen() throws IOException {
                        if (released || Decoder.this.closed) throw new IOException("IPA entry closed");
                    }
                    @Override public int read() throws IOException {
                        requireOpen();
                        return super.read();
                    }
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        requireOpen();
                        return super.read(b, off, len);
                    }
                    @Override public long skip(long count) throws IOException {
                        requireOpen();
                        return super.skip(count);
                    }
                    @Override public int available() throws IOException {
                        requireOpen();
                        return super.available();
                    }
                    @Override public void close() throws IOException {
                        if (released) return;
                        released = true;
                        // Android's InflaterInputStream.close() ends even an
                        // externally supplied inflater. Close only the bounded
                        // input here. The decoder owns the native zlib state.
                        try { source.close(); }
                        finally { inUse = false; }
                    }
                };
            }

            @Override public void close() {
                closed = true;
                if (inflater != null) inflater.end();
                inflater = null;
                compressed = null;
            }
        }

        InputStream open(CdEntry e) throws IOException {
            return open(e, null);
        }

        InputStream open(CdEntry e, Decoder decoder) throws IOException {
            boolean small = e.compressedSize <= 8192;
            long dataAt = dataOffset(e, small);
            if (dataAt > cdOffset || e.compressedSize > cdOffset - dataAt)
                throw new IOException("truncated entry");
            InputStream bounded = new InputStream() {
                private long pos = dataAt;
                private long left = e.compressedSize;
                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n < 0 ? -1 : one[0] & 0xff;
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    if (left <= 0) return -1;
                    int want = (int) Math.min(len, left);
                    int n;
                    if (small) {
                        localRead(pos, b, off, want);
                        n = want;
                    } else {
                        n = readSlice(java.nio.ByteBuffer.wrap(b, off, want), pos);
                    }
                    if (n <= 0) throw new IOException("truncated entry");
                    pos += n;
                    left -= n;
                    return n;
                }
            };
            InputStream raw;
            final java.util.zip.Inflater inflater =
                    e.method == ZipEntry.DEFLATED && decoder == null ? new java.util.zip.Inflater(true) : null;
            if (e.method == ZipEntry.STORED) raw = bounded;
            else if (e.method == ZipEntry.DEFLATED && decoder != null) raw = decoder.open(bounded);
            else if (inflater != null)
                raw = new java.util.zip.InflaterInputStream(bounded, inflater,
                        (int)Math.min(65536, Math.max(512, e.compressedSize)));
            else throw new IOException("unsupported compression method " + e.method);
            // ZipInputStream verified CRC and size at entry end; keep that
            // check here so a corrupt entry cannot install silently.
            return new java.io.FilterInputStream(raw) {
                private final java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                private long total;
                private boolean done;
                @Override public int read() throws IOException {
                    int n = super.read();
                    if (n < 0) finish(); else { count(1); crc.update(n); }
                    return n;
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    int n = super.read(b, off, len);
                    if (n < 0) finish();
                    else if (n > 0) { count(n); crc.update(b, off, n); }
                    return n;
                }
                @Override public void close() throws IOException {
                    try { super.close(); }
                    finally { if (inflater != null) inflater.end(); }
                }
                private void count(int n) throws IOException {
                    if (n > e.size - total) throw new IOException("entry exceeds declared size: " + e.getName());
                    total += n;
                }
                private void finish() throws IOException {
                    if (done) return;
                    done = true;
                    if (total != e.size || crc.getValue() != e.crc)
                        throw new IOException("entry CRC mismatch: " + e.getName());
                }
            };
        }

        private byte[] readAt(long pos, int len) throws IOException {
            if (pos < 0 || len < 0 || pos > length - len)
                throw new IOException("truncated archive");
            byte[] out = new byte[len];
            readFully(pos, out, len);
            return out;
        }

        private int readSlice(java.nio.ByteBuffer dst, long pos) throws IOException {
            if (pos < 0 || pos > length - dst.remaining()) throw new IOException("truncated archive");
            return channel.read(dst, base + pos);
        }

        private void readFully(long pos, byte[] out, int len) throws IOException {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(out, 0, len);
            while (buf.hasRemaining()) {
                int n = readSlice(buf, pos + buf.position());
                if (n <= 0) throw new IOException("truncated archive");
            }
        }

        private static int le16(byte[] b, int at) {
            return (b[at] & 0xff) | ((b[at + 1] & 0xff) << 8);
        }
        private static long le32(byte[] b, int at) {
            return (b[at] & 0xffL) | ((b[at + 1] & 0xffL) << 8)
                    | ((b[at + 2] & 0xffL) << 16) | ((b[at + 3] & 0xffL) << 24);
        }
        private static long le64(byte[] b, int at) {
            return le32(b, at) | (le32(b, at + 4) << 32);
        }
    }

    /**
     * Checks that a symlink target is a non-empty relative path whose lexically normalized
     * destination stays strictly inside the owning {@code .app} bundle (or {@code payloadRoot} if
     * the link is not inside a top-level {@code .app}).
     */
    static boolean symlinkTargetSafe(File payloadRoot, File linkFile, String rawTarget) {
        if (payloadRoot == null || linkFile == null || rawTarget == null
                || rawTarget.isEmpty() || rawTarget.indexOf('\0') >= 0 || rawTarget.startsWith("/")) {
            return false;
        }
        File parent = linkFile.getParentFile();
        if (parent == null) return false;
        Path root = payloadRoot.toPath().toAbsolutePath().normalize();
        Path parentPath = parent.toPath().toAbsolutePath().normalize();
        Path linkPath = linkFile.toPath().toAbsolutePath().normalize();
        if (!parentPath.startsWith(root) || !linkPath.startsWith(root) || linkPath.equals(root)) {
            return false;
        }
        Path relLink = root.relativize(linkPath);
        Path boundary = relLink.getNameCount() >= 2 && relLink.getName(0).toString().endsWith(".app")
                ? root.resolve(relLink.getName(0))
                : root;
        Path resolved = parentPath.resolve(rawTarget).normalize();
        return resolved.startsWith(boundary) && !resolved.equals(boundary);
    }

    private static long unsigned(byte[] data, int pos, int size) {
        if (pos < 0 || size < 1 || size > 8 || pos + size > data.length) return -1;
        long value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | (data[pos + i] & 0xffL);
        return value;
    }
}
