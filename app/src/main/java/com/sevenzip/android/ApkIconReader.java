package com.sevenzip.android;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pulls the launcher icon out of an .apk without asking the framework.
 *
 * PackageManager.getPackageArchiveInfo() answers null - hence no icon - for packages this
 * device considers uninstallable (minSdk above the running release, 32-bit only on a 64-bit
 * only build, brand new signature schemes ...). Their icon is still in the archive, so we
 * read the binary AndroidManifest.xml, find android:icon, resolve that resource id through
 * resources.arsc and hand back the image entries at every density.
 */
final class ApkIconReader {

    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int RES_TABLE_TYPE = 0x0002;
    private static final int RES_TABLE_PACKAGE_TYPE = 0x0200;
    private static final int RES_TABLE_TYPE_TYPE = 0x0201;

    private static final int TYPE_REFERENCE = 0x01;
    private static final int TYPE_STRING = 0x03;

    /** android:icon and android:roundIcon */
    private static final int ATTR_ICON = 0x0101020c;
    private static final int ATTR_ROUND_ICON = 0x0101052c;

    private ApkIconReader() {
    }

    /**
     * Image entries inside the apk that can serve as the launcher icon, best first.
     * Entries are real zip paths (res/mipmap-xxhdpi/ic_launcher.png ...).
     */
    static List<String> iconEntries(File apk) {
        List<String> out = new ArrayList<>();
        ZipFile zf = null;
        try {
            zf = new ZipFile(apk);
            byte[] manifest = readEntry(zf, "AndroidManifest.xml", 8 * 1024 * 1024);
            byte[] table = readEntry(zf, "resources.arsc", 16 * 1024 * 1024);
            List<Integer> ids = manifestIconIds(manifest);
            if (table != null) {
                List<Integer> expanded = new ArrayList<>(ids);
                for (int id : ids) {
                    // android:icon may itself be a reference to the real drawable
                    for (int hop = 0; hop < 3; hop++) {
                        int ref = tableReference(table, id);
                        if (ref == 0 || expanded.contains(ref)) {
                            break;
                        }
                        expanded.add(ref);
                        id = ref;
                    }
                }
                for (int id : expanded) {
                    List<String> paths = tableStrings(table, id);
                    for (String p : paths) {
                        String ext = lower(p);
                        if (ext.endsWith(".png") || ext.endsWith(".webp")
                                || ext.endsWith(".jpg") || ext.endsWith(".jpeg")) {
                            if (!out.contains(p)) {
                                out.add(p);
                            }
                        }
                    }
                }
                // adaptive icons keep android:icon pointing at an xml on -anydpi-v26; the real
                // artwork then lives in android:roundIcon or in the foreground drawables, so if
                // every variant was xml fall back to a name based sweep of the archive.
            }
            if (out.isEmpty()) {
                out.addAll(adaptiveChildren(zf, table, iconEntriesOf(table, ids)));
            }
            if (out.isEmpty()) {
                out.addAll(byName(zf));
            }
            sortBySize(zf, out);
            return out;
        } catch (Throwable t) {
            return out;
        } finally {
            if (zf != null) {
                try {
                    zf.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ manifest

    private static List<String> iconEntriesOf(byte[] table, List<Integer> ids) {
        List<String> all = new ArrayList<>();
        if (table == null) {
            return all;
        }
        for (int id : ids) {
            for (String p : tableStrings(table, id)) {
                if (!all.contains(p)) {
                    all.add(p);
                }
            }
        }
        return all;
    }

    /** Adaptive icon: the -anydpi-v26 xml points at the real artwork as @drawable references. */
    private static List<String> adaptiveChildren(ZipFile zf, byte[] table, List<String> variants) {
        List<String> out = new ArrayList<>();
        if (table == null) {
            return out;
        }
        int tried = 0;
        for (String v : variants) {
            if (tried >= 3) {
                break;
            }
            if (!lower(v).endsWith(".xml")) {
                continue;
            }
            tried++;
            byte[] xml = readEntry(zf, v, 256 * 1024);
            for (int ref : xmlReferences(xml)) {
                for (String p : tableStrings(table, ref)) {
                    String low = lower(p);
                    if ((low.endsWith(".png") || low.endsWith(".webp")
                            || low.endsWith(".jpg") || low.endsWith(".jpeg"))
                            && !out.contains(p)) {
                        out.add(p);
                    }
                }
            }
        }
        return out;
    }

    /** Every @reference found in a binary xml document. */
    private static List<Integer> xmlReferences(byte[] xml) {
        List<Integer> refs = new ArrayList<>();
        if (xml == null || xml.length < 8 || u16(xml, 0) != RES_XML_TYPE) {
            return refs;
        }
        int pos = u16(xml, 2);
        int end = Math.min(xml.length, u32(xml, 4));
        while (pos + 8 <= end) {
            int chunkType = u16(xml, pos);
            int headerSize = u16(xml, pos + 2);
            int chunkSize = u32(xml, pos + 4);
            if (chunkSize <= 0 || pos + chunkSize > end + 8) {
                break;
            }
            if (chunkType == RES_XML_START_ELEMENT_TYPE) {
                int ext = pos + headerSize;
                int attrStart = ext + u16(xml, ext + 8);
                int attrSize = u16(xml, ext + 10);
                int attrCount = u16(xml, ext + 12);
                for (int i = 0; i < attrCount; i++) {
                    int a = attrStart + i * attrSize;
                    if ((xml[a + 15] & 0xff) == TYPE_REFERENCE) {
                        int data = u32(xml, a + 16);
                        if (data != 0 && !refs.contains(data)) {
                            refs.add(data);
                        }
                    }
                }
            }
            pos += chunkSize;
        }
        return refs;
    }

    /** Resource ids referenced by android:icon / android:roundIcon on <application>. */
    private static List<Integer> manifestIconIds(byte[] xml) {
        List<Integer> ids = new ArrayList<>();
        if (xml == null || xml.length < 8) {
            return ids;
        }
        int type = u16(xml, 0);
        if (type != RES_XML_TYPE) {
            return ids;
        }
        int pos = u16(xml, 2);
        int end = Math.min(xml.length, u32(xml, 4));
        StringPool pool = null;
        int[] resMap = null;
        while (pos + 8 <= end) {
            int chunkType = u16(xml, pos);
            int headerSize = u16(xml, pos + 2);
            int chunkSize = u32(xml, pos + 4);
            if (chunkSize <= 0 || pos + chunkSize > end + 8) {
                break;
            }
            if (chunkType == RES_STRING_POOL_TYPE && pool == null) {
                pool = StringPool.parse(xml, pos);
            } else if (chunkType == RES_XML_RESOURCE_MAP_TYPE) {
                int n = (chunkSize - headerSize) / 4;
                resMap = new int[n];
                for (int i = 0; i < n; i++) {
                    resMap[i] = u32(xml, pos + headerSize + i * 4);
                }
            } else if (chunkType == RES_XML_START_ELEMENT_TYPE && pool != null) {
                int ext = pos + headerSize;
                String name = pool.get(u32(xml, ext + 4));
                if ("application".equals(name)) {
                    int attrStart = ext + u16(xml, ext + 8);
                    int attrSize = u16(xml, ext + 10);
                    int attrCount = u16(xml, ext + 12);
                    for (int i = 0; i < attrCount; i++) {
                        int a = attrStart + i * attrSize;
                        int nameIndex = u32(xml, a + 4);
                        int resId = resMap != null && nameIndex < resMap.length ? resMap[nameIndex] : 0;
                        int dataType = xml[a + 15] & 0xff;
                        int data = u32(xml, a + 16);
                        boolean wanted = resId == ATTR_ICON || resId == ATTR_ROUND_ICON
                                || "icon".equals(pool.get(nameIndex))
                                || "roundIcon".equals(pool.get(nameIndex));
                        if (wanted && dataType == TYPE_REFERENCE && data != 0 && !ids.contains(data)) {
                            ids.add(data);
                        }
                    }
                }
            }
            pos += chunkSize;
        }
        return ids;
    }

    // -------------------------------------------------------------------- resources

    /** Every file path this resource id resolves to, across all configurations. */
    private static List<String> tableStrings(byte[] arsc, int resId) {
        List<String> out = new ArrayList<>();
        if (arsc == null || arsc.length < 12 || u16(arsc, 0) != RES_TABLE_TYPE) {
            return out;
        }
        int headerSize = u16(arsc, 2);
        int end = Math.min(arsc.length, u32(arsc, 4));
        StringPool global = null;
        int pos = headerSize;
        while (pos + 8 <= end) {
            int chunkType = u16(arsc, pos);
            int chunkHeader = u16(arsc, pos + 2);
            int chunkSize = u32(arsc, pos + 4);
            if (chunkSize <= 0 || pos + chunkSize > end) {
                break;
            }
            if (chunkType == RES_STRING_POOL_TYPE) {
                global = StringPool.parse(arsc, pos);
            } else if (chunkType == RES_TABLE_PACKAGE_TYPE) {
                collectFromPackage(arsc, pos, chunkHeader, chunkSize, resId, global, out);
            }
            pos += chunkSize;
        }
        return out;
    }

    /** Follows a value that is a plain @reference, so icon -> drawable chains resolve. */
    private static int tableReference(byte[] arsc, int resId) {
        int[] found = new int[1];
        if (arsc == null || arsc.length < 12 || u16(arsc, 0) != RES_TABLE_TYPE) {
            return 0;
        }
        int headerSize = u16(arsc, 2);
        int end = Math.min(arsc.length, u32(arsc, 4));
        int pos = headerSize;
        while (pos + 8 <= end) {
            int chunkType = u16(arsc, pos);
            int chunkHeader = u16(arsc, pos + 2);
            int chunkSize = u32(arsc, pos + 4);
            if (chunkSize <= 0 || pos + chunkSize > end) {
                break;
            }
            if (chunkType == RES_TABLE_PACKAGE_TYPE) {
                collectReference(arsc, pos, chunkHeader, chunkSize, resId, found);
            }
            pos += chunkSize;
        }
        return found[0];
    }

    private static void collectReference(byte[] arsc, int start, int headerSize, int chunkSize,
                                         int resId, int[] found) {
        int packageId = u32(arsc, start + 8);
        int wantPackage = (resId >>> 24) & 0xff;
        if (wantPackage != 0 && packageId != wantPackage) {
            return;
        }
        int wantType = (resId >>> 16) & 0xff;
        int wantEntry = resId & 0xffff;
        int pos = start + headerSize;
        int end = start + chunkSize;
        while (pos + 8 <= end && found[0] == 0) {
            int chunkType = u16(arsc, pos);
            int chunkHeader = u16(arsc, pos + 2);
            int size = u32(arsc, pos + 4);
            if (size <= 0 || pos + size > end) {
                break;
            }
            if (chunkType == RES_TABLE_TYPE_TYPE && (arsc[pos + 8] & 0xff) == wantType) {
                int offset = entryOffset(arsc, pos, chunkHeader, arsc[pos + 9] & 0xff, wantEntry);
                if (offset >= 0) {
                    int entry = pos + u32(arsc, pos + 16) + offset;
                    if (entry + 8 < arsc.length) {
                        int entrySize = u16(arsc, entry);
                        int value = entry + entrySize;
                        if (value + 8 < arsc.length && (arsc[value + 3] & 0xff) == TYPE_REFERENCE) {
                            found[0] = u32(arsc, value + 4);
                        }
                    }
                }
            }
            pos += size;
        }
    }

    private static int entryOffset(byte[] arsc, int chunkStart, int headerSize, int flags,
                                   int wantEntry) {
        int entryCount = u32(arsc, chunkStart + 12);
        if (entryCount < 0 || entryCount > 500000) {
            return -1;
        }
        int offsetsAt = chunkStart + headerSize;
        if ((flags & 0x01) != 0) {
            for (int i = 0; i < entryCount; i++) {
                int p = offsetsAt + i * 4;
                if (u16(arsc, p) == wantEntry) {
                    return u16(arsc, p + 2) * 4;
                }
            }
            return -1;
        }
        if (wantEntry >= entryCount) {
            return -1;
        }
        int raw = (flags & 0x02) != 0 ? u16(arsc, offsetsAt + wantEntry * 2)
                : u32(arsc, offsetsAt + wantEntry * 4);
        boolean missing = (flags & 0x02) != 0 ? raw == 0xffff : raw == 0xffffffffL;
        if (missing) {
            return -1;
        }
        return (flags & 0x02) != 0 ? raw * 4 : raw;
    }

    private static void collectFromPackage(byte[] arsc, int start, int headerSize, int chunkSize,
                                           int resId, StringPool global, List<String> out) {
        if (global == null) {
            return;
        }
        int packageId = u32(arsc, start + 8);
        int wantPackage = (resId >>> 24) & 0xff;
        if (wantPackage != 0 && packageId != wantPackage) {
            return;
        }
        int wantType = (resId >>> 16) & 0xff;
        int wantEntry = resId & 0xffff;

        int pos = start + headerSize;
        int end = start + chunkSize;
        while (pos + 8 <= end) {
            int chunkType = u16(arsc, pos);
            int chunkHeader = u16(arsc, pos + 2);
            int size = u32(arsc, pos + 4);
            if (size <= 0 || pos + size > end) {
                break;
            }
            if (chunkType == RES_TABLE_TYPE_TYPE) {
                int typeId = arsc[pos + 8] & 0xff;
                int flags = arsc[pos + 9] & 0xff;
                if (typeId == wantType) {
                    String path = entryString(arsc, pos, chunkHeader, flags, wantEntry, global);
                    if (path != null && !out.contains(path)) {
                        out.add(path);
                    }
                }
            }
            pos += size;
        }
    }

    private static String entryString(byte[] arsc, int chunkStart, int headerSize, int flags,
                                      int wantEntry, StringPool global) {
        int offset = entryOffset(arsc, chunkStart, headerSize, flags, wantEntry);
        if (offset < 0) {
            return null;
        }
        int entry = chunkStart + u32(arsc, chunkStart + 16) + offset;
        if (entry + 8 > arsc.length) {
            return null;
        }
        int entrySize = u16(arsc, entry);
        int entryFlags = u16(arsc, entry + 2);
        if ((entryFlags & 0x0008) != 0) {     // COMPLEX (bag), not a plain value
            return null;
        }
        int value = entry + entrySize;
        if (value + 8 > arsc.length) {
            return null;
        }
        int dataType = arsc[value + 3] & 0xff;
        int data = u32(arsc, value + 4);
        if (dataType != TYPE_STRING) {
            return null;
        }
        return global.get(data);
    }

    // ------------------------------------------------------------------ name sweep

    /** Fallback: pick png/webp names that look like a launcher icon. */
    private static List<String> byName(ZipFile zf) {
        List<String> out = new ArrayList<>();
        Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            if (e.isDirectory()) {
                continue;
            }
            String n = lower(e.getName());
            if (!n.startsWith("res/")) {
                continue;
            }
            if (!(n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".jpg"))) {
                continue;
            }
            String base = n.substring(n.lastIndexOf('/') + 1);
            if (base.contains("background") || base.contains("foreground")) {
                continue;
            }
            if (base.contains("ic_launcher") || base.startsWith("app_icon")
                    || base.startsWith("ic_app") || base.startsWith("icon")) {
                out.add(e.getName());
            }
        }
        return out;
    }

    private static void sortBySize(ZipFile zf, List<String> paths) {
        final ZipFile zip = zf;
        Collections.sort(paths, new java.util.Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                ZipEntry ea = zip.getEntry(a);
                ZipEntry eb = zip.getEntry(b);
                long sa = ea == null ? 0 : ea.getSize();
                long sb = eb == null ? 0 : eb.getSize();
                // same artwork, higher density first
                return Long.compare(sb, sa);
            }
        });
    }

