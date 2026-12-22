package com.sevenzip.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Storage Access Framework helpers.
 *
 * The list screen treats a granted {@code content://} folder exactly like a directory: same adapter,
 * same toolbar, same delete / extract / add commands. Only the plumbing differs, because SAF needs
 * document ids instead of paths. 7-Zip itself still works on real files, so anything that has to go
 * through the engine is staged in the app cache first.
 */
final class Saf {

    private Saf() {
    }

    static Uri docUri(Uri tree, String docId) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, docId);
    }

    static String rootId(Uri tree) {
        try {
            return DocumentsContract.getTreeDocumentId(tree);
        } catch (Exception e) {
            return null;
        }
    }

    static List<Item> list(ContentResolver cr, Uri tree, String docId) {
        List<Item> out = new ArrayList<>();
        Cursor c = null;
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            c = cr.query(children, new String[]{
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE,
                    Document.COLUMN_SIZE,
                    Document.COLUMN_LAST_MODIFIED
            }, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String name = c.getString(1) == null ? "?" : c.getString(1);
                    String mime = c.getString(2);
                    boolean dir = Document.MIME_TYPE_DIR.equals(mime);
                    long size = c.isNull(3) ? 0 : c.getLong(3);
                    long modified = c.isNull(4) ? 0 : c.getLong(4);
                    out.add(Item.fromSaf(id, name, dir, size, modified));
                }
            }
        } catch (Exception ignored) {
            // handled by the caller as an empty listing
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return out;
    }

    /** 按显示名在 parent 下找子目录，返回 document id；找不到返回 null。 */
    static String findChild(ContentResolver cr, Uri tree, String parentId, String name) {
        Cursor c = null;
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
            c = cr.query(children, new String[]{
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE
            }, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String n = c.getString(1);
                    if (name.equals(n) && Document.MIME_TYPE_DIR.equals(c.getString(2))) {
                        return c.getString(0);
                    }
                }
            }
        } catch (Exception ignored) {
            // treat as "not found"
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return null;
    }

    static String nameOf(ContentResolver cr, Uri doc) {
        Cursor c = null;
        try {
            c = cr.query(doc, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) {
                    return n;
                }
            }
        } catch (Exception ignored) {
            // fall through
        } finally {
            if (c != null) {
                c.close();
            }
        }
        String seg = doc.getLastPathSegment();
        int slash = seg == null ? -1 : seg.lastIndexOf('/');
        return slash >= 0 ? seg.substring(slash + 1) : "file";
    }

    static String mimeOf(ContentResolver cr, Uri doc) {
        Cursor c = null;
        try {
            c = cr.query(doc, new String[]{Document.COLUMN_MIME_TYPE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Exception ignored) {
            // treated as a plain file
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return "application/octet-stream";
    }

    static Uri createDir(ContentResolver cr, Uri parent, String name) {
        try {
            return DocumentsContract.createDocument(cr, parent, Document.MIME_TYPE_DIR, name);
        } catch (Exception e) {
            return null;
        }
    }

    /** Same as {@link #delete} but keeps the reason so the UI can explain a refusal. */
    static void deleteOrThrow(ContentResolver cr, Uri doc) throws Exception {
        try {
            if (!DocumentsContract.deleteDocument(cr, doc)) {
                throw new Exception("系统拒绝删除（该目录不支持删除或文件受保护）");
            }
        } catch (SecurityException e) {
            throw new SecurityException("授权已失效，请重新授权这张存储卡");
        } catch (java.io.FileNotFoundException e) {
            throw new Exception("文件已经不存在");
        }
    }

    static boolean delete(ContentResolver cr, Uri doc) {
        try {
            return DocumentsContract.deleteDocument(cr, doc);
        } catch (Exception e) {
            return false;
        }
    }

    /** Copies a document (recursively when it is a folder) into a real directory. */
    static void copyDocToDir(ContentResolver cr, Uri tree, String docId, File destDir) throws IOException {
        Uri doc = docUri(tree, docId);
        String name = nameOf(cr, doc);
        if (Document.MIME_TYPE_DIR.equals(mimeOf(cr, doc))) {
            File dir = new File(destDir, name);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建 " + dir.getAbsolutePath());
            }
            for (String child : childIds(cr, tree, docId)) {
                copyDocToDir(cr, tree, child, dir);
            }
            return;
        }
        copyDocToFile(cr, doc, new File(destDir, name));
    }

    /** Copies one document into {@code destDir} and returns the created file. */
    static File stage(ContentResolver cr, Uri tree, Item it, File destDir) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("无法创建缓存目录");
        }
        File target = new File(destDir, it.name);
        if (it.dir) {
            copyDocToDir(cr, tree, it.docId, destDir);
        } else {
            copyDocToFile(cr, docUri(tree, it.docId), target);
        }
        return target;
    }

    static List<String> childIds(ContentResolver cr, Uri tree, String docId) {
        List<String> ids = new ArrayList<>();
        Cursor c = null;
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            c = cr.query(children, new String[]{Document.COLUMN_DOCUMENT_ID}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    ids.add(c.getString(0));
                }
            }
        } catch (Exception ignored) {
            // empty
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return ids;
    }

    static void copyDocToFile(ContentResolver cr, Uri doc, File out) throws IOException {
        InputStream in = cr.openInputStream(doc);
        if (in == null) {
            throw new IOException("无法读取 " + nameOf(cr, doc));
        }
        OutputStream os = new FileOutputStream(out);
        try {
            pipe(in, os);
        } finally {
            closeQuietly(in);
            closeQuietly(os);
        }
    }

    static void copyFileInto(ContentResolver cr, Uri parentDoc, File src) throws IOException {
        Uri child = DocumentsContract.createDocument(cr, parentDoc, guessMime(src.getName()), src.getName());
        if (child == null) {
            throw new IOException("系统拒绝创建 " + src.getName());
        }
        InputStream in = new FileInputStream(src);
        OutputStream out = cr.openOutputStream(child, "w");
        try {
            pipe(in, out);
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    static void copyDirInto(ContentResolver cr, Uri parentDoc, File dir) throws IOException {
        Uri child = DocumentsContract.createDocument(cr, parentDoc, Document.MIME_TYPE_DIR, dir.getName());
        if (child == null) {
            throw new IOException("系统拒绝创建文件夹 " + dir.getName());
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                copyDirInto(cr, child, f);
            } else {
                copyFileInto(cr, child, f);
            }
        }
    }

    static void copyTreeInto(ContentResolver cr, Uri parentDoc, File dir) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                copyDirInto(cr, parentDoc, f);
            } else {
                copyFileInto(cr, parentDoc, f);
            }
        }
    }

    static String guessMime(String name) {
        String e = Item.extOf(name);
        switch (e) {
            case "7z": return "application/x-7z-compressed";
            case "zip": return "application/zip";
            case "rar": return "application/vnd.rar";
            case "tar": return "application/x-tar";
            case "gz": return "application/gzip";
            case "bz2": return "application/x-bzip2";
            case "xz": return "application/x-xz";
            case "txt": return "text/plain";
            case "apk": return "application/vnd.android.package-archive";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "mp4": return "video/mp4";
            default: return "application/octet-stream";
        }
    }

    static void pipe(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        out.flush();
    }

    static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    static void deleteTree(File f) {
        if (f == null) {
            return;
        }
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteTree(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
