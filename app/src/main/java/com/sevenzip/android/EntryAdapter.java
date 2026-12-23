package com.sevenzip.android;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.List;
import java.util.Set;

/** List adapter for both the file system and the inside of an archive. */
public class EntryAdapter extends BaseAdapter {

    private final Context ctx;
    private final List<Item> data;
    private final Set<String> selected;
    private final boolean archiveMode;
    /** 返回上一层后短暂高亮的条目路径（null 表示没有）。 */
    private String highlightPath;

    /** Real launcher icons read out of .apk files, keyed by path + mtime + size. */
    private final LruCache<String, Drawable> apkIcons = new LruCache<>(96);

    /** Parsing an apk costs tens of milliseconds - never do it on the UI thread. */
    private static final java.util.concurrent.ExecutorService ICON_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Set<String> loading = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    /** Keys that yielded nothing - don't parse the same broken apk again on every scroll pass. */
    private final Set<String> failed = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    public EntryAdapter(Context ctx, List<Item> data, Set<String> selected, boolean archiveMode) {
        this.ctx = ctx;
        this.data = data;
        this.selected = selected;
        this.archiveMode = archiveMode;
    }

    /** 只高亮一条，传 null 清除；返回上一层时用来标出「你是从这个文件夹出来的」。 */
    public void setHighlight(String path) {
        if ((path == null && highlightPath == null) || (path != null && path.equals(highlightPath))) {
            return;
        }
        highlightPath = path;
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return data.size();
    }

    @Override
    public Item getItem(int position) {
        return data.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View v = convertView;
        if (v == null) {
            v = LayoutInflater.from(ctx).inflate(R.layout.item_entry, parent, false);
        }
        Item it = data.get(position);
        ImageView icon = (ImageView) v.findViewById(R.id.ivIcon);
        TextView name = (TextView) v.findViewById(R.id.tvName);
        TextView sub = (TextView) v.findViewById(R.id.tvSub);
        TextView size = (TextView) v.findViewById(R.id.tvSize);
        ImageView check = (ImageView) v.findViewById(R.id.ivCheck);

        if (!it.dir && "apk".equals(it.ext)) {
            bindApkIcon(it, icon);
        } else {
            icon.setTag(null);
            icon.setImageResource(iconOf(it));
        }
        name.setText(it.name);

        StringBuilder sb = new StringBuilder();
        if (archiveMode) {
            if (it.dir) {
                sb.append("文件夹");
            } else {
                if (it.method != null && !it.method.isEmpty()) {
                    sb.append(it.method);
                }
                if (it.crc != null && !it.crc.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append("  ·  ");
                    }
                    sb.append("CRC ").append(it.crc);
                }
                if (it.encrypted) {
                    if (sb.length() > 0) {
                        sb.append("  ·  ");
                    }
                    sb.append("🔒 加密");
                }
                if (sb.length() == 0) {
                    sb.append(Ui.date(it.modified));
                }
            }
            String parentPath = it.fullPath;
            int slash = parentPath.lastIndexOf('/');
            if (slash > 0) {
                sub.setText(parentPath.substring(0, slash));
            } else {
                sub.setText(sb.toString());
            }
        } else {
            sb.append(Ui.date(it.modified));
            sub.setText(sb.toString());
        }

        if (it.dir) {
            size.setText("");
        } else if (archiveMode && it.packedSize >= 0 && it.packedSize != it.size) {
            size.setText(Ui.size(it.size) + "\n" + Ui.size(it.packedSize));
        } else {
            size.setText(Ui.size(it.size));
        }

