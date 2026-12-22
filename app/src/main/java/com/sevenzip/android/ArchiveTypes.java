package com.sevenzip.android;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Extensions that the bundled 7-Zip engine can open, and the icon to use. */
public final class ArchiveTypes {

    private static final Set<String> ARCHIVES = new HashSet<>(Arrays.asList(
            // archives
            "7z", "zip", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz",
            "z", "zst", "lzma", "lz", "arj", "lzh", "lha", "cab", "iso", "wim", "swm",
            "ar", "cpio", "cramfs", "deb", "rpm", "squashfs", "xar", "dmg", "apfs",
            // disk images / firmware containers 7-Zip can browse
            "vhd", "vhdx", "vdi", "vmdk", "qcow", "qcow2", "hfs", "fat", "img",
            "ntfs", "mbr", "gpt", "udf", "sfs", "apm", "elf", "macho", "pe", "mub",
            "chm", "nsis", "msi", "flv", "swf", "sparse", "ext", "ext2", "ext3", "ext4"
    ));

    private ArchiveTypes() {
    }

    public static boolean isArchive(String ext) {
        return ext != null && ARCHIVES.contains(ext.toLowerCase(Locale.ROOT));
    }

    /** Icon resource name for a format, e.g. "ic_arc_7z"; null when unknown. */
    public static String iconName(String ext) {
        if (ext == null || ext.isEmpty()) {
            return null;
        }
        String e = ext.toLowerCase(Locale.ROOT);
        switch (e) {
            case "tgz": e = "gz"; break;
            case "tbz": case "tbz2": e = "bz2"; break;
            case "txz": e = "xz"; break;
            case "lz": case "lha": e = "lzh"; break;
            case "swm": e = "wim"; break;
            case "img": case "vdi": case "vmdk": case "qcow": case "qcow2": case "vhdx": e = "vhd"; break;
            case "ext": case "ext2": case "ext3": case "ext4": e = "ntfs"; break;
            default: break;
        }
        if (!ArchiveTypes.isArchive(e) && !e.equals("split")) {
            return null;
        }
        return "ic_arc_" + e;
    }
}