    // ------------------------------------------------------------------- helpers

    private static byte[] readEntry(ZipFile zf, String name, int cap) {
        InputStream in = null;
        try {
            ZipEntry e = zf.getEntry(name);
            if (e == null) {
                return null;
            }
            in = zf.getInputStream(e);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > cap) {
                    break;
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    private static int u16(byte[] b, int i) {
        if (i + 2 > b.length) {
            return 0;
        }
        return (b[i] & 0xff) | ((b[i + 1] & 0xff) << 8);
    }

    private static int u32(byte[] b, int i) {
        if (i + 4 > b.length) {
            return 0;
        }
        return (b[i] & 0xff) | ((b[i + 1] & 0xff) << 8)
                | ((b[i + 2] & 0xff) << 16) | ((b[i + 3] & 0xff) << 24);
    }

    /** Minimal ResStringPool, enough for attribute names and file paths. */
    private static final class StringPool {
        private final byte[] data;
        private final int chunkStart;
        private final int count;
        private final boolean utf8;
        private final int stringsStart;
        private final int headerSize;

        private StringPool(byte[] data, int chunkStart, int count, boolean utf8,
                           int stringsStart, int headerSize) {
            this.data = data;
            this.chunkStart = chunkStart;
            this.count = count;
            this.utf8 = utf8;
            this.stringsStart = stringsStart;
            this.headerSize = headerSize;
        }

        static StringPool parse(byte[] b, int chunkStart) {
            try {
                int headerSize = u16(b, chunkStart + 2);
                int count = u32(b, chunkStart + 8);
                int flags = u32(b, chunkStart + 16);
                int stringsStart = u32(b, chunkStart + 20);
                if (headerSize < 28 || count < 0 || count > 500000) {
                    return null;
                }
                return new StringPool(b, chunkStart, count, (flags & 0x100) != 0,
                        stringsStart, headerSize);
            } catch (Throwable t) {
                return null;
            }
        }

        String get(int index) {
            if (index < 0 || index >= count) {
                return null;
            }
            try {
                int offset = u32(data, chunkStart + headerSize + index * 4);
                int p = chunkStart + stringsStart + offset;
                if (utf8) {
                    // [u8 charLen][u8 byteLen][bytes][0]; either length may use 2 bytes
                    p = skipLen8(p);
                    int[] r = len8(p);
                    int byteLen = r[0];
                    p = r[1];
                    return new String(data, p, byteLen, "UTF-8");
                }
                int len = u16(data, p);
                p += 2;
                if ((len & 0x8000) != 0) {
                    len = ((len & 0x7fff) << 16) | u16(data, p);
                    p += 2;
                }
                return new String(data, p, len * 2, "UTF-16LE");
            } catch (Throwable t) {
                return null;
            }
        }

        private int skipLen8(int p) {
            return (data[p] & 0x80) != 0 ? p + 2 : p + 1;
        }

        private int[] len8(int p) {
            int first = data[p] & 0xff;
            if ((first & 0x80) != 0) {
                return new int[]{((first & 0x7f) << 8) | (data[p + 1] & 0xff), p + 2};
            }
            return new int[]{first, p + 1};
        }
    }
}
