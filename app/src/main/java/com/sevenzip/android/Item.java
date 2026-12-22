package com.sevenzip.android;

import java.io.File;
import java.util.Locale;

/** One row: a file on disk, or an entry inside an archive. */
public final class Item {

    public String name;          // what is shown in the list
    public String fullPath;      // absolute path, or path inside the archive
    public boolean dir;
    public long size;
    public long packedSize = -1;
    public long modified;
    public String method;
    public String crc;
    public String attributes;
    public boolean encrypted;
    public String ext = "";      // lowercase extension without the dot
    public String docId;         // SAF document id, null for real paths
    public boolean saf;          // entry lives behind a content:// tree

    public static Item fromFile(File f) {
        Item it = new Item();
        it.name = f.getName();
        it.fullPath = f.getAbsolutePath();
        it.dir = f.isDirectory();
        it.size = it.dir ? 0 : f.length();
        it.modified = f.lastModified();
        it.ext = extOf(it.name);
        return it;
    }

    /** One row inside a folder granted through the Storage Access Framework. */
    public static Item fromSaf(String docId, String name, boolean dir, long size, long modified) {
        Item it = new Item();
        it.docId = docId;
        it.saf = true;
        it.name = name;
        it.fullPath = docId;
        it.dir = dir;
        it.size = dir ? 0 : size;
        it.modified = modified;
        it.ext = dir ? "" : extOf(name);
        return it;
    }

    public static Item entry(String path, boolean dir, long size, long packed,
                             long modified, String method, String crc,
                             String attributes, boolean encrypted) {
        Item it = new Item();
        it.fullPath = path;
        it.dir = dir;
        it.size = size;
        it.packedSize = packed;
        it.modified = modified;
        it.method = method;
        it.crc = crc;
        it.attributes = attributes;
        it.encrypted = encrypted;
        String n = path;
        while (n.endsWith("/")) {
            n = n.substring(0, n.length() - 1);
        }
        int slash = n.lastIndexOf('/');
        it.name = slash >= 0 ? n.substring(slash + 1) : n;
        it.ext = dir ? "" : extOf(it.name);
        return it;
    }

    public static String extOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public boolean isArchive() {
        return !dir && ArchiveTypes.isArchive(ext);
    }

    /** Anything 7-Zip can open as a container: the known formats plus .apk (a plain zip). */
    public boolean isContainer() {
        return !dir && (ArchiveTypes.isArchive(ext) || "apk".equals(ext));
    }
}
