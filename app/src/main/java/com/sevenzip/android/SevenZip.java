package com.sevenzip.android;

import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * High level wrapper around the 7-Zip console engine: builds command lines the
 * same way the 7zz CLI does, streams the live output, and parses "-slt" listings.
 */
public final class SevenZip {

    public static final int EXIT_OK = 0;
    public static final int EXIT_WARNING = 1;
    public static final int EXIT_FATAL = 2;

    private static final String UTF8 = "-sccUTF-8";
    private static final String PROGRESS = "-bsp1";
    private static final String VERBOSE = "-bb1";

    private SevenZip() {
    }

    // ---------------------------------------------------------------- jobs

    public interface Listener {
        void onLine(String line);

        void onProgress(int percent, String currentFile);

        void onDone(int exitCode, String fullLog);
    }

    /** One 7-Zip invocation. All callbacks are delivered on the main thread. */
    public static final class Job implements Sz.OutputCallback {

        private final String[] args;
        private final Listener listener;
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final StringBuilder log = new StringBuilder(16384);

        private volatile boolean cancelled;
        private int lastPercent = -1;
        private String current = "";

        public Job(String[] args, Listener listener) {
            this.args = args;
            this.listener = listener;
        }

        private boolean quietLines;

        /** When true, output lines are only collected, never posted to the UI. */
        public Job setQuietLines(boolean quiet) {
            this.quietLines = quiet;
            return this;
        }