        boolean isSel = selected.contains(it.fullPath);
        check.setVisibility(isSel ? View.VISIBLE : View.GONE);
        int rowColor = Color.TRANSPARENT;
        if (isSel) {
            rowColor = ctx.getResources().getColor(R.color.row_selected, null);
        } else if (highlightPath != null && highlightPath.equals(it.fullPath)) {
            rowColor = ctx.getResources().getColor(R.color.row_located, null);
        }
        v.setBackgroundColor(rowColor);
        return v;
    }

    /** Shows the generic icon at once, then swaps in the real one when the worker is done. */
    private void bindApkIcon(final Item it, final ImageView view) {
        final String path = it.saf ? realPathOf(it.docId) : it.fullPath;
        final String key = keyOf(path);
        if (key == null) {
            view.setTag(null);
            view.setImageResource(R.drawable.ic_apk);
            return;
        }
        Drawable cached = apkIcons.get(key);
        if (cached != null) {
            view.setTag(null);
            view.setImageDrawable(cached);
            return;
        }
        view.setImageResource(R.drawable.ic_apk);
        view.setTag(key);
        if (failed.contains(key) || !loading.add(key)) {
            return;
        }
        ICON_POOL.execute(new Runnable() {
            @Override
            public void run() {
                final Drawable d = loadApkIcon(path);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        loading.remove(key);
                        if (d == null) {
                            failed.add(key);
                            return;
                        }
                        apkIcons.put(key, d);
                        if (key.equals(view.getTag())) {
                            view.setImageDrawable(d);
                        } else {
                            notifyDataSetChanged();
                        }
                    }
                });
            }
        });
    }

    private static String keyOf(String path) {
        if (path == null) {
            return null;
        }
        java.io.File f = new java.io.File(path);
        if (!f.isFile() || !f.canRead()) {
            return null;
        }
        return path + ":" + f.lastModified() + ":" + f.length();
    }

    /**
     * Reads the icon embedded in the APK itself; null when it is unreadable (or a SAF document).
     * Called from a worker thread only.
     */
    private Drawable loadApkIcon(String path) {
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            android.content.pm.PackageInfo pi =
                    pm.getPackageArchiveInfo(path, android.content.pm.PackageManager.GET_ACTIVITIES);
            if (pi != null && pi.applicationInfo != null) {
                pi.applicationInfo.sourceDir = path;
                pi.applicationInfo.publicSourceDir = path;
                Drawable d = pi.applicationInfo.loadIcon(pm);
                if (d != null) {
                    return d;
                }
            }
        } catch (Throwable ignored) {
            // broken or partially downloaded APK: try the archive itself
        }
        // getPackageArchiveInfo() answers null for packages this device cannot install
        // (other ABI, minSdk above the running release, newer signature scheme ...).
        // Their icon can still be read straight out of the archive.
        try {
            return archivedApkIcon(path);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Last resort: resolve android:icon through resources.arsc and decode that image. */
    private Drawable archivedApkIcon(String path) {
        try {
            java.util.List<String> entries = ApkIconReader.iconEntries(new java.io.File(path));
            for (int i = 0; i < Math.min(4, entries.size()); i++) {
                android.graphics.Bitmap bm = decodeZipEntry(path, entries.get(i));
                if (bm != null) {
                    return new android.graphics.drawable.BitmapDrawable(ctx.getResources(), bm);
                }
            }
        } catch (Throwable ignored) {
            // nothing usable inside: keep the generic icon
        }
        return null;
    }

    private static android.graphics.Bitmap decodeZipEntry(String apk, String entry) {
        java.util.zip.ZipFile zf = null;
        java.io.InputStream in = null;
        try {
            zf = new java.util.zip.ZipFile(apk);
            java.util.zip.ZipEntry e = zf.getEntry(entry);
            if (e == null) {
                return null;
            }
            in = zf.getInputStream(e);
            byte[] data = readCapped(in, 8 * 1024 * 1024);
            if (data == null || data.length == 0) {
                return null;
            }
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            int max = Math.max(o.outWidth, o.outHeight);
            while (max / sample > 176) {
                sample *= 2;
            }
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            if (zf != null) {
                try {
                    zf.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static byte[] readCapped(java.io.InputStream in, int cap) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (bos.size() + n > cap) {
                break;
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** Maps a SAF document id ("4A21-0000:Download/a.apk") to its ordinary file path. */
    private static String realPathOf(String docId) {
        if (docId == null) {
            return null;
        }
        int c = docId.indexOf(':');
        if (c <= 0 || c == docId.length() - 1) {
            return null;
        }
        String vol = docId.substring(0, c);
        String rel = docId.substring(c + 1);
        if (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if ("primary".equalsIgnoreCase(vol)) {
            return "/storage/emulated/0/" + rel;
        }
        return "/storage/" + vol + "/" + rel;
    }

    private int iconOf(Item it) {
        if (it.dir) {
            return R.drawable.ic_folder;
        }
        String n = ArchiveTypes.iconName(it.ext);
        if (n != null) {
            int id = ctx.getResources().getIdentifier(n, "drawable", ctx.getPackageName());
            if (id != 0) {
                return id;
            }
        }
        if (it.isArchive()) {
            return R.drawable.ic_archive;
        }
        return R.drawable.ic_file;
    }
}