        public void start() {
            final Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    final int code = Sz.run(args, Job.this);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            listener.onDone(code, log.toString());
                        }
                    });
                }
            }, "7zip-job");
            t.setDaemon(true);
            t.start();
        }

        public void cancel() {
            cancelled = true;
            Sz.cancel();
        }

        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void onOutput(byte[] chunk) {
            final String s = new String(chunk, StandardCharsets.UTF_8);
            final int p = parsePercent(s);
            if (p >= 0) {
                if (p != lastPercent) {
                    lastPercent = p;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            listener.onProgress(p, current);
                        }
                    });
                }
                return;
            }

            final String line = s.trim();
            if (line.startsWith("+ ") || line.startsWith("- ") || line.startsWith("U ")) {
                current = line.substring(2).trim();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onProgress(lastPercent, current);
                    }
                });
                return;
            }
            if (line.isEmpty()) {
                return;
            }
            synchronized (log) {
                if (log.length() < 32_000_000) {
                    log.append(line).append('\n');
                }
            }
            if (!quietLines) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onLine(line);
                    }
                });
            }
        }
    }

    private static int parsePercent(String s) {
        int i = 0;
        final int n = s.length();
        while (i < n && s.charAt(i) == ' ') {
            i++;
        }
        final int start = i;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        if (i > start && i < n && s.charAt(i) == '%') {
            try {
                return Integer.parseInt(s.substring(start, i));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------ commands

    private static List<String> base(String command) {
        List<String> a = new ArrayList<>();
        a.add(command);
        return a;
    }

    public static String[] list(String archive, String password) {
        List<String> a = base("l");
        a.add(archive);
        a.add("-slt");
        a.add(UTF8);
        if (password != null && !password.isEmpty()) {
            a.add("-p" + password);
        }
        return a.toArray(new String[0]);
    }

    public static String[] test(String archive, String password) {
        List<String> a = base("t");
        a.add(archive);
        a.add(PROGRESS);
        a.add(VERBOSE);
        a.add(UTF8);
        if (password != null && !password.isEmpty()) {
            a.add("-p" + password);
        }
        return a.toArray(new String[0]);
    }

    /**
     * @param entries names inside the archive to extract, or null / empty for all
     */
    public static String[] extract(String archive, File dest, int overwrite,
                                   String password, List<String> entries) {
        List<String> a = base("x");
        a.add(archive);
        a.add("-o" + dest.getAbsolutePath());
        a.add("-y");
        a.add(overwrite == 1 ? "-aos" : overwrite == 2 ? "-aou" : "-aoa");
        a.add(PROGRESS);
        a.add(VERBOSE);
        a.add(UTF8);
        if (password != null && !password.isEmpty()) {
            a.add("-p" + password);
        }
        if (entries != null) {
            a.addAll(entries);
        }
        return a.toArray(new String[0]);
    }

    /** @param threads 0 == let 7-Zip decide */
    public static String[] add(String archive, String type, int level, String password,
                               boolean encryptNames, String volume, int threads,
                               List<String> sources) {
        List<String> a = base("a");
        a.add(archive);
        for (String s : sources) {
            a.add(s);
        }
        if (type != null && !type.isEmpty()) {
            a.add("-t" + type);
        }
        a.add("-mx=" + level);
        a.add(PROGRESS);
        a.add(VERBOSE);
        a.add(UTF8);
        if (threads > 0) {
            a.add("-mmt=" + threads);
        }
        if (password != null && !password.isEmpty()) {
            a.add("-p" + password);
            if (encryptNames && "7z".equals(type)) {
                a.add("-mhe=on");
            }
        }
        if (volume != null && !volume.trim().isEmpty()) {
            a.add("-v" + volume.trim());
        }
        return a.toArray(new String[0]);
    }

    /** 7-Zip's "h" command: CRC32 + SHA-256 for a file or a whole folder tree. */
    public static String[] hash(String path) {
        List<String> a = base("h");
        a.add(path);
        a.add("-scrcCRC32");
        a.add("-scrcSHA256");
        a.add(UTF8);
        return a.toArray(new String[0]);
    }

    /** Renames a single entry inside an existing archive ("rn"). */
    public static String[] rename(String archive, String entry, String newName, String password) {
        List<String> a = base("rn");
        a.add(archive);
        a.add(entry);
        a.add(newName);
        a.add("-y");
        a.add(UTF8);
        if (password != null && !password.isEmpty()) {
            a.add("-p" + password);
        }
        return a.toArray(new String[0]);
    }

    public static String[] info() {
        return new String[]{"i", UTF8};
    }

    /** Deletes entries from an existing archive (7-Zip's "d" command). */
    public static String[] remove(String archive, List<String> entries) {
        List<String> a = base("d");
        a.add(archive);
        a.addAll(entries);
        a.add("-y");
        a.add(UTF8);
        return a.toArray(new String[0]);
    }

    /** Maps a UI format id to the 7-Zip -t switch value. */
    public static String typeOf(String format) {
        switch (format) {
            case "gz": return "gzip";
            case "bz2": return "bzip2";
            case "tar.gz": return "gzip";
            case "tar.xz": return "xz";
            case "tar.bz2": return "bzip2";
            default: return format;
        }
    }

    // ------------------------------------------------------------- parsing

    public static final class ArchiveInfo {
        public String path = "";
        public String type = "";
        public String method = "";
        public String solid = "";
        public long physicalSize = -1;
        public long headersSize = -1;
        public final List<Item> items = new ArrayList<>();

        public long totalSize() {
            long t = 0;
            for (Item i : items) {
                t += i.size;
            }
            return t;
        }
    }

    /**
     * Parses the output of {@code 7z l -slt}.
     *
     * 注意：JNI 侧按行回调时会把空行丢掉（flushLine 只发非空行），所以这里不能靠空行分块，
     * 而是在遇到下一个 "Path = " 且当前块已经是条目时切块。
     */
    public static ArchiveInfo parseList(String text) {
        ArchiveInfo info = new ArchiveInfo();
        String[] lines = text.split("\r?\n");
        Map<String, String> block = new LinkedHashMap<>();
        boolean itemsStarted = false;

        for (int i = 0; i <= lines.length; i++) {
            String line = i < lines.length ? lines[i] : "";
            if (line.trim().equals("----------")) {
                flushBlock(info, block, itemsStarted);
                block.clear();
                itemsStarted = true;
                continue;
            }
            if (line.trim().isEmpty()) {
                flushBlock(info, block, itemsStarted);
                block.clear();
                continue;
            }
            int eq = line.indexOf(" = ");
            if (eq > 0) {
                String k = line.substring(0, eq).trim();
                if ("Path".equals(k) && !block.isEmpty()
                        && (isItemBlock(block) || block.containsKey("Type"))) {
                    flushBlock(info, block, itemsStarted);
                    block.clear();
                }
                if (!block.containsKey(k)) {
                    block.put(k, line.substring(eq + 3));
                }
            }
        }
        flushBlock(info, block, itemsStarted);

        Collections.sort(info.items, new java.util.Comparator<Item>() {
            @Override
            public int compare(Item a, Item b) {
                return a.fullPath.compareToIgnoreCase(b.fullPath);
            }
        });
        return info;
    }

    /** 条目块才有的键；压缩包头块只有 Type / Physical Size 等。 */
    private static boolean isItemBlock(Map<String, String> b) {
        return b.containsKey("Size") || b.containsKey("Folder") || b.containsKey("Attributes")
                || b.containsKey("Packed Size") || b.containsKey("CRC");
    }

    private static void flushBlock(ArchiveInfo info, Map<String, String> b, boolean itemsStarted) {
        if (b.isEmpty()) {
            return;
        }
        if (!itemsStarted && b.containsKey("Type")) {
            flushArchiveBlock(info, b);
            return;
        }
        Item it = toItem(b);
        if (it != null) {
            info.items.add(it);
        }
    }

    private static void flushArchiveBlock(ArchiveInfo info, Map<String, String> b) {
        if (b.isEmpty()) {
            return;
        }
        String type = b.get("Type");
        if (type == null) {
            return;
        }
        info.type = type;
        if (b.get("Path") != null) {
            info.path = b.get("Path");
        }
        if (b.get("Method") != null) {
            info.method = b.get("Method");
        }
        if (b.get("Solid") != null) {
            info.solid = b.get("Solid");
        }
        info.physicalSize = num(b.get("Physical Size"), -1);
        info.headersSize = num(b.get("Headers Size"), -1);
    }

    private static Item toItem(Map<String, String> b) {
        String path = b.get("Path");
        if (path == null) {
            return null;
        }
        String attrs = b.get("Attributes");
        boolean dir = "+".equals(b.get("Folder"))
                || (attrs != null && attrs.length() > 0 && attrs.charAt(0) == 'D');
        boolean enc = "+".equals(b.get("Encrypted"));
        return Item.entry(path, dir,
                num(b.get("Size"), 0),
                num(b.get("Packed Size"), -1),
                date(b.get("Modified")),
                b.get("Method"),
                b.get("CRC"),
                attrs,
                enc);
    }

    private static long num(String s, long def) {
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long date(String s) {
        if (s == null || s.length() < 19) {
            return 0;
        }
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            Date d = f.parse(s.substring(0, 19));
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Turns the most common English status lines into Chinese. */
    public static String localize(String text) {
        if (text == null) {
            return "";
        }
        String s = text.trim();
        if (s.contains("Everything is Ok")) {
            return "操作成功";
        }
        if (s.contains("Wrong password")) {
            return "密码错误";
        }
        if (s.contains("Can not open the file as archive")
                || s.contains("Cannot open the file as archive")) {
            return "该文件不是有效的压缩包";
        }
        if (s.contains("is not supported archive")) {
            return "不支持的压缩包格式";
        }
        if (s.contains("Data Error")) {
            return "数据错误（可能已损坏）";
        }
        if (s.contains("No files to process")) {
            return "没有可处理的文件";
        }
        if (s.contains("The system cannot find the file specified")
                || s.contains("Cannot find archive")) {
            return "找不到文件或压缩包";
        }
        if (s.contains("Break signaled")) {
            return "已取消";
        }
        if (s.contains("Access is denied") || s.contains("Permission denied")) {
            return "没有访问权限";
        }
        if (s.contains("There is not enough space")) {
            return "存储空间不足";
        }
        return s;
    }
}
