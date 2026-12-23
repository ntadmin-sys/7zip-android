package com.sevenzip.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.DocumentsContract;
import java.util.ArrayDeque;
import java.util.Deque;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 7-Zip for Android – file system / archive browser backed by the real 7-Zip
 * console engine (see {@link Sz}).
 */
public class MainActivity extends Activity {

    private static final String PREF = "sevenzip";
    private static final String K_PATH = "last_path";
    private static final String K_THREADS = "threads";
    private static final int REQ_PERM = 100;
    private static final int REQ_SAF_TREE = 101;
    private static final String K_SAF_TREE = "saf_tree";          // 旧版：单条授权
    private static final String K_SAF_NAME = "saf_tree_name";
    private static final String K_SAF_TREES = "saf_trees";        // 新版：每条一行 uri
    private static final String K_SAF_LAST = "saf_last";          // "<uuid>\t<相对路径>"

    private TextView tvPath, tvStatus, tvMode, tvSelectInfo, tvTitle, tvEmpty;
    private ListView list;
    private ProgressBar pbTop;
    private LinearLayout permBar, toolbarRow;
    private Spinner spVolume;
    private boolean volumeSpinnerBusy;
    private final List<Vol> vols = new ArrayList<>();
    private ImageButton btnMore;

    private File currentDir;
    private File archiveFile;                 // non-null => we are inside an archive
    private SevenZip.ArchiveInfo archiveInfo;
    /** 压缩包内当前目录前缀（"" = 根，其余以 / 结尾），用于虚拟目录导航。 */
    private String archiveDir = "";
    /** 顶层连按返回键的判定时间戳。 */
    private long lastBackAt;
    /** 每个位置上次停在哪一行：返回上一层后按此还原滚动，而不是跳回顶部。 */
    private final Map<String, Integer> scrollMemo = new HashMap<>();
    /** 下一次刷新列表后要定位到的条目名（刚离开的目录 / 压缩包）。 */
    private String locateName;
    private final List<Item> items = new ArrayList<>();
    private final LinkedHashSet<String> selected = new LinkedHashSet<>();
    private final Map<String, String> passwords = new HashMap<>();
    private boolean selecting;
    private EntryAdapter adapter;

    private boolean lastHadAccess = true;

    /** 非空时只显示名称包含该关键字的条目（文件系统与压缩包内通用）。 */
    private String activeFilter;
    /** 过滤条件生效的位置；换目录/换压缩包时过滤自动失效。 */
    private String filterScope;
    /** 过滤前的完整列表，供清除过滤 / 重新过滤使用。 */
    private final List<Item> baseItems = new ArrayList<>();
    /** 书签（绝对路径），持久化在 SharedPreferences。 */
    private static final String K_BOOKMARKS = "bookmarks";

    private AlertDialog jobDialog;
    private TextView jobTitleView, jobPercentView, jobFileView, jobLogView;
    private ProgressBar jobBar;
    private ScrollView jobScroll;
    private SevenZip.Job job;
    private boolean jobCancelled;
    private final StringBuilder jobLogBuffer = new StringBuilder();
    private int pendingPercent = -2;    // -2: nothing new, -1: indeterminate
    private String pendingFile;
    private boolean jobFlushPosted;

    /** Single coalesced repaint for the running job dialog. */
    private final Runnable jobFlush = new Runnable() {
        @Override
        public void run() {
            jobFlushPosted = false;
            if (jobBar != null && pendingPercent != -2) {
                if (pendingPercent >= 0) {
                    jobBar.setIndeterminate(false);
                    jobBar.setProgress(pendingPercent);
                    if (jobPercentView != null) {
                        jobPercentView.setText(pendingPercent + "%");
                    }
                }
                pendingPercent = -2;
            }
            if (jobFileView != null && pendingFile != null) {
                jobFileView.setText(pendingFile);
                pendingFile = null;
            }
            if (jobLogView != null) {
                String text;
                synchronized (jobLogBuffer) {
                    text = jobLogBuffer.toString();
                }
                jobLogView.setText(text);
                if (jobScroll != null) {
                    jobScroll.fullScroll(View.FOCUS_DOWN);
                }
            }
        }
    };

    private void scheduleJobFlush() {
        if (jobFlushPosted) {
            return;
        }
        jobFlushPosted = true;
        View anchor = jobLogView != null ? jobLogView : tvEmpty;
        if (anchor != null) {
            anchor.postDelayed(jobFlush, 150);
        } else {
            jobFlushPosted = false;
        }
    }

    // SAF (system granted folder) state: the list screen shows such a folder exactly like a directory
    private Uri safTree;
    /** 所有持久化授权的存储卡树，可同时有多张卡 / 多个目录。 */
    private final List<Uri> safTrees = new ArrayList<>();
    /** SAF 模式下相对授权根的路径（空串表示根）。 */
    private String safRel = "";
    /** 等待授权完成后自动进入的物理目录。 */
    private File pendingSafTarget;
    private String safDocId;
    private String safName = "";
    private boolean safMode;
    /** 跨卷切换前所在的位置：从内部存储跳到 SD 卡时记住内部目录，反之亦然。 */
    private Loc crossLoc;
    private boolean restoringLoc;

    private boolean keepScroll;      // keep the list where it was across a reload (delete / refresh)

    // clipboard / view options
    private static final String K_SORT = "sort_mode";
    private static final String K_HIDDEN = "show_hidden";
    private int sortMode;
    private boolean showHidden;
    private final List<Item> clip = new ArrayList<>();
    private boolean clipCut;
    private String clipLabel = "";
    private final Deque<String> safStack = new ArrayDeque<>();
    private final Deque<String> safNameStack = new ArrayDeque<>();
    private String[] pendingExport;
    private File tarTemp;

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // the path line was removed from the layout; the dropdown above the toolbar replaced it
        tvPath = null;
        tvStatus = findViewById(R.id.tvStatus);
        tvMode = findViewById(R.id.tvMode);
        tvSelectInfo = findViewById(R.id.tvSelectInfo);
        tvTitle = findViewById(R.id.tvTitle);
        tvEmpty = findViewById(R.id.tvEmpty);
        list = findViewById(R.id.list);
        pbTop = findViewById(R.id.pbTop);
        permBar = findViewById(R.id.permBar);
        toolbarRow = findViewById(R.id.toolbarRow);
        btnMore = findViewById(R.id.btnMore);

        // 记住每个目录停留的滚动位置，返回上一层时还原而不是回到顶部
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(android.widget.AbsListView v, int state) {
                if (state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_IDLE
                        && adapter != null) {
                    scrollMemo.put(locationKey(), v.getFirstVisiblePosition());
                }
            }

            @Override
            public void onScroll(android.widget.AbsListView v, int first, int visible, int total) {
            }
        });

        String start = getPreferences().getString(K_PATH, null);
        if (start == null) {
            start = Environment.getExternalStorageDirectory().getAbsolutePath();
        }
        currentDir = new File(start);
        if (!currentDir.exists()) {
            currentDir = Environment.getExternalStorageDirectory();
        }

        restoreSafGrant();

        spVolume = findViewById(R.id.spVolume);
        spVolume.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (volumeSpinnerBusy || position < 0 || position >= vols.size()) {
                    return;
                }
                switchToVolume(vols.get(position));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                // ignore
            }
        });

        if (tvPath != null) {
            tvPath.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showVolumes();
                }
            });
        }

        buildToolbar();
        findViewById(R.id.btnSearch).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                searchFlow();
            }
        });
        btnMore.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showMoreMenu(v);
            }
        });
        findViewById(R.id.btnGrant).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStorageAccess();
            }
        });

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                onRowClick(items.get(position));
            }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                onRowLongClick(items.get(position));
                return true;
            }
        });

        sortMode = getPreferences().getInt(K_SORT, 0);
        showHidden = getPreferences().getBoolean(K_HIDDEN, false);

        buildVolumeSpinner();
        lastHadAccess = hasStorageAccess();
        handleIntent(getIntent());
        if (archiveFile == null) {
            loadDir(currentDir);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionBar();
        if (spVolume != null) {
            buildVolumeSpinner();
        }
        // Coming back from the "all files access" page: reload so the listing is not stale.
        boolean now = hasStorageAccess();
        if (now != lastHadAccess) {
            lastHadAccess = now;
            if (archiveFile != null) {
                openArchive(archiveFile, passwords.get(archiveFile.getAbsolutePath()));
            } else if (currentDir != null) {
                keepScroll = true;
                loadDir(currentDir, true);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /** 一个"界面位置"的快照，只用于跨卷（内部存储 ↔ SD 卡）回退。 */
    private static final class Loc {
        boolean saf;
        File dir;
        Uri tree;
        String rel;
        String name;
    }

    private Loc currentLoc() {
        Loc l = new Loc();
        if (safMode) {
            l.saf = true;
            l.tree = safTree;
            l.rel = safRel;
            l.name = safName;
        } else {
            l.saf = false;
            l.dir = currentDir;
        }
        return l;
    }

    /** 回到跨卷之前的位置；wantSaf 表示要回去的那个位置是不是 SD 卡。 */
    private boolean restoreCrossLoc(boolean wantSaf) {
        Loc l = crossLoc;
        if (l == null || l.saf != wantSaf) {
            return false;
        }
        crossLoc = null;
        restoringLoc = true;
        try {
            if (l.saf) {
                if (l.tree == null) {
                    return false;
                }
                safTree = l.tree;
                if (!openSafRel(l.rel == null ? "" : l.rel)) {
                    return false;
                }
            } else {
                if (l.dir == null || !l.dir.isDirectory()) {
                    return false;
                }
                loadDir(l.dir);
            }
        } finally {
            restoringLoc = false;
        }
        return true;
    }

    /**
     * 打开当前授权树里相对路径 rel 的目录（"" = 卡根），沿途重建祖先栈。
     * 返回键靠这个按路径逐级向上，不再依赖栈是否为空——栈一旦没填上就会直接跳到内部存储。
     */
    private boolean openSafRel(String rel) {
        if (safTree == null) {
            return false;
        }
        String root = Saf.rootId(safTree);
        if (root == null) {
            return false;
        }
        String cur = root;
        String name = Saf.nameOf(getContentResolver(), Saf.docUri(safTree, root));
        List<String> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (rel != null && !rel.isEmpty()) {
            for (String seg : rel.split("/")) {
                if (seg.isEmpty()) {
                    continue;
                }
                String child = Saf.findChild(getContentResolver(), safTree, cur, seg);
                if (child == null) {
                    return false;
                }
                ids.add(cur);
                names.add(name);
                cur = child;
                name = seg;
            }
        }
        safRel = rel == null ? "" : rel;
        loadSaf(cur, name, true);
        for (int i = 0; i < ids.size(); i++) {
            safStack.push(ids.get(i));
            safNameStack.push(names.get(i));
        }
        saveLastSaf();
        return true;
    }

    /** 返回键：先退界面层级（虚拟目录 → 压缩包 → 上级目录 → 跨卷来处），到底才退出。 */
    @Override
    public void onBackPressed() {
        if (navigateBack()) {
            lastBackAt = 0;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackAt <= 2000) {
            super.onBackPressed();
            return;
        }
        lastBackAt = now;
        Ui.toast(this, "再按一次返回键退出");
    }

    /**
     * 统一的「向上一层」。
     *
     * @return true 表示这次操作已被界面消化；false 表示已经在最顶层，没人可退
     */
    private boolean navigateBack() {
        if (jobDialog != null && jobDialog.isShowing()) {
            return true;
        }
        if (selecting) {
            clearSelection();
            return true;
        }
        if (archiveFile != null) {
            if (!archiveDir.isEmpty()) {
                String p = archiveDir;
                if (p.endsWith("/")) {
                    p = p.substring(0, p.length() - 1);
                }
                int cut = p.lastIndexOf('/');
                locateName = p.substring(cut + 1);        // 回到上一层时定位到刚退出的子目录
                archiveDir = cut < 0 ? "" : p.substring(0, cut + 1);
                setItems(buildArchiveView());
                updateArchiveTitle();
                return true;
            }
            locateName = archiveFile.getName();           // 回到文件列表时定位到这个压缩包
            closeArchive();
            return true;
        }
        if (safMode) {
            // 先按 safRel 路径逐级向上，不再看栈里的东西
            if (!safRel.isEmpty()) {
                int cut = safRel.lastIndexOf('/');
                String up = cut < 0 ? "" : safRel.substring(0, cut);
                locateName = cut < 0 ? safRel : safRel.substring(cut + 1);
                if (openSafRel(up)) {
                    return true;
                }
                // 目录结构在系统里被改过：退回这张卡的根目录
                String root = Saf.rootId(safTree);
                if (root != null) {
                    loadSaf(root, Saf.nameOf(getContentResolver(), Saf.docUri(safTree, root)), true);
                    safRel = "";
                    return true;
                }
                return false;
            }
            // 已经在卡根：回到刚才所在的内部目录（不是内部存储根）
            return restoreCrossLoc(false);
        }
        // 注意：SAF 目录映射出来的路径 canRead() 恒为 false，绝不能拿它决定能不能向上
        if (currentDir != null && !isVolumeRoot(currentDir)) {
            File parent = currentDir.getParentFile();
            if (parent != null) {
                locateName = currentDir.getName();
                loadDir(parent);
                return true;
            }
        }
        // 内部存储根：若刚才是从 SD 卡跳过来的，先回那张卡
        return restoreCrossLoc(true);
    }

    /** 卷根（内部存储根 / SD 卡根）不再向上，再退就是退出 App。 */
    private static boolean isVolumeRoot(File dir) {
        String p = dir.getAbsolutePath();
        if ("/".equals(p)) {
            return true;
        }
        File parent = dir.getParentFile();
        if (parent == null) {
            return true;
        }
        String pp = parent.getAbsolutePath();
        return "/".equals(pp) || "/storage".equals(pp) || "/storage/emulated".equals(pp);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (job != null) {
            job.cancel();
        }
    }

    private SharedPreferences getPreferences() {
        return getSharedPreferences(PREF, MODE_PRIVATE);
    }

    // -------------------------------------------------------------- toolbar

    private void buildToolbar() {
        addTool(R.drawable.ic_up, R.string.action_up, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                goUp();
            }
        });
        addTool(R.drawable.ic_refresh, R.string.action_refresh, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });
        // 「选择」：点一下进入多选，长按直接全选；再点一下退出
        addTool(R.drawable.ic_select, R.string.action_select, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleSelectMode();
            }
        }, new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                selectAllFlow();
                return true;
            }
        });
        addTool(R.drawable.ic_tool_add, R.string.action_add, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                addFlow();
            }
        });
        addTool(R.drawable.ic_tool_extract, R.string.action_extract, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                extractFlow();
            }
        });
        addTool(R.drawable.ic_tool_test, R.string.action_test, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                testFlow();
            }
        });
        addTool(R.drawable.ic_tool_delete, R.string.action_delete, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                deleteFlow();
            }
        });
        addTool(R.drawable.ic_tool_info, R.string.action_info, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                infoFlow();
            }
        });
    }

    private void addTool(int iconRes, int labelRes, View.OnClickListener l) {
        addTool(iconRes, labelRes, l, null);
    }

    private void addTool(int iconRes, int labelRes, View.OnClickListener l,
                         View.OnLongClickListener longClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(android.view.Gravity.CENTER);
        box.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.setBackgroundResource(selectableItemBackground());
        box.setClickable(true);
        box.setFocusable(true);
        int pad = Ui.dp(this, 6);
        box.setPadding(0, pad, 0, pad);

        ImageView iv = new ImageView(this);
        iv.setImageResource(iconRes);
        int s = Ui.dp(this, 24);
        box.addView(iv, new LinearLayout.LayoutParams(s, s));

        TextView tv = new TextView(this);
        tv.setText(labelRes);
        tv.setTextSize(10);
        tv.setTextColor(getResources().getColor(R.color.text_primary, null));
        tv.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 2);
        box.addView(tv, lp);

        box.setOnClickListener(l);
        if (longClick != null) {
            box.setOnLongClickListener(longClick);
        }
        toolbarRow.addView(box);
    }

    private int selectableItemBackground() {
        android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        return tv.resourceId;
    }

    private void showMoreMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.menu_new_folder);
        menu.getMenu().add(0, 2, 1, "全选");
        menu.getMenu().add(0, 18, 17, "打开选中项");
        menu.getMenu().add(0, 3, 2, "重命名");
        menu.getMenu().add(0, 4, 3, "复制");
        menu.getMenu().add(0, 5, 4, "剪切");
        menu.getMenu().add(0, 6, 5, clip.isEmpty() ? "粘贴" : "粘贴（" + clipLabel + "）");
        menu.getMenu().add(0, 7, 6, "分享 / 发送");
        menu.getMenu().add(0, 8, 7, "排序方式…");
        menu.getMenu().add(0, 9, 8, showHidden ? "隐藏 . 开头的文件" : "显示 . 开头的文件");
        menu.getMenu().add(0, 10, 9, R.string.menu_command_line);
        menu.getMenu().add(0, 11, 10, R.string.threads);
        menu.getMenu().add(0, 12, 11, R.string.menu_about);
        menu.getMenu().add(0, 13, 12, "外置存储授权");
        menu.getMenu().add(0, 14, 13, "搜索 / 过滤…");
        if (!TextUtils.isEmpty(activeFilter)) {
            menu.getMenu().add(0, 15, 14, "清除过滤（" + activeFilter + "）");
        }
        menu.getMenu().add(0, 16, 15, "添加书签");
        menu.getMenu().add(0, 17, 16, "书签…");
        menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                switch (item.getItemId()) {
                    case 1:
                        newFolderFlow();
                        return true;
                    case 2:
                        selectAllFlow();
                        return true;
                    case 18:
                        openSelection();
                        return true;
                    case 3:
                        renameFlow();
                        return true;
                    case 4:
                        clipCopy(false);
                        return true;
                    case 5:
                        clipCopy(true);
                        return true;
                    case 6:
                        pasteFlow();
                        return true;
                    case 7:
                        shareFlow();
                        return true;
                    case 8:
                        sortFlow();
                        return true;
                    case 9:
                        toggleHidden();
                        return true;
                    case 10:
                        startActivity(new Intent(MainActivity.this, CommandLineActivity.class));
                        return true;
                    case 11:
                        threadsFlow();
                        return true;
                    case 12:
                        aboutFlow();
                        return true;
                    case 13:
                        safGrantMenu();
                        return true;
                    case 14:
                        searchFlow();
                        return true;
                    case 15:
                        clearFilter();
                        return true;
                    case 16:
                        addBookmarkFlow();
                        return true;
                    case 17:
                        bookmarksFlow();
                        return true;
                    default:
                        return false;
                }
            }
        });
        menu.show();
    }

    // --------------------------------------------------------- file manager

    private void sortItems(List<Item> out) {
        Collections.sort(out, new Comparator<Item>() {
            @Override
            public int compare(Item a, Item b) {
                if (a.dir != b.dir) {
                    return a.dir ? -1 : 1;   // 目录永远在前
                }
                int bySort;
                switch (sortMode) {
                    case 1:
                        bySort = -compareNames(a.name, b.name);
                        break;
                    case 2:
                        bySort = Long.compare(b.size, a.size);
                        break;
                    case 3:
                        bySort = Long.compare(b.modified, a.modified);
                        break;
                    case 4:
                        bySort = NAME_COLLATOR.compare(a.ext, b.ext);
                        break;
                    default:
                        bySort = compareNames(a.name, b.name);
                        break;
                }
                // 同大小时再按名称，避免同类条目保持文件系统的原始顺序看起来是乱的
                return bySort != 0 ? bySort : compareNames(a.name, b.name);
            }
        });
    }

    /** 中文按拼音、英文忽略大小写、数字按数值（"2" 排在 "10" 前面）。 */
    private static final java.text.Collator NAME_COLLATOR;

    static {
        java.text.Collator c = java.text.Collator.getInstance(Locale.CHINA);
        c.setStrength(java.text.Collator.SECONDARY);
        NAME_COLLATOR = c;
    }

    /**
     * 名称排序的总入口：先按首字符分组——数字 → 字母 → 符号 → 中文，
     * 组内再按拼音/大小写/数值比较。分组自己判定，不依赖 ICU 对数字与汉字的默认次序。
     */
    private static int compareNames(String a, String b) {
        int ra = nameRank(a);
        int rb = nameRank(b);
        if (ra != rb) {
            return ra < rb ? -1 : 1;
        }
        return compareName(a, b);
    }

    private static int nameRank(String s) {
        if (s == null || s.isEmpty()) {
            return 4;
        }
        char c = s.charAt(0);
        if (Character.isDigit(c)) {
            return 0;                       // 数字
        }
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
            return 1;                       // 拉丁字母
        }
        if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0x3000 && c <= 0x303F)
                || (c >= 0xFF00 && c <= 0xFFEF)) {
            return 3;                       // 中文与全角字符
        }
        return 2;                           // 符号、下划线、方括号等
    }

    private static int compareName(String a, String b) {
        String x = a == null ? "" : a;
        String y = b == null ? "" : b;
        int i = 0;
        int j = 0;
        while (i < x.length() && j < y.length()) {
            char cx = x.charAt(i);
            char cy = y.charAt(j);
            if (Character.isDigit(cx) && Character.isDigit(cy)) {
                int sx = i;
                int sy = j;
                while (i < x.length() && Character.isDigit(x.charAt(i))) {
                    i++;
                }
                while (j < y.length() && Character.isDigit(y.charAt(j))) {
                    j++;
                }
                int cmp = compareDigits(x.substring(sx, i), y.substring(sy, j));
                if (cmp != 0) {
                    return cmp;
                }
            } else {
                int sx = i;
                int sy = j;
                while (i < x.length() && !Character.isDigit(x.charAt(i))) {
                    i++;
                }
                while (j < y.length() && !Character.isDigit(y.charAt(j))) {
                    j++;
                }
                int cmp = NAME_COLLATOR.compare(x.substring(sx, i), y.substring(sy, j));
                if (cmp != 0) {
                    return cmp;
                }
            }
        }
        int rest = (x.length() - i) - (y.length() - j);
        if (rest != 0) {
            return rest > 0 ? 1 : -1;
        }
        return NAME_COLLATOR.compare(x, y);
    }

    private static int compareDigits(String a, String b) {
        int ia = 0;
        int ib = 0;
        while (ia < a.length() - 1 && a.charAt(ia) == '0') {
            ia++;
        }
        while (ib < b.length() - 1 && b.charAt(ib) == '0') {
            ib++;
        }
        String x = a.substring(ia);
        String y = b.substring(ib);
        if (x.length() != y.length()) {
            return x.length() < y.length() ? -1 : 1;
        }
        return x.compareTo(y);
    }

    private void sortFlow() {
        final String[] names = {"名称升序（数字 → 字母 → 符号 → 中文）",
                "名称降序（中文 → 符号 → 字母 → 数字）",
                "大小（大→小）", "时间（新→旧）", "类型"};
        new AlertDialog.Builder(this)
                .setTitle("排序方式")
                .setSingleChoiceItems(names, sortMode, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        sortMode = which;
                        getPreferences().edit().putInt(K_SORT, which).apply();
                        d.dismiss();
                        keepScroll = true;
                        refresh();
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void toggleHidden() {
        showHidden = !showHidden;
        getPreferences().edit().putBoolean(K_HIDDEN, showHidden).apply();
        keepScroll = true;
        refresh();
        Ui.toast(this, showHidden ? "已显示隐藏文件" : "已隐藏 . 开头的文件");
    }

    private void selectAllFlow() {
        if (items.isEmpty()) {
            Ui.toast(this, "当前没有条目");
            return;
        }
        if (selected.size() == items.size()) {
            clearSelection();
            return;
        }
        selecting = true;
        selected.clear();
        for (Item it : items) {
            selected.add(it.fullPath);
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateSelectionUi();
    }

    private void renameFlow() {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内不能重命名");
            return;
        }
        List<Item> sel = selectedItems();
        if (sel.size() != 1) {
            Ui.toast(this, "请先选中一个文件或文件夹");
            return;
        }
        final Item it = sel.get(0);
        final EditText et = new EditText(this);
        et.setText(it.name);
        et.setSelection(et.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(et)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        final String name = et.getText().toString().trim();
                        if (name.isEmpty() || name.equals(it.name)) {
                            return;
                        }
                        if (name.contains("/")) {
                            Ui.toast(MainActivity.this, "名称不能包含 /");
                            return;
                        }
                        runBlocking("正在重命名…", new BlockingTask() {
                            @Override
                            public void run() throws Exception {
                                if (it.saf) {
                                    Uri doc = Saf.docUri(safTree, it.docId);
                                    if (DocumentsContract.renameDocument(getContentResolver(), doc, name) == null) {
                                        throw new Exception("系统拒绝重命名");
                                    }
                                } else {
                                    File src = new File(it.fullPath);
                                    File dst = new File(src.getParentFile(), name);
                                    if (dst.exists()) {
                                        throw new Exception("同名文件已存在");
                                    }
                                    if (!src.renameTo(dst)) {
                                        throw new Exception("重命名失败");
                                    }
                                }
                            }
                        }, "已重命名为 " + name, new Runnable() {
                            @Override
                            public void run() {
                                keepScroll = true;
                                refresh();
                            }
                        });
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void clipCopy(final boolean cut) {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内的条目请先解压");
            return;
        }
        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            Ui.toast(this, "请先选中要" + (cut ? "剪切" : "复制") + "的项目");
            return;
        }
        clip.clear();
        clipCut = cut;
        for (Item it : sel) {
            clip.add(it);
        }
        clipLabel = (cut ? "剪切 " : "复制 ") + sel.size() + " 项";
        Ui.toast(this, clipLabel + "，进入目标位置后选『粘贴』");
    }

    private void pasteFlow() {
        if (clip.isEmpty()) {
            Ui.toast(this, "剪贴板是空的");
            return;
        }
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内不能粘贴");
            return;
        }
        final boolean move = clipCut;
        final List<Item> sources = new ArrayList<>(clip);
        final File fsTarget = currentDir;
        final Uri safTarget = currentSafDir();
        final boolean targetIsSaf = safMode;
        if (!targetIsSaf && fsTarget == null) {
            Ui.toast(this, "请先进入目标文件夹");
            return;
        }
        if (targetIsSaf && safTarget == null) {
            Ui.toast(this, "请先进入目标文件夹");
            return;
        }
        runBlocking(move ? "正在移动…" : "正在复制…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                int ok = 0;
                StringBuilder errors = new StringBuilder();
                for (Item it : sources) {
                    try {
                        if (!it.saf && targetIsSaf) {
                            File src = new File(it.fullPath);
                            if (!src.exists()) {
                                continue;
                            }
                            if (src.isDirectory()) {
                                Saf.copyDirInto(getContentResolver(), safTarget, src);
                            } else {
                                Saf.copyFileInto(getContentResolver(), safTarget, src);
                            }
                            if (move) {
                                deleteRecursive(src);
                            }
                        } else if (!it.saf) {
                            File src = new File(it.fullPath);
                            if (!src.exists()) {
                                continue;
                            }
                            File dst = uniqueFile(new File(fsTarget, src.getName()));
                            if (move && src.renameTo(dst)) {
                                // renamed in place, nothing to copy
                            } else {
                                copyRecursive(src, dst);
                                if (move) {
                                    deleteRecursive(src);
                                }
                            }
                        } else if (!targetIsSaf) {
                            Saf.copyDocToDir(getContentResolver(), safTree, it.docId, fsTarget);
                            if (move) {
                                Saf.delete(getContentResolver(), Saf.docUri(safTree, it.docId));
                            }
                        } else {
                            File stage = safStageDir();
                            File f = Saf.stage(getContentResolver(), safTree, it, stage);
                            if (f.isDirectory()) {
                                Saf.copyDirInto(getContentResolver(), safTarget, f);
                            } else {
                                Saf.copyFileInto(getContentResolver(), safTarget, f);
                            }
                            if (move) {
                                Saf.delete(getContentResolver(), Saf.docUri(safTree, it.docId));
                            }
                            Saf.deleteTree(stage);
                        }
                        ok++;
                    } catch (Exception e) {
                        errors.append(it.name).append("：")
                                .append(e.getMessage() == null ? "失败" : e.getMessage()).append('\n');
                    }
                }
                if (ok == 0 && errors.length() > 0) {
                    throw new Exception(errors.toString().trim());
                }
            }
        }, move ? "已移动" : "已粘贴", new Runnable() {
            @Override
            public void run() {
                if (move) {
                    clip.clear();
                    clipLabel = "";
                }
                keepScroll = true;
                refresh();
            }
        });
    }

    private static File uniqueFile(File f) {
        if (!f.exists()) {
            return f;
        }
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            File c = new File(f.getParentFile(), base + " (" + i + ")" + ext);
            if (!c.exists()) {
                return c;
            }
        }
        return f;
    }

    private static void copyRecursive(File src, File dst) throws Exception {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) {
                throw new Exception("无法创建 " + dst.getName());
            }
            File[] kids = src.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    copyRecursive(k, new File(dst, k.getName()));
                }
            }
            return;
        }
        java.io.InputStream in = new java.io.FileInputStream(src);
        java.io.OutputStream out = new java.io.FileOutputStream(dst);
        try {
            Saf.pipe(in, out);
        } finally {
            Saf.closeQuietly(in);
            Saf.closeQuietly(out);
        }
    }

    private void shareFlow() {
        List<Item> sel = selectedItems();
        if (sel.size() != 1) {
            Ui.toast(this, "请先选中一个文件");
            return;
        }
        Item it = sel.get(0);
        if (it.dir) {
            Ui.toast(this, "文件夹不能直接分享，请先压缩");
            return;
        }
        if (it.saf) {
            Ui.toast(this, "SD 卡上的文件请先复制到内部存储再分享");
            return;
        }
        File f = new File(it.fullPath);
        if (!f.isFile()) {
            Ui.toast(this, "文件不存在");
            return;
        }
        shareFile(f);
    }

    private void shareFile(File f) {
        if (!f.isFile()) {
            Ui.toast(this, "文件不存在");
            return;
        }
        try {
            Uri uri = SimpleFileProvider.uriFor(this, f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(SimpleFileProvider.mimeOf(f));
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "分享 " + f.getName()));
        } catch (Exception e) {
            Ui.toast(this, "无法分享：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------ listings

    private void loadDir(File dir) {
        loadDir(dir, false);
    }

    /** @param keep true when this is a reload of the same folder (delete / refresh) instead of navigation */
    private void loadDir(File dir, boolean keep) {
        if (dir == null) {
            return;
        }
        if (!keep && !restoringLoc && safMode) {
            crossLoc = currentLoc();     // 从 SD 卡回到内部存储：记住卡上的位置
        }
        currentDir = dir;
        archiveFile = null;
        archiveInfo = null;
        safMode = false;
        safDocId = null;
        keepScroll = keep;
        getPreferences().edit().putString(K_PATH, dir.getAbsolutePath()).apply();

        File[] files = dir.listFiles();
        List<Item> out = new ArrayList<>();
        if (files != null) {
            for (File f : files) {
                if (!showHidden && f.getName().startsWith(".")) {
                    continue;
                }
                try {
                    out.add(Item.fromFile(f));
                } catch (Exception ignored) {
                    // unreadable entry, skip
                }
            }
        }
        sortItems(out);
        setItems(out);
        updatePathBar();
        tvTitle.setText(R.string.app_name);
        syncVolumeSpinner();
        if (files == null) {
            // 这张卡已经授权过：直接切到 SAF 里的同一个目录，不再让用户点授权
            if (isRemovableVolume(dir) && tryOpenSafPath(dir)) {
                return;
            }
            tvEmpty.setText("无法读取该目录（可能缺少存储权限）");
            tvEmpty.setVisibility(View.VISIBLE);
            if (isRemovableVolume(dir)) {
                promptSafFor(dir);
            }
        }
    }

    private final java.util.Set<String> safPrompted = new java.util.HashSet<>();

    private static boolean isRemovableVolume(File dir) {
        String p = dir.getAbsolutePath();
        return p.startsWith("/storage/") && !p.startsWith("/storage/emulated")
                && !p.startsWith("/storage/self");
    }

    private void promptSafFor(final File dir) {
        if (safPrompted.contains(dir.getAbsolutePath())) {
            return;
        }
        safPrompted.add(dir.getAbsolutePath());
        Uri tree = treeForVolume(volumeUuidOf(dir));
        if (tree != null && openSafPath(tree, "")) {
            // 该卡已授权，但目标目录在授权范围之外：先落到卡根，用户自己再进一层
            Ui.toast(this, "这张卡已授权，已打开存储卡根目录");
            return;
        }
        // 一次都没授权过：直接弹选择器，不再先弹一层说明
        Ui.toast(this, "请选择这张存储卡的根目录，只需授权一次");
        pendingSafTarget = dir;
        pickSafTree();
    }

    private void setItems(List<Item> listItems) {
        if (!TextUtils.isEmpty(activeFilter) && !locationKey().equals(filterScope)) {
            activeFilter = null;
            filterScope = null;
        }
        baseItems.clear();
        baseItems.addAll(listItems);
        List<Item> shown = applyFilter(baseItems);

        boolean reuse = keepScroll && adapter != null;
        keepScroll = false;

        if (reuse) {
            // Same folder, only the contents changed (delete / refresh): update the existing adapter
            // in place. Swapping the adapter would reset the ListView to the top and then having to
            // scroll back is exactly the jump this avoids.
            items.clear();
            items.addAll(shown);
            selected.clear();
            selecting = false;
            adapter.notifyDataSetChanged();
            updateStatus();
            updateSelectionUi();
        } else {
            items.clear();
            items.addAll(shown);
            selected.clear();
            selecting = false;
            adapter = new EntryAdapter(this, items, selected, archiveFile != null);
            list.setAdapter(adapter);
            restoreScroll();
            updateStatus();
            updateSelectionUi();
        }

        tvEmpty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        if (items.isEmpty()) {
            if (!TextUtils.isEmpty(activeFilter) && !baseItems.isEmpty()) {
                tvEmpty.setText("没有匹配“" + activeFilter + "”的条目");
            } else {
                tvEmpty.setText(archiveFile != null ? "压缩包内没有条目"
                        : (safMode ? "这个文件夹是空的" : getString(R.string.empty_dir)));
            }
        }
        updateFilterChip();
    }

    /**
     * 换目录后还原滚动位置：优先定位到刚离开的那个条目（返回上一层能看见自己刚才进的文件夹），
     * 该条目已不存在时退回上次记下的滚动行，两者都没有就停在顶部。
     */
    private void restoreScroll() {
        final String want = locateName;
        Integer memoBox = scrollMemo.get(locationKey());
        final int memo = memoBox == null ? 0 : memoBox;
        locateName = null;
        if (want == null && memo <= 0) {
            return;
        }
        list.post(new Runnable() {
            @Override
            public void run() {
                int idx = want == null ? -1 : indexOfItem(want);
                if (idx >= 0) {
                    list.setSelection(idx);
                } else if (memo > 0 && memo < items.size()) {
                    list.setSelection(memo);
                }
            }
        });
    }

    private int indexOfItem(String name) {
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (name.equals(it.name) || name.equals(it.fullPath)) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- filter

    private String locationKey() {
        if (archiveFile != null) {
            return "a:" + archiveFile.getAbsolutePath() + "|" + archiveDir;
        }
        if (safMode) {
            return "s:" + safDocId;
        }
        return "f:" + (currentDir == null ? "" : currentDir.getAbsolutePath());
    }

    /** 名称或扩展名包含关键字即命中，大小写无关。 */
    private static boolean matches(Item it, String q) {
        if (it == null || it.name == null) {
            return false;
        }
        String n = it.name.toLowerCase(Locale.ROOT);
        if (n.contains(q)) {
            return true;
        }
        return it.ext != null && it.ext.toLowerCase(Locale.ROOT).contains(q);
    }

    private List<Item> applyFilter(List<Item> src) {
        if (TextUtils.isEmpty(activeFilter)) {
            return new ArrayList<>(src);
        }
        String q = activeFilter.toLowerCase(Locale.ROOT).trim();
        List<Item> out = new ArrayList<>();
        for (Item it : src) {
            if (matches(it, q)) {
                out.add(it);
            }
        }
        return out;
    }

    /** 状态栏前部显示当前过滤条件与命中数。 */
    private void updateFilterChip() {
        if (TextUtils.isEmpty(activeFilter)) {
            return;
        }
        tvStatus.setText("过滤“" + activeFilter + "” " + items.size() + "/" + baseItems.size()
                + "  ·  " + tvStatus.getText());
    }

    private void searchFlow() {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("输入关键字，匹配名称或扩展名");
        if (!TextUtils.isEmpty(activeFilter)) {
            et.setText(activeFilter);
            et.setSelection(et.getText().length());
        }
        new AlertDialog.Builder(this)
                .setTitle("搜索 / 过滤当前"
                        + (archiveFile != null ? "压缩包" : safMode ? "目录（SD 卡）" : "目录"))
                .setView(et)
                .setPositiveButton("过滤", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String q = et.getText().toString().trim();
                        activeFilter = q.isEmpty() ? null : q;
                        filterScope = q.isEmpty() ? null : locationKey();
                        keepScroll = true;
                        setItems(new ArrayList<>(baseItems));
                        Ui.toast(MainActivity.this, q.isEmpty() ? "已清除过滤"
                                : "过滤：" + q + "，命中 " + items.size() + " 项");
                    }
                })
                .setNeutralButton("清除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        clearFilter();
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void clearFilter() {
        if (TextUtils.isEmpty(activeFilter)) {
            Ui.toast(this, "当前没有过滤条件");
            return;
        }
        activeFilter = null;
        keepScroll = true;
        setItems(new ArrayList<>(baseItems));
        Ui.toast(this, "已清除过滤");
    }


    private void updatePathBar() {
        if (safMode) {
            StringBuilder sb = new StringBuilder(safName == null || safName.isEmpty() ? "SD 卡" : safName);
            java.util.Iterator<String> it = safNameStack.descendingIterator();
            while (it.hasNext()) {
                sb.append(" / ").append(it.next());
            }
            setPathText(sb.toString());
            return;
        }
        if (archiveFile != null) {
            setPathText(archiveFile.getAbsolutePath());
        } else {
            setPathText(currentDir == null ? "/" : currentDir.getAbsolutePath());
        }
    }

    private void setPathText(String s) {
        if (tvPath != null) {
            tvPath.setText(s);
        }
        tvMode.setText(currentFolderLabel());
    }

    /** Short location shown at the right end of the status bar, since the path line is gone. */
    private String currentFolderLabel() {
        if (archiveFile != null) {
            return archiveFile.getName();
        }
        if (safMode) {
            if (!safNameStack.isEmpty()) {
                return safNameStack.peek();
            }
            return TextUtils.isEmpty(safName) ? "SD 卡" : safName;
        }
        if (currentDir == null) {
            return "/";
        }
        String n = currentDir.getName();
        return TextUtils.isEmpty(n) ? "/" : n;
    }

    private void updateStatus() {
        int dirs = 0;
        int files = 0;
        long total = 0;
        for (Item it : items) {
            if (it.dir) {
                dirs++;
            } else {
                files++;
                total += it.size;
            }
        }
        tvStatus.setText(getString(R.string.dir_summary_fmt, dirs, files) + "  ·  " + Ui.size(total));
    }

    /** 进入 / 退出多选模式（工具栏「选择」按钮）。 */
    private void toggleSelectMode() {
        if (selecting) {
            clearSelection();
            return;
        }
        if (items.isEmpty()) {
            Ui.toast(this, "当前没有可选择的条目");
            return;
        }
        selecting = true;
        selected.clear();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateSelectionUi();
    }

    private void updateSelectionUi() {
        if (selecting) {
            tvSelectInfo.setVisibility(View.VISIBLE);
            tvSelectInfo.setText(selected.isEmpty()
                    ? getString(R.string.select_mode_hint)
                    : getString(R.string.selected_fmt, selected.size()));
        } else {
            tvSelectInfo.setVisibility(View.GONE);
        }
    }

    private void clearSelection() {
        selecting = false;
        selected.clear();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateSelectionUi();
    }

    private void toggle(Item it) {
        if (selected.contains(it.fullPath)) {
            selected.remove(it.fullPath);
            if (selected.isEmpty()) {
                selecting = false;
            }
        } else {
            selected.add(it.fullPath);
            selecting = true;
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateSelectionUi();
    }

    private List<Item> selectedItems() {
        List<Item> out = new ArrayList<>();
        for (Item it : items) {
            if (selected.contains(it.fullPath)) {
                out.add(it);
            }
        }
        return out;
    }

    private void refresh() {
        keepScroll = true;
        if (safMode) {
            if (safDocId != null) {
                loadSaf(safDocId, safName, false);
            }
            return;
        }
        if (archiveFile != null) {
            openArchive(archiveFile, passwords.get(archiveFile.getAbsolutePath()));
        } else {
            loadDir(currentDir, true);
        }
    }

    private void goUp() {
        if (!navigateBack()) {
            Ui.toast(this, "已经在最顶层目录");
        }
    }

    /** 按 archiveDir 前缀把条目折叠成"目录 + 文件"两层：目录是虚拟的，不进压缩包。 */
    private List<Item> buildArchiveView() {
        List<Item> out = new ArrayList<>();
        if (archiveInfo == null) {
            return out;
        }
        String prefix = archiveDir == null ? "" : archiveDir;
        java.util.LinkedHashMap<String, Item> dirs = new java.util.LinkedHashMap<>();
        for (Item e : archiveInfo.items) {
            String p = e.fullPath;
            if (!prefix.isEmpty()) {
                if (!p.startsWith(prefix)) {
                    continue;
                }
                p = p.substring(prefix.length());
            }
            if (p.isEmpty()) {
                continue;
            }
            int slash = p.indexOf('/');
            if (slash >= 0) {
                String key = prefix + p.substring(0, slash + 1);
                if (!dirs.containsKey(key)) {
                    dirs.put(key, Item.entry(key, true, 0, -1, 0, "", "", "D", false));
                }
            } else {
                out.add(e);
            }
        }
        List<Item> all = new ArrayList<>(dirs.values());
        all.addAll(out);
        sortItems(all);
        return all;
    }

    private void updateArchiveTitle() {
        if (archiveFile == null) {
            return;
        }
        String path = archiveDir;
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        tvTitle.setText(archiveFile.getName() + (path.isEmpty() ? "" : " / " + path));
    }

    private void closeArchive() {
        archiveFile = null;
        archiveInfo = null;
        archiveDir = "";
        loadDir(currentDir == null ? Environment.getExternalStorageDirectory() : currentDir);
    }

    // ------------------------------------------------------------- clicks

    private void onRowClick(Item it) {
        if (selecting) {
            toggle(it);
            return;
        }
        if (archiveFile != null) {
            if (it.dir) {
                archiveDir = it.fullPath.endsWith("/") ? it.fullPath : it.fullPath + "/";
                setItems(buildArchiveView());
                updateArchiveTitle();
                return;
            }
            selected.clear();
            selected.add(it.fullPath);
            selecting = true;
            updateSelectionUi();
            adapter.notifyDataSetChanged();
            return;
        }
        if (it.saf) {
            if (it.dir) {
                safStack.push(safDocId);
                safNameStack.push(it.name);
                safRel = safRel.isEmpty() ? it.name : safRel + "/" + it.name;
                loadSaf(it.docId, it.name, false);
                saveLastSaf();
            } else {
                openSafItem(it);
            }
            return;
        }
        File f = new File(it.fullPath);
        if (f.isDirectory()) {
            if (f.canRead()) {
                loadDir(f);
            } else {
                Ui.toast(this, "无法读取该目录");
            }
        } else if (it.isArchive()) {
            openArchive(f, null);
        } else {
            viewExternally(f);
        }
    }

    /** Row menu: identical command set for internal storage, SD cards and archive entries. */
    private void itemMenu(final Item it) {
        if (archiveFile != null && it.dir) {
            archiveDirMenu(it);
            return;
        }
        final boolean apk = !it.dir && "apk".equals(it.ext);
        // an apk is a zip container as well, so the archive commands apply to it too
        final boolean zipLike = it.isContainer();
        final String baseName = stripExt(it.name);
        final String subDir = uniqueListingName(baseName);
        final List<String> acts = new ArrayList<>();
        if (apk) {
            acts.add("安装");
        }
        if (zipLike) {
            acts.add("查看");
            acts.add("解压到当前文件夹");
            acts.add("解压到 ./" + subDir + "/");
            acts.add("解压…");
            acts.add("测试");
        } else {
            acts.add("打开");
        }
        if (archiveFile == null) {
            acts.add("压缩到 *.zip");
            acts.add("压缩到 *.7z");
            acts.add("压缩…");
        }
        // 预览 / 外部打开 / 校验值：压缩包内的条目先落到缓存再处理
        if (archiveFile != null) {
            if (!it.dir) {
                acts.add("预览");
                acts.add("用其他应用打开");
            }
        } else if (!it.saf && !it.dir) {
            if (isPreviewable(it.name)) {
                acts.add("预览");
            }
            acts.add("用其他应用打开");
            acts.add("校验值（CRC32 / SHA-256）");
        } else if (!it.saf) {
            acts.add("校验值（CRC32 / SHA-256）");
        }
        acts.add("复制");
        acts.add("剪切");
        if (archiveFile == null || !it.dir) {
            acts.add(archiveFile == null ? "重命名" : "重命名（包内）");
        }
        if (!it.dir) {
            acts.add("分享·发送");
        }
        acts.add("删除");
        acts.add("属性");
        acts.add("多选（批量操作）");
        final String[] actions = acts.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(it.name)
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String a = actions[which];
                        if ("安装".equals(a)) {
                            installApk(it);
                            return;
                        }
                        if ("查看".equals(a)) {
                            browseAsArchive(it);
                            return;
                        }
                        if ("打开".equals(a)) {
                            if (it.saf) {
                                openSafItem(it);
                            } else {
                                fsOpen(it);
                            }
                            return;
                        }
                        if ("解压到当前文件夹".equals(a)) {
                            extractToHere(it, null);
                            return;
                        }
                        if (a != null && a.startsWith("解压到 ./")) {
                            extractToHere(it, subDir);
                            return;
                        }
                        if ("压缩到 *.zip".equals(a)) {
                            quickCompress(it, "zip");
                            return;
                        }
                        if ("压缩到 *.7z".equals(a)) {
                            quickCompress(it, "7z");
                            return;
                        }
                        if ("分享·发送".equals(a)) {
                            if (archiveFile != null) {
                                extractEntryThenShare(it);
                            } else if (it.saf) {
                                shareSafItem(it);
                            } else {
                                shareFile(new File(it.fullPath));
                            }
                            return;
                        }
                        if ("多选（批量操作）".equals(a)) {
                            enterSelection(it);
                            return;
                        }
                        if ("重命名（包内）".equals(a)) {
                            renameInArchiveFlow(it);
                            return;
                        }
                        if ("预览".equals(a)) {
                            previewFlow(it);
                            return;
                        }
                        if ("用其他应用打开".equals(a)) {
                            openWithOtherApp(it);
                            return;
                        }
                        if ("校验值（CRC32 / SHA-256）".equals(a)) {
                            hashFlow(it);
                            return;
                        }
                        // 其余命令都基于"选中项"执行，先只选中这一行
                        enterSelection(it);
                        if ("解压…".equals(a)) {
                            extractFlow();
                        } else if ("测试".equals(a)) {
                            testFlow();
                        } else if ("压缩…".equals(a)) {
                            addFlow();
                        } else if ("复制".equals(a)) {
                            clipCopy(false);
                        } else if ("剪切".equals(a)) {
                            clipCopy(true);
                        } else if ("重命名".equals(a)) {
                            renameFlow();
                        } else if ("删除".equals(a)) {
                            if (it.saf) {
                                deleteSafItems(Collections.singletonList(it));
                            } else {
                                deleteFlow();
                            }
                        } else if (it.saf) {
                            showSafProperties(it);
                        } else {
                            infoFlow();
                        }
                        clearSelection();
                    }
                })
                .setNegativeButton(R.string.action_close, null)
                .show();
    }

    /** 压缩包内的虚拟目录：只提供进入 / 解压 / 统计。 */
    private void archiveDirMenu(final Item it) {
        final String[] acts = {"打开", "解压到当前文件夹", "解压到 ./" + it.name + "/",
                "子目录统计", "属性"};
        new AlertDialog.Builder(this)
                .setTitle(it.name)
                .setItems(acts, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            archiveDir = it.fullPath.endsWith("/") ? it.fullPath : it.fullPath + "/";
                            setItems(buildArchiveView());
                            updateArchiveTitle();
                        } else if (which == 1) {
                            extractEntryTo(it, null);
                        } else if (which == 2) {
                            extractEntryTo(it, uniqueListingName(it.name));
                        } else if (which == 3) {
                            showTextDialog(it.name, archiveDirStats(it.fullPath));
                        } else {
                            showTextDialog(it.name + " · 属性",
                                    "路径：/" + it.fullPath + "\n类型：压缩包内目录（虚拟）");
                        }
                    }
                })
                .setNegativeButton(R.string.action_close, null)
                .show();
    }

    private String archiveDirStats(String prefix) {
        int files = 0;
        long total = 0;
        if (archiveInfo != null) {
            for (Item e : archiveInfo.items) {
                if (!e.dir && e.fullPath.startsWith(prefix)) {
                    files++;
                    total += e.size;
                }
            }
        }
        return "目录：" + prefix + "\n文件数：" + files + "\n解压后大小：" + Ui.size(total);
    }

    private void extractEntryThenShare(final Item it) {
        final File tmp = newTempDir("share");
        List<String[]> cmds = new ArrayList<>();
        cmds.add(SevenZip.extract(archiveFile.getAbsolutePath(), tmp, 0,
                passwords.get(archiveFile.getAbsolutePath()),
                Collections.singletonList(it.fullPath)));
        startSequence("提取 " + it.name, cmds, new Runnable() {
            @Override
            public void run() {
                File out = new File(tmp, it.fullPath);
                if (!out.isFile()) {
                    Ui.toast(MainActivity.this, "提取失败");
                    return;
                }
                shareFile(out);
            }
        });
    }

    /** Hands the apk to the system installer (works for SAF rows through the content uri). */
    private void installApk(Item it) {
        try {
            Uri uri;
            if (it.saf) {
                if (safTree == null || it.docId == null) {
                    Ui.toast(this, "请先授权这个存储卡");
                    return;
                }
                uri = Saf.docUri(safTree, it.docId);
            } else {
                File f = new File(it.fullPath);
                if (!f.isFile()) {
                    Ui.toast(this, "文件不存在");
                    return;
                }
                uri = SimpleFileProvider.uriFor(this, f);
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Ui.toast(this, "无法启动安装器：" + e.getMessage());
        }
    }

    /** "查看" always means: open it as an archive, even when the extension is not on the list. */
    private void browseAsArchive(final Item it) {
        if (it.saf) {
            final File[] holder = new File[1];
            runBlocking("正在准备 " + it.name + "…", new BlockingTask() {
                @Override
                public void run() throws Exception {
                    holder[0] = stageSafItem(it);
                }
            }, null, new Runnable() {
                @Override
                public void run() {
                    if (holder[0] != null) {
                        openArchive(holder[0], null);
                    }
                }
            });
            return;
        }
        File f = new File(it.fullPath);
        if (!f.isFile()) {
            Ui.toast(this, "文件不存在");
            return;
        }
        openArchive(f, passwords.get(f.getAbsolutePath()));
    }

    /** Quick extract without a dialog: straight here, or into a new subfolder. */
    private void extractToHere(final Item it, final String subDir) {
        if (archiveFile != null) {
            extractEntryTo(it, subDir);
            return;
        }
        if (it.saf || safMode) {
            extractSafItem(it, subDir);
            return;
        }
        if (currentDir == null) {
            Ui.toast(this, "请先进入一个文件夹");
            return;
        }
        File dest = currentDir;
        if (subDir != null && !subDir.isEmpty()) {
            dest = new File(currentDir, subDir);
            if (!dest.exists() && !dest.mkdirs()) {
                Ui.toast(this, "无法创建文件夹 " + subDir);
                return;
            }
        }
        List<String[]> cmds = new ArrayList<>();
        cmds.add(SevenZip.extract(it.fullPath, dest, 0, passwords.get(it.fullPath), null));
        startSequence("解压 " + it.name, cmds, new Runnable() {
            @Override
            public void run() {
                keepScroll = true;
                refresh();
            }
        });
    }

    /** 把包内某个条目（或整个子目录）解到压缩包旁边的真实目录。 */
    private void extractEntryTo(final Item it, final String subDir) {
        if (currentDir == null) {
            Ui.toast(this, "找不到目标目录");
            return;
        }
        File dest = currentDir;
        if (subDir != null && !subDir.isEmpty()) {
            dest = new File(currentDir, subDir);
            if (!dest.exists() && !dest.mkdirs()) {
                Ui.toast(this, "无法创建文件夹 " + subDir);
                return;
            }
        }
        List<String> entries = Collections.singletonList(it.fullPath);
        List<String[]> cmds = new ArrayList<>();
        cmds.add(SevenZip.extract(archiveFile.getAbsolutePath(), dest, 0,
                passwords.get(archiveFile.getAbsolutePath()), entries));
        startSequence("解压 " + it.name, cmds, new Runnable() {
            @Override
            public void run() {
                keepScroll = true;
                refresh();
            }
        });
    }

    /** Quick compress to the current folder with the default level, no dialog. */
    private void quickCompress(final Item it, final String fmt) {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内不能压缩，请返回文件系统");
            return;
        }
        final String name = uniqueListingName(stripExt(it.name) + "." + fmt);
        if (it.saf || safMode) {
            if (currentSafDir() == null) {
                Ui.toast(this, "请先进入一个文件夹");
                return;
            }
            compressSafSources(Collections.singletonList(it), name, fmt, 5, null, false);
            return;
        }
        if (currentDir == null) {
            Ui.toast(this, "请先进入一个文件夹");
            return;
        }
        File target = new File(currentDir, name);
        List<String[]> cmds = buildAddCommands(target, fmt, 5, null, false, null,
                Collections.singletonList(it.fullPath));
        startSequence("压缩 " + target.getName(), cmds, new Runnable() {
            @Override
            public void run() {
                if (tarTemp != null) {
                    //noinspection ResultOfMethodCallIgnored
                    tarTemp.delete();
                    tarTemp = null;
                }
                keepScroll = true;
                refresh();
            }
        });
    }

    /** "name" -> "name (1)" ... until it no longer clashes with the current listing. */
    private String uniqueListingName(String name) {
        String base = stripExt(name);
        String ext = name.substring(base.length());
        String candidate = name;
        for (int i = 1; i < 1000; i++) {
            boolean clash = false;
            for (Item x : items) {
                if (x.name.equalsIgnoreCase(candidate)) {
                    clash = true;
                    break;
                }
            }
            if (!clash) {
                return candidate;
            }
            candidate = base + " (" + i + ")" + ext;
        }
        return name;
    }

    private void fsOpen(Item it) {
        if (it.dir) {
            loadDir(new File(it.fullPath));
            return;
        }
        File f = new File(it.fullPath);
        if (it.isArchive()) {
            openArchive(f, null);
        } else {
            viewExternally(f);
        }
    }

    /** Selection mode, seeded with the row the menu was opened from. */
    private void enterSelection(Item it) {
        selecting = true;
        selected.clear();
        selected.add(it.fullPath);
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateSelectionUi();
    }

    private void openSafItem(final Item it) {
        if (it.dir) {
            safNameStack.push(it.name);
            loadSaf(it.docId, it.name, false);
            return;
        }
        if (!it.isArchive() && openSafDocument(it)) {
            return;
        }
        final File[] holder = new File[1];
        runBlocking("正在准备 " + it.name + "…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                holder[0] = stageSafItem(it);
            }
        }, null, new Runnable() {
            @Override
            public void run() {
                if (holder[0] == null) {
                    return;
                }
                if (it.isArchive()) {
                    openArchive(holder[0], null);
                } else {
                    viewExternally(holder[0]);
                }
            }
        });
    }

    /**
     * Hands the SAF document uri straight to the target app (installer, image viewer ...).
     * No staging, so nothing to wait for and no progress dialog - the read grant travels with
     * the intent and the system provider keeps it alive while the other app reads.
     */
    private boolean openSafDocument(Item it) {
        if (safTree == null || it.docId == null) {
            return false;
        }
        try {
            Uri uri = Saf.docUri(safTree, it.docId);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mimeOfName(it.name));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String mimeOfName(String name) {
        String ext = Item.extOf(name);
        String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime == null ? "application/octet-stream" : mime;
    }

    private void shareSafItem(final Item it) {
        if (it.dir) {
            Ui.toast(this, "文件夹不能直接分享，请先压缩");
            return;
        }
        if (safTree != null && it.docId != null) {
            try {
                Uri uri = Saf.docUri(safTree, it.docId);
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType(mimeOfName(it.name));
                i.putExtra(Intent.EXTRA_STREAM, uri);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(i, "分享 " + it.name));
                return;
            } catch (Exception ignored) {
                // fall through to the staged copy
            }
        }
        final File[] holder = new File[1];
        runBlocking("正在准备分享…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                holder[0] = stageSafItem(it);
            }
        }, null, new Runnable() {
            @Override
            public void run() {
                if (holder[0] != null) {
                    shareFile(holder[0]);
                }
            }
        });
    }

    private void onRowLongClick(Item it) {
        if (selecting) {
            toggle(it);
            updateSelectionUi();
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
            return;
        }
        itemMenu(it);
    }

    private void openSelection() {
        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            Ui.toast(this, getString(R.string.no_selection));
            return;
        }
        if (safMode) {
            openSafItem(sel.get(0));
            return;
        }
        Item it = sel.get(0);
        if (archiveFile != null) {
            Ui.toast(this, "已在压缩包内，可长按选择条目后解压");
            return;
        }
        File f = new File(it.fullPath);
        if (f.isDirectory()) {
            loadDir(f);
        } else if (it.isArchive()) {
            openArchive(f, null);
        } else {
            viewExternally(f);
        }
    }

    private void openArchive(final File f, final String password) {
        if (!hasStorageAccess()) {
            requestStorageAccess();
            return;
        }
        pbTop.setVisibility(View.VISIBLE);
        pbTop.setIndeterminate(true);
        tvEmpty.setVisibility(View.VISIBLE);
        tvEmpty.setText(R.string.loading);
        if (password != null) {
            passwords.put(f.getAbsolutePath(), password);
        }
        SevenZip.Job j = new SevenZip.Job(SevenZip.list(f.getAbsolutePath(), password),
                new SevenZip.Listener() {
                    @Override
                    public void onLine(String line) {
                    }

                    @Override
                    public void onProgress(int percent, String currentFile) {
                    }

                    @Override
                    public void onDone(int exitCode, String fullLog) {
                        pbTop.setVisibility(View.GONE);
                        tvEmpty.setVisibility(View.GONE);
                        SevenZip.ArchiveInfo info = SevenZip.parseList(fullLog);
                        if (exitCode != 0 && info.items.isEmpty()) {
                            String low = fullLog.toLowerCase(Locale.ROOT);
                            if (low.contains("password")) {
                                askPassword(f, password == null);
                                return;
                            }
                            Ui.toast(MainActivity.this, "无法读取：" + lastMeaningful(fullLog));
                            loadDir(currentDir);
                            return;
                        }
                        if (archiveFile == null || !archiveFile.equals(f)) {
                            archiveDir = "";
                        }
                        archiveFile = f;
                        archiveInfo = info;
                        List<Item> out = buildArchiveView();
                        setItems(out);
                        updatePathBar();
                        updateArchiveTitle();
                        tvMode.setText(getString(R.string.archive_mode) + " · " + info.type
                                + (info.method.isEmpty() ? "" : " · " + info.method));
                        tvEmpty.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
                    }
                }).setQuietLines(true);
        j.start();
    }

    private void askPassword(final File f, final boolean retry) {
        final EditText et = new EditText(this);
        et.setHint(R.string.dlg_password);
        new AlertDialog.Builder(this)
                .setTitle(f.getName())
                .setMessage("该压缩包需要密码")
                .setView(et)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        openArchive(f, et.getText().toString());
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void viewExternally(File f) {
        try {
            Uri uri = SimpleFileProvider.uriFor(this, f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, SimpleFileProvider.mimeOf(f));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            Ui.toast(this, "没有可打开该文件的应用");
        } catch (Exception e) {
            Ui.toast(this, "无法打开：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------ commands

    private void extractFlow() {
        if (safMode) {
            extractSafSelected();
            return;
        }
        final List<String[]> cmds = new ArrayList<>();
        final File dest;

        if (archiveFile != null) {
            dest = defaultExtractDir(archiveFile);
            List<String> entries = new ArrayList<>();
            for (Item it : selectedItems()) {
                if (!it.dir) {
                    entries.add(it.fullPath);
                }
            }
            showExtractDialog(dest, true, new ExtractCallback() {
                @Override
                public void onConfirm(File d, int overwrite, String password) {
                    cmds.add(SevenZip.extract(archiveFile.getAbsolutePath(), d, overwrite,
                            password, entries.isEmpty() ? null : entries));
                    startSequence("解压 " + archiveFile.getName(), cmds, new Runnable() {
                        @Override
                        public void run() {
                            refresh();
                        }
                    });
                }
            });
            return;
        }

        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            Ui.toast(this, getString(R.string.no_selection));
            return;
        }
        final List<Item> archives = new ArrayList<>();
        for (Item it : sel) {
            if (it.isContainer()) {
                archives.add(it);
            }
        }
        if (archives.isEmpty()) {
            Ui.toast(this, getString(R.string.not_archive));
            return;
        }
        dest = archives.size() == 1 ? defaultExtractDir(new File(archives.get(0).fullPath)) : currentDir;
        showExtractDialog(dest, false, new ExtractCallback() {
            @Override
            public void onConfirm(File d, int overwrite, String password) {
                for (Item it : archives) {
                    cmds.add(SevenZip.extract(it.fullPath, archives.size() == 1 ? d
                            : new File(d, stripExt(it.name)), overwrite, password, null));
                }
                startSequence("解压 " + archives.size() + " 个压缩包", cmds, new Runnable() {
                    @Override
                    public void run() {
                        loadDir(dest);
                    }
                });
            }
        });
    }

    private interface ExtractCallback {
        void onConfirm(File dest, int overwrite, String password);
    }

    private File defaultExtractDir(File archive) {
        String n = archive.getName();
        String base = stripExt(n);
        File parent = archive.getParentFile();
        if (parent == null) {
            parent = currentDir;
        }
        return new File(parent, base);
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private void showExtractDialog(File dest, boolean fromArchive, final ExtractCallback cb) {
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_extract, null);
        final EditText etDest = v.findViewById(R.id.etDest);
        final Spinner spOver = v.findViewById(R.id.spOverwrite);
        final EditText etPass = v.findViewById(R.id.etPassword);
        etDest.setText(dest.getAbsolutePath());

        if (archiveFile != null) {
            String p = passwords.get(archiveFile.getAbsolutePath());
            if (p != null) {
                etPass.setText(p);
            }
        }

        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{getString(R.string.overwrite_all), getString(R.string.overwrite_skip),
                        getString(R.string.overwrite_rename)});
        spOver.setAdapter(ad);

        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_extract_title)
                .setView(v)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String path = etDest.getText().toString().trim();
                        if (path.isEmpty()) {
                            Ui.toast(MainActivity.this, "请填写目标目录");
                            return;
                        }
                        File out = new File(path);
                        if (!out.exists() && !out.mkdirs()) {
                            Ui.toast(MainActivity.this, "无法创建目标目录");
                            return;
                        }
                        String pass = etPass.getText().toString();
                        if (!pass.isEmpty() && archiveFile != null) {
                            passwords.put(archiveFile.getAbsolutePath(), pass);
                        }
                        cb.onConfirm(out, spOver.getSelectedItemPosition(), pass);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void addFlow() {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包模式下无法添加，请返回文件系统后操作");
            return;
        }
        if (safMode) {
            addSafFlow();
            return;
        }
        final List<String> sources = new ArrayList<>();
        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            sources.add(currentDir.getAbsolutePath());
        } else {
            for (Item it : sel) {
                sources.add(it.fullPath);
            }
        }
        String base = sel.isEmpty() ? currentDir.getName()
                : (sel.size() == 1 ? stripExt(sel.get(0).name) : "archive");

        View v = LayoutInflater.from(this).inflate(R.layout.dialog_add, null);
        final EditText etName = v.findViewById(R.id.etName);
        final Spinner spFormat = v.findViewById(R.id.spFormat);
        final Spinner spLevel = v.findViewById(R.id.spLevel);
        final EditText etPass = v.findViewById(R.id.etPassword);
        final CheckBox cbNames = v.findViewById(R.id.cbEncryptNames);
        final EditText etSplit = v.findViewById(R.id.etSplit);

        final String[] formats = {"7z", "zip", "tar", "tar.gz", "tar.xz", "tar.bz2", "gz", "xz", "bz2", "wim"};
        spFormat.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, formats));
        spLevel.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{getString(R.string.lvl_store) + " (0)",
                        getString(R.string.lvl_fastest) + " (1)",
                        getString(R.string.lvl_fast) + " (3)",
                        getString(R.string.lvl_normal) + " (5)",
                        getString(R.string.lvl_max) + " (7)",
                        getString(R.string.lvl_ultra) + " (9)"}));
        spLevel.setSelection(3);
        etName.setText(base + ".7z");

        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_add_title)
                .setView(v)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        if (name.isEmpty()) {
                            Ui.toast(MainActivity.this, "请填写压缩包文件名");
                            return;
                        }
                        String fmt = formats[spFormat.getSelectedItemPosition()];
                        int level = new int[]{0, 1, 3, 5, 7, 9}[spLevel.getSelectedItemPosition()];
                        String pass = etPass.getText().toString();
                        boolean encNames = cbNames.isChecked();
                        String volume = etSplit.getText().toString().trim();

                        if (!name.toLowerCase(Locale.ROOT).endsWith("." + fmt)) {
                            name = name + "." + fmt;
                        }
                        File target = new File(currentDir, name);

                        List<String[]> cmds = buildAddCommands(target, fmt, level, pass, encNames, volume, sources);
                        startSequence("添加 " + target.getName(), cmds, new Runnable() {
                            @Override
                            public void run() {
                                if (tarTemp != null) {
                                    //noinspection ResultOfMethodCallIgnored
                                    tarTemp.delete();
                                    tarTemp = null;
                                }
                                loadDir(currentDir);
                            }
                        });
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private List<String[]> buildAddCommands(File target, String fmt, int level, String pass,
                                            boolean encNames, String volume, List<String> sources) {
        List<String[]> cmds = new ArrayList<>();
        int threads = getPreferences().getInt(K_THREADS, 0);
        if ("tar.gz".equals(fmt) || "tar.xz".equals(fmt) || "tar.bz2".equals(fmt)) {
            File tmp = new File(getCacheDir(), "inner_" + System.currentTimeMillis() + ".tar");
            tarTemp = tmp;
            cmds.add(SevenZip.add(tmp.getAbsolutePath(), "tar", 0, null, false, null, threads, sources));
            cmds.add(SevenZip.add(target.getAbsolutePath(), SevenZip.typeOf(fmt), level, pass,
                    false, volume, threads, Collections.singletonList(tmp.getAbsolutePath())));
            return cmds;
        }
        cmds.add(SevenZip.add(target.getAbsolutePath(), SevenZip.typeOf(fmt), level, pass, encNames,
                volume, threads, sources));
        return cmds;
    }

    private void testFlow() {
        if (safMode) {
            testSafSelected();
            return;
        }
        final List<String[]> cmds = new ArrayList<>();
        String pass = null;
        if (archiveFile != null) {
            pass = passwords.get(archiveFile.getAbsolutePath());
            cmds.add(SevenZip.test(archiveFile.getAbsolutePath(), pass));
        } else {
            List<Item> sel = selectedItems();
            if (sel.isEmpty()) {
                Ui.toast(this, getString(R.string.no_selection));
                return;
            }
            for (Item it : sel) {
                if (it.isContainer()) {
                    cmds.add(SevenZip.test(it.fullPath, null));
                }
            }
            if (cmds.isEmpty()) {
                Ui.toast(this, getString(R.string.not_archive));
                return;
            }
        }
        startSequence("测试压缩包", cmds, null);
    }

    private void deleteFlow() {
        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            Ui.toast(this, getString(R.string.no_selection));
            return;
        }
        if (safMode) {
            deleteSafItems(sel);
            return;
        }
        if (archiveFile != null) {
            final List<String> names = new ArrayList<>();
            for (Item it : sel) {
                names.add(it.fullPath);
            }
            new AlertDialog.Builder(this)
                    .setTitle(R.string.action_delete)
                    .setMessage("从压缩包中删除选中的 " + names.size() + " 个条目？")
                    .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            List<String[]> cmds = new ArrayList<>();
                            cmds.add(SevenZip.remove(archiveFile.getAbsolutePath(), names));
                            startSequence("删除条目", cmds, new Runnable() {
                                @Override
                                public void run() {
                                    refresh();
                                }
                            });
                        }
                    })
                    .setNegativeButton(R.string.action_cancel, null)
                    .show();
            return;
        }
        if (!hasStorageAccess()) {
            // 没有「所有文件访问权限」时 File.delete() 会被系统静默拒绝，看起来就是"删不掉"
            new AlertDialog.Builder(this)
                    .setTitle("删除需要存储权限")
                    .setMessage("当前没有「所有文件访问权限」，系统会静默拒绝写入和删除。\n"
                            + "去授权后返回，再删一次即可。")
                    .setPositiveButton("去授权", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            requestStorageAccess();
                        }
                    })
                    .setNegativeButton(R.string.action_cancel, null)
                    .show();
            return;
        }
        final List<Item> target = new ArrayList<>(sel);
        new AlertDialog.Builder(this)
                .setTitle(R.string.action_delete)
                .setMessage(getString(R.string.delete_confirm, target.size()))
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        final List<String> fails = new ArrayList<>();
                        runBlocking("正在删除 " + target.size() + " 项…", new BlockingTask() {
                            @Override
                            public void run() {
                                for (Item it : target) {
                                    String err = deletePath(new File(it.fullPath));
                                    if (err != null) {
                                        fails.add("• " + it.name + "：" + err);
                                    }
                                }
                            }
                        }, null, new Runnable() {
                            @Override
                            public void run() {
                                keepScroll = true;
                                refresh();
                                if (fails.isEmpty()) {
                                    Ui.toast(MainActivity.this, "已删除 " + target.size() + " 项");
                                } else {
                                    showTextDialog("未能删除 " + fails.size() + " / " + target.size() + " 项",
                                            deleteFailureReport(fails, target));
                                }
                            }
                        });
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** 删一个文件或整棵目录；成功返回 null，失败返回给用户看的原因。 */
    private static String deletePath(File f) {
        if (!f.exists()) {
            return null;                 // 已经不在了，按成功算
        }
        String err = deleteQuiet(f);
        if (err == null || !f.exists()) {
            return null;
        }
        return err;
    }

    /** 真正的删除动作，把 errno 翻成人话，而不是把异常吞掉。 */
    private static String deleteQuiet(File f) {
        try {
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) {
                    for (File k : kids) {
                        String e = deleteQuiet(k);
                        if (e != null && k.exists()) {
                            return e;
                        }
                    }
                }
            }
            // 只读属主文件（0444）在部分 FUSE 实现上会拒绝 unlink，先补写权限再删
            //noinspection ResultOfMethodCallIgnored
            f.setWritable(true);
            java.nio.file.Files.deleteIfExists(f.toPath());
            return f.exists() ? "删除失败（原因未知）" : null;
        } catch (SecurityException se) {
            return "无权限（SecurityException：" + (se.getMessage() == null ? "被拒绝" : se.getMessage()) + "）";
        } catch (java.nio.file.AccessDeniedException ad) {
            return "权限不足（EACCES／EPERM）";
        } catch (java.nio.file.DirectoryNotEmptyException dn) {
            return "目录里还有删不掉的条目（ENOTEMPTY）";
        } catch (java.nio.file.FileSystemException fs) {
            return explainErrno(fs.getMessage());
        } catch (Exception e) {
            return explainErrno(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static String explainErrno(String msg) {
        if (msg == null) {
            return "删除失败";
        }
        String m = msg.toUpperCase(Locale.US);
        if (m.contains("EACCES") || m.contains("EPERM") || m.contains("PERMISSION DENIED")) {
            return "权限不足（EACCES）";
        }
        if (m.contains("EROFS") || m.contains("READ-ONLY")) {
            return "只读文件系统（EROFS）";
        }
        if (m.contains("EBUSY") || m.contains("BUSY")) {
            return "文件正被占用（EBUSY）";
        }
        if (m.contains("ENOSPC")) {
            return "存储空间不足（ENOSPC）";
        }
        if (m.contains("ENOENT")) {
            return "文件已不存在（ENOENT）";
        }
        return msg.replaceAll("^.*/", "").trim();
    }

    /** 失败清单 + 一句针对当前这批路径的可行建议。 */
    private String deleteFailureReport(List<String> fails, List<Item> target) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String line : fails) {
            if (shown++ >= 8) {
                sb.append("… 另有 ").append(fails.size() - 8).append(" 项同类失败\n");
                break;
            }
            sb.append(line).append('\n');
        }
        sb.append('\n');
        boolean otherAppData = false;
        boolean systemPath = false;
        for (Item it : target) {
            String p = it.fullPath == null ? "" : it.fullPath;
            if ((p.contains("/Android/data/") || p.contains("/Android/obb/"))
                    && !p.contains("/Android/data/" + getPackageName())
                    && !p.contains("/Android/obb/" + getPackageName())) {
                otherAppData = true;
            }
            if (p.startsWith("/system") || p.startsWith("/vendor") || p.startsWith("/product")
                    || p.startsWith("/apex") || p.startsWith("/data/")) {
                systemPath = true;
            }
        }
        if (systemPath) {
            sb.append("• 这些路径属于系统分区或应用私有目录，普通应用无权删除。\n");
        }
        if (otherAppData) {
            sb.append("• 其他应用的 Android/data、Android/obb 目录受系统保护，"
                    + "部分 ROM 即使开了「所有文件访问权限」也拒绝删除。\n");
        }
        if (!systemPath && !otherAppData) {
            sb.append("• 请确认「所有文件访问权限」仍处于开启状态"
                    + "（系统设置 → 应用 → 特殊权限）。\n");
            sb.append("• 若文件正被别的应用占用（下载中、正在播放），关掉后再删。\n");
        }
        return sb.toString().trim();
    }

    private static void deleteRecursive(File f) {
        deleteQuiet(f);
    }

    private void infoFlow() {
        if (safMode) {
            List<Item> sel = selectedItems();
            if (sel.size() == 1) {
                showSafProperties(sel.get(0));
            } else if (sel.isEmpty()) {
                Ui.toast(this, "选中一个条目查看属性");
            } else {
                Ui.toast(this, sel.size() + " 项已选中");
            }
            return;
        }
        if (archiveFile != null) {
            showArchiveInfo(archiveFile, archiveInfo);
            return;
        }
        List<Item> sel = selectedItems();
        if (sel.size() == 1 && sel.get(0).isArchive()) {
            final File f = new File(sel.get(0).fullPath);
            showBusyText("读取压缩包信息…", SevenZip.list(f.getAbsolutePath(), null), new TextCallback() {
                @Override
                public void onText(String text) {
                    showArchiveInfo(f, SevenZip.parseList(text));
                }
            });
            return;
        }
        if (sel.isEmpty()) {
            showProperties(currentDir);
        } else {
            showProperties(new File(sel.get(0).fullPath));
        }
    }

    private void showArchiveInfo(File f, SevenZip.ArchiveInfo info) {
        StringBuilder sb = new StringBuilder();
        sb.append("文件：").append(f.getAbsolutePath()).append('\n');
        sb.append("大小：").append(Ui.size(f.length())).append('\n');
        if (info != null) {
            sb.append("格式：").append(info.type).append('\n');
            if (!info.method.isEmpty()) {
                sb.append("方法：").append(info.method).append('\n');
            }
            if (info.headersSize >= 0) {
                sb.append("包头：").append(Ui.size(info.headersSize)).append('\n');
            }
            if (!info.solid.isEmpty()) {
                sb.append("固实：").append("+".equals(info.solid) ? "是" : "否").append('\n');
            }
            sb.append("条目：").append(info.items.size()).append(" 项\n");
            sb.append("解压后：").append(Ui.size(info.totalSize())).append('\n');
        }
        showTextDialog("压缩包信息", sb.toString());
    }

    private void showProperties(File f) {
        StringBuilder sb = new StringBuilder();
        sb.append("路径：").append(f.getAbsolutePath()).append('\n');
        sb.append("类型：").append(f.isDirectory() ? "文件夹" : "文件").append('\n');
        if (!f.isDirectory()) {
            sb.append("大小：").append(Ui.size(f.length())).append(" (").append(f.length()).append(" 字节)\n");
        }
        sb.append("修改时间：").append(Ui.date(f.lastModified())).append('\n');
        sb.append("可读：").append(f.canRead() ? "是" : "否").append('\n');
        sb.append("可写：").append(f.canWrite() ? "是" : "否");

        final File target = f;
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("属性")
                .setMessage(sb.toString())
                .setPositiveButton(R.string.action_close, null);
        if (!f.isDirectory()) {
            b.setNeutralButton("作为压缩包打开", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    openArchive(target, null);
                }
            });
        }
        b.show();
    }

    private void newFolderFlow() {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内无法新建文件夹");
            return;
        }
        if (safMode) {
            newSafFolder();
            return;
        }
        final EditText et = new EditText(this);
        et.setHint(R.string.new_folder_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_new_folder)
                .setView(et)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String n = et.getText().toString().trim();
                        if (n.isEmpty()) {
                            return;
                        }
                        File f = new File(currentDir, n);
                        if (f.mkdirs()) {
                            loadDir(currentDir);
                        } else {
                            Ui.toast(MainActivity.this, "创建失败");
                        }
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void threadsFlow() {
        final EditText et = new EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        int cur = getPreferences().getInt(K_THREADS, 0);
        et.setText(cur <= 0 ? "" : String.valueOf(cur));
        et.setHint("自动（" + Runtime.getRuntime().availableProcessors() + " 核）");
        new AlertDialog.Builder(this)
                .setTitle(R.string.threads)
                .setView(et)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String s = et.getText().toString().trim();
                        int v = 0;
                        try {
                            v = s.isEmpty() ? 0 : Integer.parseInt(s);
                        } catch (NumberFormatException ignored) {
                        }
                        getPreferences().edit().putInt(K_THREADS, Math.max(0, v)).apply();
                        Ui.toast(MainActivity.this, v <= 0 ? "使用自动线程数" : ("线程数：" + v));
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void aboutFlow() {
        showBusyText("读取 7-Zip 能力信息…", SevenZip.info(), new TextCallback() {
            @Override
            public void onText(String text) {
                String body = "7-Zip for Android\n"
                        + Sz.version() + "\n"
                        + "原生引擎：完整移植（全部格式 + 全部编解码器）\n"
                        + "Author of 7-Zip: Igor Pavlov\n"
                        + "License: GNU LGPL / unRAR restriction\n\n"
                        + "—— 7-Zip i 输出 ——\n" + text;
                showLongTextDialog("关于 7-Zip", body);
            }
        });
    }

    // --------------------------------------------------------------- dialog

    private interface TextCallback {
        void onText(String text);
    }

    private void showBusyText(String title, String[] args, final TextCallback cb) {
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("请稍候…")
                .setCancelable(false)
                .create();
        dlg.show();
        new SevenZip.Job(args, new SevenZip.Listener() {
            @Override
            public void onLine(String line) {
            }

            @Override
            public void onProgress(int percent, String currentFile) {
            }

            @Override
            public void onDone(int exitCode, String fullLog) {
                dlg.dismiss();
                cb.onText(fullLog);
            }
        }).setQuietLines(true).start();
    }

    private void showTextDialog(String title, String text) {
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 12));
        tv.setTextSize(13);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton(R.string.action_close, null)
                .show();
    }

    private void showLongTextDialog(String title, String text) {
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        tv.setTextSize(11);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton(R.string.action_close, null)
                .show();
    }

    // ------------------------------------------------------------- job flow

    private void startSequence(final String title, final List<String[]> cmds, final Runnable onSuccess) {
        if (job != null) {
            Ui.toast(this, "已有任务正在运行");
            return;
        }
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_progress, null);
        jobTitleView = v.findViewById(R.id.tvProgressTitle);
        jobPercentView = v.findViewById(R.id.tvPercent);
        jobFileView = v.findViewById(R.id.tvCurrentFile);
        jobLogView = v.findViewById(R.id.tvLog);
        jobBar = v.findViewById(R.id.pbProgress);
        jobScroll = v.findViewById(R.id.svLog);
        jobLogBuffer.setLength(0);
        jobLogView.setText("");
        jobCancelled = false;

        jobDialog = new AlertDialog.Builder(this)
                .setView(v)
                .setNegativeButton(R.string.action_cancel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        if (job != null) {
                            jobCancelled = true;
                            job.cancel();
                            jobTitleView.setText(R.string.cancel_requested);
                            jobPercentView.setText("");
                            d.dismiss();
                            job = null;
                        } else {
                            d.dismiss();
                        }
                    }
                })
                .create();
        jobDialog.setCancelable(false);
        jobDialog.show();

        runStep(title, cmds, 0, onSuccess);
    }

    private void runStep(final String title, final List<String[]> cmds, final int index,
                         final Runnable onSuccess) {
        final String[] args = cmds.get(index);
        final String stepTitle = cmds.size() > 1
                ? title + String.format(Locale.US, "  (%d/%d)", index + 1, cmds.size())
                : title;
        jobTitleView.setText(stepTitle);
        jobBar.setIndeterminate(true);
        jobBar.setProgress(0);
        jobPercentView.setText("");
        jobFileView.setText("");
        jobLogBuffer.setLength(0);
        jobLogView.setText("");

        job = new SevenZip.Job(args, new SevenZip.Listener() {
            @Override
            public void onLine(String line) {
                // 7-Zip prints one line per file; a 20 MB apk has thousands. Coalesce them into
                // one repaint per 150 ms instead of a setText per line (that pinned the UI thread
                // for minutes while testing big archives).
                synchronized (jobLogBuffer) {
                    jobLogBuffer.append(line).append('\n');
                    if (jobLogBuffer.length() > 8000) {
                        jobLogBuffer.delete(0, jobLogBuffer.length() - 5000);
                    }
                }
                scheduleJobFlush();
            }

            @Override
            public void onProgress(int percent, String currentFile) {
                pendingPercent = percent >= 0 ? percent : pendingPercent;
                if (currentFile != null && !currentFile.isEmpty()) {
                    pendingFile = currentFile;
                }
                scheduleJobFlush();
            }

            @Override
            public void onDone(int exitCode, String fullLog) {
                job = null;
                if (jobCancelled) {
                    jobCancelled = false;
                    if (jobDialog != null && jobDialog.isShowing()) {
                        jobDialog.dismiss();
                    }
                    Ui.toast(MainActivity.this, "已取消");
                    return;
                }
                if (exitCode == 0) {
                    if (index + 1 < cmds.size()) {
                        runStep(title, cmds, index + 1, onSuccess);
                        return;
                    }
                    if (jobDialog != null && jobDialog.isShowing()) {
                        jobDialog.dismiss();
                    }
                    Ui.toast(MainActivity.this, getString(R.string.done));
                    if (onSuccess != null) {
                        onSuccess.run();
                    }
                } else {
                    String reason = lastMeaningful(fullLog);
                    jobTitleView.setText(getString(R.string.failed_fmt, exitCode)
                            + (reason.isEmpty() ? "" : "：" + reason));
                    if (looksLikeAccessDenied(fullLog) && !hasStorageAccess()) {
                        jobFileView.setText("点此授予「所有文件访问权限」，然后重试");
                        jobFileView.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                requestStorageAccess();
                            }
                        });
                    }
                    jobBar.setIndeterminate(false);
                    jobBar.setProgress(0);
                    jobPercentView.setText("");
                    if (jobDialog != null && jobDialog.isShowing()) {
                        Button b = jobDialog.getButton(DialogInterface.BUTTON_NEGATIVE);
                        b.setText(R.string.action_close);
                        b.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                jobDialog.dismiss();
                            }
                        });
                    }
                }
            }
        });
        job.start();
    }

    private static boolean looksLikeAccessDenied(String log) {
        if (log == null) {
            return false;
        }
        String l = log.toLowerCase(Locale.ROOT);
        return l.contains("access is denied") || l.contains("permission denied")
                || l.contains("cannot open") || l.contains("拒绝访问")
                || l.contains("无法打开") || l.contains("无权");
    }

    private static String lastMeaningful(String log) {
        if (log == null) {
            return "";
        }
        String[] lines = log.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String s = lines[i].trim();
            if (s.isEmpty() || s.startsWith("7-Zip") || s.contains("Copyright")) {
                continue;
            }
            String loc = SevenZip.localize(s);
            if (loc.length() > 90) {
                loc = loc.substring(0, 90) + "…";
            }
            return loc;
        }
        return "";
    }

    private void exportToSdFlow() {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内的条目不能直接导出，请先解压到本地目录");
            return;
        }
        if (safMode) {
            Ui.toast(this, "当前就在 SD 卡目录里");
            return;
        }
        List<String> paths = new ArrayList<>();
        if (!selected.isEmpty()) {
            for (Item it : selectedItems()) {
                if (it.saf) {
                    continue;
                }
                paths.add(it.fullPath);
            }
        } else if (currentDir != null) {
            paths.add(currentDir.getAbsolutePath());
        }
        if (paths.isEmpty()) {
            Ui.toast(this, "先选中要导出的文件或文件夹");
            return;
        }
        clearSelection();
        String[] arr = paths.toArray(new String[0]);
        String root = safTree == null ? null : Saf.rootId(safTree);
        if (root == null) {
            pendingExport = arr;
            Ui.toast(this, "先选择一次 SD 卡目录，选完后会自动导出");
            pickSafTree();
            return;
        }
        exportPathsTo(arr, Saf.docUri(safTree, root));
    }

    // ------------------------------------------------------- volume selector

    private static final class Vol {
        String label;
        File dir;
        String uuid = "";
        boolean internal;
        boolean more;
        boolean sd;
    }

    /** Fills the dropdown above the toolbar: internal storage, every SD card / USB volume, "其他位置". */
    private List<String> volumeLabels = new ArrayList<>();

    private void buildVolumeSpinner() {
        boolean wasBusy = volumeSpinnerBusy;
        volumeSpinnerBusy = true;
        vols.clear();

        Vol internal = new Vol();
        internal.label = "内部存储";
        internal.internal = true;
        internal.dir = Environment.getExternalStorageDirectory();
        internal.uuid = "primary";
        vols.add(internal);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                for (StorageVolume v : sm.getStorageVolumes()) {
                    File dir = volumeDir(v);
                    if (dir == null) {
                        continue;
                    }
                    if (dir.getAbsolutePath().equals(internal.dir.getAbsolutePath())) {
                        continue;
                    }
                    Vol x = new Vol();
                    x.sd = true;
                    x.dir = dir;
                    String uuid = null;
                    try {
                        uuid = v.getUuid();
                    } catch (Exception ignored) {
                        // fall back to the mount folder name
                    }
                    x.uuid = TextUtils.isEmpty(uuid) ? dir.getName() : uuid;
                    String desc = null;
                    try {
                        desc = v.getDescription(this);
                    } catch (Exception ignored) {
                        // use a generic label
                    }
                    if (TextUtils.isEmpty(desc)) {
                        desc = "存储卡";
                    }
                    x.label = desc + " " + x.uuid;
                    vols.add(x);
                }
            }
        }

        Vol more = new Vol();
        more.label = "其他位置…";
        more.more = true;
        vols.add(more);

        List<String> labels = new ArrayList<>(vols.size());
        for (Vol v : vols) {
            labels.add(v.label);
        }
        if (labels.equals(volumeLabels) && spVolume.getAdapter() != null) {
            // 标签没变化就不要换 adapter：换 adapter 会让 Spinner 异步补发一次 onItemSelected，
            // 那次回调会把列表当成"切换了存储"重新加载，从外部应用返回时就表现为跳回顶部。
            syncVolumeSpinner();
            volumeSpinnerBusy = wasBusy;
            return;
        }
        volumeLabels = new ArrayList<>(labels);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spVolume.setAdapter(ad);
        syncVolumeSpinner();
        volumeSpinnerBusy = wasBusy;
    }

    /** Selects the volume that matches what the list currently shows, without triggering a switch. */
    private void syncVolumeSpinner() {
        if (spVolume == null || vols.isEmpty()) {
            return;
        }
        int index = 0;
        if (safMode || safTree != null && safDocId != null) {
            String root = safTree == null ? null : Saf.rootId(safTree);
            if (root != null) {
                int colon = root.indexOf(':');
                String uuid = colon > 0 ? root.substring(0, colon) : root;
                for (int i = 0; i < vols.size(); i++) {
                    Vol v = vols.get(i);
                    if (v.sd && uuid.equalsIgnoreCase(v.uuid)) {
                        index = i;
                        break;
                    }
                }
            }
        } else if (!safMode && currentDir != null) {
            String p = currentDir.getAbsolutePath();
            for (int i = 0; i < vols.size(); i++) {
                Vol v = vols.get(i);
                if (v.internal && (p.startsWith(Environment.getExternalStorageDirectory().getAbsolutePath())
                        || p.startsWith("/sdcard"))) {
                    index = i;
                    break;
                }
                if (v.sd && v.dir != null && p.startsWith(v.dir.getAbsolutePath())) {
                    index = i;
                    break;
                }
            }
        }
        boolean wasBusy = volumeSpinnerBusy;
        volumeSpinnerBusy = true;
        spVolume.setSelection(index, false);
        volumeSpinnerBusy = wasBusy;
    }

    private void switchToVolume(Vol v) {
        if (v == null) {
            return;
        }
        if (v.more) {
            buildVolumeSpinner();
            showVolumes();
            return;
        }
        if (isCurrentVolume(v)) {
            boolean busy = volumeSpinnerBusy;
            volumeSpinnerBusy = true;
            syncVolumeSpinner();
            volumeSpinnerBusy = busy;
            return;
        }
        if (v.internal) {
            loadDir(v.dir);
            return;
        }
        // removable volume: prefer the SAF granted folder when it belongs to this card
        Uri granted = treeForVolume(v.uuid);
        if (granted != null) {
            safTree = granted;
            enterSafRoot();
            return;
        }
        if (v.dir != null && v.dir.isDirectory() && v.dir.canRead()) {
            loadDir(v.dir);
            return;
        }
        Ui.toast(this, "这张卡需要系统授权后才能读写"); 
        pendingSafTarget = v.dir;
        pickSafTree();
    }

    /** True when the list already shows this volume, so selecting it must not reload anything. */
    private boolean isCurrentVolume(Vol v) {
        if (v == null || v.more) {
            return false;
        }
        if (v.internal) {
            return !safMode && currentDir != null && !isRemovableVolume(currentDir);
        }
        if (safMode && matchesSafVolume(v.uuid)) {
            return true;
        }
        if (!safMode && currentDir != null && v.dir != null) {
            String cur = currentDir.getAbsolutePath();
            String root = v.dir.getAbsolutePath();
            return cur.equals(root) || cur.startsWith(root + "/");
        }
        return false;
    }

    private boolean matchesSafVolume(String uuid) {
        return treeForVolume(uuid) != null;
    }

    // -------------------------------------------------------------- SAF mode

    private interface BlockingTask {
        void run() throws Exception;
    }

    private AlertDialog blockDialog;
    private TextView blockText;

    /** Runs work off the UI thread behind a small dialog; result is reported by toast. */
    private void runBlocking(final String title, final BlockingTask work, final String doneMessage,
                             final Runnable after) {
        if (blockDialog == null) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = Ui.dp(this, 18);
            box.setPadding(pad, pad, pad, pad);
            blockText = new TextView(this);
            blockText.setTextSize(13);
            box.addView(blockText);
            blockDialog = new AlertDialog.Builder(this)
                    .setTitle("请稍候")
                    .setView(box)
                    .setCancelable(false)
                    .setNegativeButton("隐藏窗口（任务继续）", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            d.dismiss();
                        }
                    })
                    .create();
        }
        blockText.setText(title);
        blockDialog.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String error = null;
                try {
                    work.run();
                } catch (Exception e) {
                    error = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                final String err = error;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (blockDialog != null && blockDialog.isShowing()) {
                            blockDialog.dismiss();
                        }
                        if (err != null) {
                            Ui.toast(MainActivity.this, "失败：" + err);
                            return;
                        }
                        if (doneMessage != null) {
                            Ui.toast(MainActivity.this, doneMessage);
                        }
                        if (after != null) {
                            after.run();
                        }
                    }
                });
            }
        }, "saf-task").start();
    }

    /**
     * SAF 授权是持久化的，但不是永久的：卸载重装、用户在系统设置里撤销、部分 ROM 刷机或
     * 换卡后，UriPermission 会被系统丢掉，而 bundle 里保存的 uri 字符串还在。这里校验一次，
     * 失效就清掉，避免后面所有删除/写入都静默失败。
     */
    private void restoreSafGrant() {
        safTrees.clear();
        safTree = null;
        safRel = "";

        java.util.Set<String> valid = new java.util.HashSet<>();
        for (android.content.UriPermission p : getContentResolver().getPersistedUriPermissions()) {
            if (p.isWritePermission()) {
                valid.add(p.getUri().toString());
            }
        }

        List<String> stored = new ArrayList<>();
        String multi = getPreferences().getString(K_SAF_TREES, null);
        if (!TextUtils.isEmpty(multi)) {
            for (String line : multi.split("\n")) {
                String u = line.trim();
                if (!u.isEmpty() && !stored.contains(u)) {
                    stored.add(u);
                }
            }
        }
        String legacy = getPreferences().getString(K_SAF_TREE, null);
        boolean hadLegacy = !TextUtils.isEmpty(legacy);
        if (hadLegacy && !stored.contains(legacy)) {
            stored.add(legacy);
        }

        List<String> keep = new ArrayList<>();
        for (String u : stored) {
            if (valid.contains(u)) {
                keep.add(u);
                safTrees.add(Uri.parse(u));
            }
        }
        android.content.SharedPreferences.Editor ed = getPreferences().edit();
        if (keep.isEmpty()) {
            ed.remove(K_SAF_TREES).remove(K_SAF_TREE).remove(K_SAF_LAST);
        } else {
            ed.putString(K_SAF_TREES, TextUtils.join("\n", keep)).remove(K_SAF_TREE);
        }
        ed.apply();

        if (safTrees.isEmpty()) {
            if (hadLegacy) {
                Ui.toast(this, "存储卡授权已失效，请重新授权一次");
            }
            return;
        }
        // 优先选当前目录所在那张卡的授权
        String uuid = currentDir == null ? null : volumeUuidOf(currentDir);
        Uri preferred = uuid == null ? null : treeForVolume(uuid);
        safTree = preferred != null ? preferred : safTrees.get(0);
    }

    // ------------------------------------------------------- SAF grants util

    /** /storage/XXXX-XXXX/... → XXXX-XXXX；内部存储或普通路径返回 null。 */
    private static String volumeUuidOf(File dir) {
        if (dir == null) {
            return null;
        }
        String p = dir.getAbsolutePath();
        if (!p.startsWith("/storage/")) {
            return null;
        }
        String rest = p.substring("/storage/".length());
        int slash = rest.indexOf('/');
        String first = slash < 0 ? rest : rest.substring(0, slash);
        if (first.isEmpty() || "emulated".equals(first) || "self".equals(first)) {
            return null;
        }
        return first;
    }

    private static String treeVolume(Uri tree) {
        String root = Saf.rootId(tree);
        if (root == null) {
            return null;
        }
        int colon = root.indexOf(':');
        return colon > 0 ? root.substring(0, colon) : root;
    }

    private Uri treeForVolume(String uuid) {
        if (TextUtils.isEmpty(uuid)) {
            return null;
        }
        for (Uri t : safTrees) {
            if (uuid.equalsIgnoreCase(treeVolume(t))) {
                return t;
            }
        }
        return null;
    }

    private void addSafTree(Uri uri) {
        for (Uri u : safTrees) {
            if (u.equals(uri)) {
                safTree = uri;
                return;
            }
        }
        safTrees.add(uri);
        List<String> lines = new ArrayList<>();
        for (Uri u : safTrees) {
            lines.add(u.toString());
        }
        getPreferences().edit().putString(K_SAF_TREES, TextUtils.join("\n", lines)).apply();
        safTree = uri;
    }

    private void saveLastSaf() {
        if (safTree == null) {
            return;
        }
        String uuid = treeVolume(safTree);
        getPreferences().edit()
                .putString(K_SAF_LAST, (uuid == null ? "" : uuid) + "\t" + safRel).apply();
    }

    /**
     * 把一个物理路径映射到已授权的 SAF 树里并直接打开——用户已经授权过整张卡，
     * 就不该为每进一个子目录再点一次授权。
     */
    private boolean tryOpenSafPath(File dir) {
        String uuid = volumeUuidOf(dir);
        if (uuid == null) {
            return false;
        }
        Uri tree = treeForVolume(uuid);
        if (tree == null) {
            return false;
        }
        String prefix = "/storage/" + uuid;
        String p = dir.getAbsolutePath();
        String rel;
        if (p.equals(prefix)) {
            rel = "";
        } else if (p.startsWith(prefix + "/")) {
            rel = p.substring(prefix.length() + 1);
        } else {
            return false;
        }
        // 用户当初可能只授权了卡里的某个子目录（root id = "UUID:Music"），先把这个前缀去掉
        String rootId = Saf.rootId(tree);
        if (rootId != null) {
            int colon = rootId.indexOf(':');
            String sub = colon >= 0 ? rootId.substring(colon + 1) : "";
            if (!sub.isEmpty()) {
                if (rel.equals(sub)) {
                    rel = "";
                } else if (rel.startsWith(sub + "/")) {
                    rel = rel.substring(sub.length() + 1);
                } else {
                    return false;
                }
            }
        }
        return openSafPath(tree, rel);
    }

    /** 打开授权树内相对路径 rel 的目录；路径不存在返回 false。 */
    private boolean openSafPath(Uri tree, String rel) {
        String root = Saf.rootId(tree);
        if (root == null) {
            return false;
        }
        String cur = root;
        String name = Saf.nameOf(getContentResolver(), Saf.docUri(tree, root));
        List<String> ancIds = new ArrayList<>();
        List<String> ancNames = new ArrayList<>();
        if (!TextUtils.isEmpty(rel)) {
            for (String seg : rel.split("/")) {
                if (seg.isEmpty()) {
                    continue;
                }
                String child = Saf.findChild(getContentResolver(), tree, cur, seg);
                if (child == null) {
                    return false;
                }
                ancIds.add(cur);
                ancNames.add(name);
                cur = child;
                name = seg;
            }
        }
        safTree = tree;
        safRel = rel == null ? "" : rel;
        safStack.clear();
        safNameStack.clear();
        for (int i = 0; i < ancIds.size(); i++) {
            safStack.push(ancIds.get(i));
            safNameStack.push(ancNames.get(i));
        }
        loadSaf(cur, name, false);
        saveLastSaf();
        return true;
    }

    /** 授权管理：浏览 / 再授权 / 撤销，全部收在一个入口里。 */
    private void safGrantMenu() {
        if (safTrees.isEmpty()) {
            pickSafTree();
            return;
        }
        final String[] items = {"浏览已授权的存储卡", "再授权一张卡或一个目录",
                "申请“所有文件访问权限”（有则彻底不用授权）", "撤销全部授权"};
        new AlertDialog.Builder(this)
                .setTitle("外置存储授权（" + safTrees.size() + " 个）")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            enterSafRoot();
                        } else if (which == 1) {
                            pickSafTree();
                        } else if (which == 2) {
                            requestStorageAccess();
                        } else {
                            revokeSafGrants();
                        }
                    }
                })
                .setNegativeButton(R.string.action_close, null)
                .show();
    }

    private void revokeSafGrants() {
        for (Uri t : new ArrayList<>(safTrees)) {
            try {
                getContentResolver().releasePersistableUriPermission(t,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
                // already gone
            }
        }
        boolean wasSaf = safMode;
        safTrees.clear();
        safTree = null;
        safRel = "";
        getPreferences().edit().remove(K_SAF_TREES).remove(K_SAF_TREE)
                .remove(K_SAF_NAME).remove(K_SAF_LAST).apply();
        Ui.toast(this, "已撤销全部外置存储授权");
        if (wasSaf) {
            loadDir(Environment.getExternalStorageDirectory());
        }
    }

    private void pickSafTree() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        // 把系统选择器直接停在当前这张卡上，少点几层
        String uuid = volumeUuidOf(pendingSafTarget != null ? pendingSafTarget : currentDir);
        if (uuid != null) {
            try {
                i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                        DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents", uuid + ":"));
            } catch (Exception ignored) {
                // 选择器不支持就用默认位置
            }
        }
        try {
            startActivityForResult(i, REQ_SAF_TREE);
        } catch (Exception e) {
            Ui.toast(this, "系统没有提供文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SAF_TREE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            pendingExport = null;
            return;
        }
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {
            // some providers only keep the session grant, still usable now
        }
        String root = Saf.rootId(uri);
        if (root == null) {
            Ui.toast(this, "授权无效，请重试");
            return;
        }
        String name = Saf.nameOf(getContentResolver(), Saf.docUri(uri, root));
        addSafTree(uri);
        getPreferences().edit().putString(K_SAF_NAME, name).apply();
        safRel = "";
        File want = pendingSafTarget;
        pendingSafTarget = null;
        if (want != null && tryOpenSafPath(want)) {
            // 用户选的是这张卡（或其上级），直接落到刚才进不去的目录
        } else {
            loadSaf(root, name, true);
        }
        Ui.toast(this, "已记住授权：以后进入这张卡不再需要重复授权");
        if (pendingExport != null) {
            String[] paths = pendingExport;
            pendingExport = null;
            exportPathsTo(paths, Saf.docUri(uri, root));
        }
    }

    /** 打开已授权的目录；一次都没授权过才弹系统选择器。 */
    private void enterSafRoot() {
        if (safTrees.isEmpty()) {
            pickSafTree();
            return;
        }
        Uri tree = null;
        String uuid = currentDir == null ? null : volumeUuidOf(currentDir);
        if (uuid != null) {
            tree = treeForVolume(uuid);
        }
        if (tree == null) {
            tree = safTree != null ? safTree : safTrees.get(0);
        }
        safTree = tree;
        String root = Saf.rootId(tree);
        if (root == null) {
            pickSafTree();
            return;
        }
        // 上次就在这张卡的某个子目录里，直接回去
        String last = getPreferences().getString(K_SAF_LAST, null);
        if (!TextUtils.isEmpty(last)) {
            String[] parts = last.split("\t", 2);
            String treeUuid = treeVolume(tree);
            if (parts.length == 2 && treeUuid != null && treeUuid.equalsIgnoreCase(parts[0])
                    && !parts[1].isEmpty() && openSafPath(tree, parts[1])) {
                return;
            }
        }
        loadSaf(root, Saf.nameOf(getContentResolver(), Saf.docUri(tree, root)), true);
        safRel = "";
        saveLastSaf();
    }

    private void loadSaf(String docId, String name, boolean resetStack) {
        if (docId == null || safTree == null) {
            return;
        }
        if (!restoringLoc && !safMode) {
            crossLoc = currentLoc();     // 从内部存储进 SD 卡：记住内部目录
        }
        if (resetStack) {
            safStack.clear();
            safNameStack.clear();
        }
        safMode = true;
        archiveFile = null;
        archiveInfo = null;
        safDocId = docId;
        safName = name;
        List<Item> out = Saf.list(getContentResolver(), safTree, docId);
        if (!showHidden) {
            List<Item> keep = new ArrayList<>();
            for (Item it : out) {
                if (!it.name.startsWith(".")) {
                    keep.add(it);
                }
            }
            out = keep;
        }
        sortItems(out);
        setItems(out);
        updatePathBar();
        tvTitle.setText(R.string.app_name);
        syncVolumeSpinner();
    }

    private Uri currentSafDir() {
        return safDocId == null || safTree == null ? null : Saf.docUri(safTree, safDocId);
    }

    private File safStageDir() {
        File dir = new File(getCacheDir(), "safstage_" + System.currentTimeMillis());
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private void deleteSafItems(final List<Item> sel) {
        if (sel.isEmpty()) {
            Ui.toast(this, getString(R.string.no_selection));
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.action_delete)
                .setMessage("从 SD 卡删除选中的 " + sel.size() + " 项？\n系统授权目录里的删除是立即生效的。")
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        runBlocking("正在删除…", new BlockingTask() {
                            @Override
                            public void run() throws Exception {
                                StringBuilder reasons = new StringBuilder();
                                String treeRoot = Saf.rootId(safTree);
                                int failed = 0;
                                for (Item it : sel) {
                                    if (treeRoot != null && treeRoot.equals(it.docId)) {
                                        failed++;
                                        reasons.append(it.name).append("：授权目录本身不能删除\n");
                                        continue;
                                    }
                                    try {
                                        Saf.deleteOrThrow(getContentResolver(),
                                                Saf.docUri(safTree, it.docId));
                                    } catch (SecurityException se) {
                                        throw new SecurityException(se.getMessage());
                                    } catch (Exception e) {
                                        failed++;
                                        reasons.append(it.name).append("：")
                                                .append(e.getMessage() == null ? "失败" : e.getMessage())
                                                .append('\n');
                                    }
                                }
                                if (failed > 0) {
                                    throw new Exception(reasons.toString().trim());
                                }
                            }
                        }, "已删除 " + sel.size() + " 项", new Runnable() {
                            @Override
                            public void run() {
                                refresh();
                            }
                        });
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void newSafFolder() {
        final EditText et = new EditText(this);
        et.setHint(R.string.new_folder_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_new_folder)
                .setView(et)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        final String n = et.getText().toString().trim();
                        if (n.isEmpty() || currentSafDir() == null) {
                            return;
                        }
                        runBlocking("正在创建…", new BlockingTask() {
                            @Override
                            public void run() throws Exception {
                                if (Saf.createDir(getContentResolver(), currentSafDir(), n) == null) {
                                    throw new Exception("系统拒绝创建文件夹");
                                }
                            }
                        }, "已创建 " + n, new Runnable() {
                            @Override
                            public void run() {
                                refresh();
                            }
                        });
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** Copies one SAF entry (or a whole SAF folder) into the last real directory. */
    private void copySafToInternal(final Item it) {
        final File dest = internalTargetDir();
        if (dest == null) {
            Ui.toast(this, "先进入一次内部存储目录，再回来复制");
            return;
        }
        runBlocking("正在复制到内部存储…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                Saf.copyDocToDir(getContentResolver(), safTree, it.docId, dest);
            }
        }, "已复制到 " + dest.getAbsolutePath(), null);
    }

    private File internalTargetDir() {
        String last = getPreferences().getString(K_PATH, null);
        if (!TextUtils.isEmpty(last)) {
            File f = new File(last);
            if (f.isDirectory() && f.canWrite()) {
                return f;
            }
        }
        File dl = new File(Environment.getExternalStorageDirectory(), "Download");
        if (dl.isDirectory()) {
            return dl;
        }
        return getExternalFilesDir(null);
    }

    private void showSafProperties(Item it) {
        StringBuilder sb = new StringBuilder();
        sb.append("名称：").append(it.name).append('\n');
        sb.append("类型：").append(it.dir ? "文件夹" : "文件").append('\n');
        if (!it.dir) {
            sb.append("大小：").append(Ui.size(it.size)).append(" (").append(it.size).append(" 字节)").append('\n');
        }
        sb.append("修改时间：").append(Ui.date(it.modified)).append('\n');
        sb.append("位置：SD 卡");
        showTextDialog("属性", sb.toString());
    }

    /** 7-Zip needs a real path: stage the document in the cache first. */
    private File stageSafItem(Item it) throws Exception {
        File dir = safStageDir();
        File staged = Saf.stage(getContentResolver(), safTree, it, dir);
        if (it.dir) {
            staged = new File(dir, it.name);
        }
        return staged;
    }

    private int runSzBlocking(String[] args) {
        final StringBuilder log = new StringBuilder();
        int code = Sz.run(args, new Sz.OutputCallback() {
            @Override
            public void onOutput(byte[] chunk) {
                synchronized (log) {
                    log.append(new String(chunk, java.nio.charset.StandardCharsets.UTF_8));
                    if (log.length() > 8000) {
                        log.delete(0, log.length() - 4000);
                    }
                }
            }
        });
        lastSzLog = log.toString();
        return code;
    }

    private String lastSzLog = "";

    /** Extracts one archive that lives on the SD card into the current SD card folder. */
    private void extractSafItem(final Item it) {
        extractSafItem(it, null);
    }

    /** @param subDir null = straight into the current folder, otherwise into a new subfolder */
    private void extractSafItem(final Item it, final String subDir) {
        final Uri parent = currentSafDir();
        if (parent == null) {
            return;
        }
        runBlocking("正在解压到 SD 卡…\n" + it.name, new BlockingTask() {
            @Override
            public void run() throws Exception {
                File stage = safStageDir();
                File archive = Saf.stage(getContentResolver(), safTree, it, stage);
                File out = new File(stage, "out");
                if (!out.mkdirs()) {
                    throw new Exception("无法创建临时目录");
                }
                int code = runSzBlocking(new String[]{"x", archive.getAbsolutePath(),
                        "-o" + out.getAbsolutePath(), "-y", "-sccUTF-8", "-bso0", "-bsp0"});
                if (code != 0) {
                    throw new Exception("7-Zip 退出码 " + code + "：" + lastMeaningful(lastSzLog));
                }
                Uri dest = parent;
                if (subDir != null && !subDir.isEmpty()) {
                    Uri made = Saf.createDir(getContentResolver(), parent, subDir);
                    if (made == null) {
                        throw new Exception("无法创建文件夹 " + subDir);
                    }
                    dest = made;
                }
                Saf.copyTreeInto(getContentResolver(), dest, out);
                Saf.deleteTree(stage);
            }
        }, subDir == null ? "已解压到 SD 卡" : "已解压到 " + subDir, new Runnable() {
            @Override
            public void run() {
                keepScroll = true;
                refresh();
            }
        });
    }

    private void extractSafSelected() {
        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            Ui.toast(this, getString(R.string.no_selection));
            return;
        }
        final Uri parent = currentSafDir();
        final List<Item> archives = new ArrayList<>();
        for (Item it : sel) {
            if (it.isContainer()) {
                archives.add(it);
            }
        }
        if (archives.isEmpty()) {
            Ui.toast(this, getString(R.string.not_archive));
            return;
        }
        if (archives.size() == 1) {
            extractSafItem(archives.get(0));
            return;
        }
        runBlocking("正在解压 " + archives.size() + " 个压缩包…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                StringBuilder errors = new StringBuilder();
                for (Item it : archives) {
                    File stage = safStageDir();
                    File archive = Saf.stage(getContentResolver(), safTree, it, stage);
                    File out = new File(stage, "out");
                    if (!out.mkdirs()) {
                        continue;
                    }
                    int code = runSzBlocking(new String[]{"x", archive.getAbsolutePath(),
                            "-o" + out.getAbsolutePath(), "-y", "-sccUTF-8", "-bso0", "-bsp0"});
                    if (code == 0) {
                        Saf.copyTreeInto(getContentResolver(), parent, out);
                    } else {
                        errors.append(it.name).append(" 退出码 ").append(code).append('\n');
                    }
                    Saf.deleteTree(stage);
                }
                if (errors.length() > 0) {
                    throw new Exception(errors.toString().trim());
                }
            }
        }, "解压完成", new Runnable() {
            @Override
            public void run() {
                refresh();
            }
        });
    }

    private void testSafSelected() {
        List<Item> sel = selectedItems();
        if (sel.isEmpty()) {
            Ui.toast(this, getString(R.string.no_selection));
            return;
        }
        final List<Item> archives = new ArrayList<>();
        for (Item it : sel) {
            if (it.isContainer()) {
                archives.add(it);
            }
        }
        if (archives.isEmpty()) {
            Ui.toast(this, getString(R.string.not_archive));
            return;
        }
        runBlocking("正在测试…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                StringBuilder report = new StringBuilder();
                for (Item it : archives) {
                    File stage = safStageDir();
                    File archived = Saf.stage(getContentResolver(), safTree, it, stage);
                    int code = runSzBlocking(new String[]{"t", archived.getAbsolutePath(),
                            "-sccUTF-8", "-bso0", "-bsp0"});
                    report.append(it.name).append("：")
                            .append(code == 0 ? "OK" : "失败（退出码 " + code + "）").append('\n');
                    Saf.deleteTree(stage);
                }
                resultText = report.toString().trim();
            }
        }, null, new Runnable() {
            @Override
            public void run() {
                showTextDialog("测试结果", resultText);
            }
        });
    }

    private String resultText = "";

    /** Compresses the SAF selection (or the whole folder) into the current SD card folder. */
    /** stage -> 7z a -> write back into the granted SD card folder */
    private void compressSafSources(final List<Item> sources, final String archiveName,
                                    final String fmt, final int level, final String pass,
                                    final boolean encNames) {
        final File stage = safStageDir();
        final List<String> staged = new ArrayList<>();
        runBlocking("正在暂存到缓存…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                for (Item it : sources) {
                    File f = Saf.stage(getContentResolver(), safTree, it, stage);
                    staged.add(f.getAbsolutePath());
                }
            }
        }, null, new Runnable() {
            @Override
            public void run() {
                final File target = new File(stage, archiveName);
                List<String[]> cmds = buildAddCommands(target, fmt, level, pass, encNames, null, staged);
                final Uri parent = currentSafDir();
                startSequence("添加 " + archiveName, cmds, new Runnable() {
                    @Override
                    public void run() {
                        if (tarTemp != null) {
                            //noinspection ResultOfMethodCallIgnored
                            tarTemp.delete();
                            tarTemp = null;
                        }
                        if (parent == null || !target.exists()) {
                            Saf.deleteTree(stage);
                            refresh();
                            return;
                        }
                        runBlocking("正在写入 SD 卡…", new BlockingTask() {
                            @Override
                            public void run() throws Exception {
                                Saf.copyFileInto(getContentResolver(), parent, target);
                                Saf.deleteTree(stage);
                            }
                        }, "已保存到 SD 卡：" + archiveName, new Runnable() {
                            @Override
                            public void run() {
                                refresh();
                            }
                        });
                    }
                });
            }
        });
    }

    private void addSafFlow() {
        final List<Item> sel = selectedItems();
        final List<Item> sources = new ArrayList<>(sel.isEmpty() ? items : sel);
        if (sources.isEmpty()) {
            Ui.toast(this, "这个文件夹是空的，没有可压缩的内容");
            return;
        }
        String base = sel.size() == 1 ? stripExt(sel.get(0).name) : "archive";

        View v = LayoutInflater.from(this).inflate(R.layout.dialog_add, null);
        final EditText etName = v.findViewById(R.id.etName);
        final Spinner spFormat = v.findViewById(R.id.spFormat);
        final Spinner spLevel = v.findViewById(R.id.spLevel);
        final EditText etPass = v.findViewById(R.id.etPassword);
        final CheckBox cbNames = v.findViewById(R.id.cbEncryptNames);
        final EditText etSplit = v.findViewById(R.id.etSplit);

        final String[] formats = {"7z", "zip", "tar", "tar.gz", "tar.xz", "tar.bz2", "gz", "xz", "bz2", "wim"};
        spFormat.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, formats));
        spLevel.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{getString(R.string.lvl_store) + " (0)",
                        getString(R.string.lvl_fastest) + " (1)",
                        getString(R.string.lvl_fast) + " (3)",
                        getString(R.string.lvl_normal) + " (5)",
                        getString(R.string.lvl_max) + " (7)",
                        getString(R.string.lvl_ultra) + " (9)"}));
        spLevel.setSelection(3);
        etName.setText(base + ".7z");
        etSplit.setVisibility(View.GONE);

        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_add_title)
                .setView(v)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        if (name.isEmpty()) {
                            Ui.toast(MainActivity.this, "请填写压缩包文件名");
                            return;
                        }
                        final String fmt = formats[spFormat.getSelectedItemPosition()];
                        final int level = new int[]{0, 1, 3, 5, 7, 9}[spLevel.getSelectedItemPosition()];
                        final String pass = etPass.getText().toString();
                        final boolean encNames = cbNames.isChecked();
                        if (!name.toLowerCase(Locale.ROOT).endsWith("." + fmt)) {
                            name = name + "." + fmt;
                        }
                        final String archiveName = name;
                        compressSafSources(sources, archiveName, fmt, level, pass, encNames);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** Copies real paths (files or folders) into a granted folder. */
    private void exportPathsTo(final String[] paths, final Uri parent) {
        if (parent == null) {
            return;
        }
        runBlocking("正在导出到 SD 卡…", new BlockingTask() {
            @Override
            public void run() throws Exception {
                boolean any = false;
                for (String p : paths) {
                    File f = new File(p);
                    if (!f.exists()) {
                        continue;
                    }
                    any = true;
                    if (f.isDirectory()) {
                        Saf.copyDirInto(getContentResolver(), parent, f);
                    } else {
                        Saf.copyFileInto(getContentResolver(), parent, f);
                    }
                }
                if (!any) {
                    throw new Exception("源文件不存在");
                }
            }
        }, "已导出到 SD 卡", new Runnable() {
            @Override
            public void run() {
                if (safMode) {
                    refresh();
                }
            }
        });
    }

    // -------------------------------------------------------------- volumes

    /** Lists internal storage, every removable volume (SD cards, USB OTG) and the raw mount root. */
    private void showVolumes() {
        final List<String> labels = new ArrayList<>();
        final List<String> paths = new ArrayList<>();

        File internal = Environment.getExternalStorageDirectory();
        labels.add("内部存储\n  " + internal.getAbsolutePath() + "\n  " + describeVolume(internal));
        paths.add(internal.getAbsolutePath());

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                for (StorageVolume v : sm.getStorageVolumes()) {
                    File dir = volumeDir(v);
                    if (dir == null) {
                        continue;
                    }
                    if (dir.getAbsolutePath().equals(internal.getAbsolutePath())) {
                        continue;
                    }
                    String name;
                    try {
                        name = v.getDescription(this);
                    } catch (Exception e) {
                        name = dir.getName();
                    }
                    String state;
                    try {
                        state = v.getState();
                    } catch (Exception e) {
                        state = "?";
                    }
                    if (TextUtils.isEmpty(name)) {
                        name = dir.getName();
                    }
                    if (!"mounted".equals(state)) {
                        labels.add(name + "\n  " + dir.getAbsolutePath() + "\n  状态：" + state + "（未挂载）");
                    } else {
                        labels.add(name + "\n  " + dir.getAbsolutePath() + "\n  " + describeVolume(dir));
                    }
                    paths.add(dir.getAbsolutePath());
                }
            }
        }

        File storage = new File("/storage");
        labels.add("根挂载点\n  /storage\n  " + describeVolume(storage));
        paths.add("/storage");

        if (safTrees.isEmpty()) {
            labels.add("SD 卡（系统选择器授权）\n  未授权 · 点此选择 SD 卡并允许访问");
        } else {
            StringBuilder names = new StringBuilder();
            for (Uri t : safTrees) {
                String rootId = Saf.rootId(t);
                String n = rootId == null ? "?"
                        : Saf.nameOf(getContentResolver(), Saf.docUri(t, rootId));
                if (names.length() > 0) {
                    names.append("、");
                }
                names.append(n);
            }
            labels.add("SD 卡（系统选择器授权）\n  已授权 " + safTrees.size() + " 个：" + names);
        }
        paths.add(null);

        new AlertDialog.Builder(this)
                .setTitle("存储设备")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String target = paths.get(which);
                        if (target == null) {
                            enterSafRoot();
                            return;
                        }
                        File f = new File(target);
                        if (!f.isDirectory()) {
                            Ui.toast(MainActivity.this, "无法进入 " + target);
                            return;
                        }
                        loadDir(f);
                    }
                })
                .setNeutralButton("授权/刷新", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        requestStorageAccess();
                    }
                })
                .setNegativeButton(R.string.action_close, null)
                .show();
    }

    private File volumeDir(StorageVolume v) {
        File dir = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                dir = v.getDirectory();
            } catch (Exception ignored) {
                // fall through to the uuid based path
            }
        }
        if (dir == null) {
            String uuid = null;
            try {
                uuid = v.getUuid();
            } catch (Exception ignored) {
                // ignore
            }
            if (!TextUtils.isEmpty(uuid)) {
                File f = new File("/storage/" + uuid);
                if (f.isDirectory()) {
                    dir = f;
                }
            }
        }
        return dir;
    }

    private String describeVolume(File dir) {
        String writable = probeWritable(dir) ? "可写" : "只读或无权写入";
        if (!dir.exists()) {
            return "不存在 · " + writable;
        }
        return "可用 " + Ui.size(dir.getUsableSpace()) + " / 共 " + Ui.size(dir.getTotalSpace())
                + " · " + writable;
    }

    /** Creates and removes a tiny file, so the report reflects real write access instead of guesses. */
    private boolean probeWritable(File dir) {
        File probe = new File(dir, ".sevenzip_probe_" + System.currentTimeMillis());
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(probe);
            out.write(0x37);
            out.flush();
            out.close();
            out = null;
            return probe.delete() || !probe.exists();
        } catch (Exception e) {
            return false;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
            if (probe.exists()) {
                //noinspection ResultOfMethodCallIgnored
                probe.delete();
            }
        }
    }

    // ------------------------------------------------------- preview / hash

    private static final String[] IMAGE_EXT = {"png", "jpg", "jpeg", "gif", "bmp", "webp"};
    private static final String[] TEXT_EXT = {"txt", "md", "log", "ini", "cfg", "conf", "json",
            "xml", "yml", "yaml", "csv", "properties", "html", "htm", "css", "js", "java", "kt",
            "c", "h", "cpp", "hpp", "cc", "py", "sh", "bat", "sql", "gradle", "mk", "pro", "toml",
            "srt", "ass", "vtt", "patch", "diff", "gitignore", "license", "readme"};

    private static boolean inList(String ext, String[] list) {
        for (String s : list) {
            if (s.equals(ext)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isImageName(String name) {
        return inList(Item.extOf(name), IMAGE_EXT);
    }

    private static boolean isTextName(String name) {
        return inList(Item.extOf(name), TEXT_EXT);
    }

    /** 只有图片和文本走内置预览，其余交给外部应用。 */
    private boolean isPreviewable(String name) {
        return isImageName(name) || isTextName(name);
    }

    /** 7-Zip 的 rn 命令：直接改压缩包内的条目名，不重新打包。 */
    private void renameInArchiveFlow(final Item it) {
        if (archiveFile == null) {
            return;
        }
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(it.name);
        et.setSelection(et.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("重命名（包内）")
                .setView(et)
                .setPositiveButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String nn = et.getText().toString().trim();
                        if (nn.isEmpty() || nn.contains("/") || nn.contains("\\")) {
                            Ui.toast(MainActivity.this, "名称不合法（不能为空或包含 / \\）");
                            return;
                        }
                        if (nn.equals(it.name)) {
                            return;
                        }
                        String full = it.fullPath;
                        int slash = full.lastIndexOf('/');
                        String target = slash >= 0 ? full.substring(0, slash + 1) + nn : nn;
                        List<String[]> cmds = new ArrayList<>();
                        cmds.add(SevenZip.rename(archiveFile.getAbsolutePath(), full, target,
                                passwords.get(archiveFile.getAbsolutePath())));
                        startSequence("重命名 " + it.name, cmds, new Runnable() {
                            @Override
                            public void run() {
                                refresh();
                            }
                        });
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void previewFlow(final Item it) {
        if (it.dir) {
            Ui.toast(this, "文件夹不能预览");
            return;
        }
        if (archiveFile != null) {
            // 压缩包内条目：先解到缓存目录，再按普通文件预览
            final File tmp = newTempDir("preview");
            List<String[]> cmds = new ArrayList<>();
            cmds.add(SevenZip.extract(archiveFile.getAbsolutePath(), tmp, 0,
                    passwords.get(archiveFile.getAbsolutePath()),
                    Collections.singletonList(it.fullPath)));
            startSequence("提取 " + it.name, cmds, new Runnable() {
                @Override
                public void run() {
                    File out = new File(tmp, it.fullPath);
                    if (!out.isFile()) {
                        Ui.toast(MainActivity.this, "提取失败，无法预览");
                        return;
                    }
                    previewFile(out);
                }
            });
            return;
        }
        if (it.saf) {
            Ui.toast(this, "SD 卡授权目录内的文件请先复制到内部存储再预览");
            return;
        }
        previewFile(new File(it.fullPath));
    }

    private void openWithOtherApp(final Item it) {
        if (it.saf) {
            openSafItem(it);
            return;
        }
        if (archiveFile != null) {
            final File tmp = newTempDir("open");
            List<String[]> cmds = new ArrayList<>();
            cmds.add(SevenZip.extract(archiveFile.getAbsolutePath(), tmp, 0,
                    passwords.get(archiveFile.getAbsolutePath()),
                    Collections.singletonList(it.fullPath)));
            startSequence("提取 " + it.name, cmds, new Runnable() {
                @Override
                public void run() {
                    File out = new File(tmp, it.fullPath);
                    if (!out.isFile()) {
                        Ui.toast(MainActivity.this, "提取失败");
                        return;
                    }
                    viewExternally(out);
                }
            });
            return;
        }
        viewExternally(new File(it.fullPath));
    }

    private File newTempDir(String kind) {
        File base = new File(getCacheDir(), kind);
        deleteRecursive(base);
        //noinspection ResultOfMethodCallIgnored
        base.mkdirs();
        return base;
    }

    private void previewFile(final File f) {
        if (f == null || !f.isFile()) {
            Ui.toast(this, "文件不存在");
            return;
        }
        if (isImageName(f.getName())) {
            showImagePreview(f);
            return;
        }
        if (f.length() > 4L * 1024 * 1024) {
            Ui.toast(this, "文件超过 4 MB，内置预览已跳过，请用外部应用打开");
            return;
        }
        byte[] data;
        try {
            data = readHead(f, 1024 * 1024);
        } catch (Exception e) {
            Ui.toast(this, "读取失败：" + e.getMessage());
            return;
        }
        if (looksBinary(data)) {
            Ui.toast(this, "二进制文件不支持内置预览");
            return;
        }
        String text = decodeText(data);
        if (f.length() > data.length) {
            text = text + "\n\n…（仅显示前 " + Ui.size(data.length) + "，完整内容请用外部应用打开）";
        }
        if (text.trim().isEmpty()) {
            text = "（空文件）";
        }
        showTextDialog(f.getName() + " · " + Ui.size(f.length()), text);
    }

    private static byte[] readHead(File f, int max) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            int len = (int) Math.min(f.length(), max);
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            if (off == len) {
                return buf;
            }
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        } finally {
            in.close();
        }
    }

    private static boolean looksBinary(byte[] data) {
        int limit = Math.min(data.length, 8192);
        for (int i = 0; i < limit; i++) {
            if (data[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /** UTF-8 严格解码，失败再退到 GB18030，最后 ISO-8859-1。 */
    private static String decodeText(byte[] data) {
        try {
            java.nio.charset.CharsetDecoder dec = java.nio.charset.StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            return dec.decode(java.nio.ByteBuffer.wrap(data)).toString();
        } catch (Exception ignored) {
            // fall through
        }
        try {
            return new String(data, "GB18030");
        } catch (Exception ignored) {
            return new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
        }
    }

    private void showImagePreview(final File f) {
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Ui.toast(this, "无法解码这张图片");
            return;
        }
        int sample = 1;
        while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) {
            sample *= 2;
        }
        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
        opts.inSampleSize = sample;
        android.graphics.Bitmap bmp;
        try {
            bmp = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        } catch (OutOfMemoryError e) {
            Ui.toast(this, "图片过大，内存不足");
            return;
        }
        if (bmp == null) {
            Ui.toast(this, "无法解码这张图片");
            return;
        }
        ImageView iv = new ImageView(this);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setImageBitmap(bmp);
        int pad = Ui.dp(this, 8);
        iv.setPadding(pad, pad, pad, pad);
        new AlertDialog.Builder(this)
                .setTitle(f.getName() + " · " + bounds.outWidth + "×" + bounds.outHeight
                        + " · " + Ui.size(f.length()))
                .setView(iv)
                .setPositiveButton(R.string.action_close, null)
                .show();
    }

    private void hashFlow(final Item it) {
        final String path = it.fullPath;
        showBusyText("计算校验值…", SevenZip.hash(path), new TextCallback() {
            @Override
            public void onText(String text) {
                if (TextUtils.isEmpty(text.trim())) {
                    Ui.toast(MainActivity.this, "没有输出");
                    return;
                }
                showTextDialog("校验值 · " + it.name + "\n" + path, text);
            }
        });
    }

    // ------------------------------------------------------------- bookmarks

    private List<String> bookmarks() {
        String raw = getPreferences().getString(K_BOOKMARKS, "");
        List<String> out = new ArrayList<>();
        for (String line : raw.split("\n")) {
            String s = line.trim();
            if (!s.isEmpty() && !out.contains(s)) {
                out.add(s);
            }
        }
        return out;
    }

    private void saveBookmarks(List<String> list) {
        getPreferences().edit().putString(K_BOOKMARKS, TextUtils.join("\n", list)).apply();
    }

    private void addBookmarkFlow() {
        if (archiveFile != null) {
            Ui.toast(this, "压缩包内不能加书签，请返回文件系统");
            return;
        }
        if (safMode) {
            Ui.toast(this, "SD 卡目录请用顶部下拉框进入；书签只记录真实路径");
            return;
        }
        if (currentDir == null) {
            return;
        }
        String path = currentDir.getAbsolutePath();
        List<String> list = bookmarks();
        if (list.contains(path)) {
            Ui.toast(this, "这个目录已经在书签里了");
            return;
        }
        list.add(0, path);
        while (list.size() > 20) {
            list.remove(list.size() - 1);
        }
        saveBookmarks(list);
        Ui.toast(this, "已添加书签：" + path);
    }

    private static String bookmarkLabel(String path) {
        File f = new File(path);
        String name = f.getName();
        return (TextUtils.isEmpty(name) ? path : name) + "  —  " + path;
    }

    private void bookmarksFlow() {
        final List<String> list = bookmarks();
        if (list.isEmpty()) {
            Ui.toast(this, "还没有书签：先用“添加书签”记录当前目录");
            return;
        }
        final String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            labels[i] = bookmarkLabel(list.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("书签（" + list.size() + "）")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        File target = new File(list.get(which));
                        if (!target.isDirectory()) {
                            Ui.toast(MainActivity.this, "目录已不存在：" + target.getAbsolutePath());
                            return;
                        }
                        activeFilter = null;
                        loadDir(target);
                    }
                })
                .setNeutralButton("管理", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        manageBookmarks(list);
                    }
                })
                .setNegativeButton(R.string.action_close, null)
                .show();
    }

    private void manageBookmarks(final List<String> list) {
        final String[] labels = new String[list.size()];
        final boolean[] checked = new boolean[list.size()];
        for (int i = 0; i < list.size(); i++) {
            labels[i] = bookmarkLabel(list.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("勾选要删除的书签")
                .setMultiChoiceItems(labels, checked, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which, boolean isChecked) {
                        checked[which] = isChecked;
                    }
                })
                .setPositiveButton("删除所选", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        List<String> keep = new ArrayList<>();
                        int removed = 0;
                        for (int i = 0; i < list.size(); i++) {
                            if (checked[i]) {
                                removed++;
                            } else {
                                keep.add(list.get(i));
                            }
                        }
                        saveBookmarks(keep);
                        Ui.toast(MainActivity.this, removed == 0 ? "没有选中任何书签"
                                : "已删除 " + removed + " 个书签");
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    // ---------------------------------------------------------- permissions

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void updatePermissionBar() {
        permBar.setVisibility(hasStorageAccess() ? View.GONE : View.VISIBLE);
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception e2) {
                    Ui.toast(this, "请手动在系统设置中授予文件访问权限");
                }
            }
        } else {
            requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        updatePermissionBar();
        if (requestCode == REQ_PERM && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            loadDir(currentDir);
        }
    }

    // -------------------------------------------------------------- intents

    private void handleIntent(Intent intent) {
        if (intent == null || intent.getData() == null) {
            return;
        }
        Uri u = intent.getData();
        String path = null;
        try {
            if ("file".equals(u.getScheme())) {
                path = u.getPath();
            } else if ("content".equals(u.getScheme())) {
                path = copyToCache(u);
            }
        } catch (Exception e) {
            Ui.toast(this, "无法读取该文件：" + e.getMessage());
            return;
        }
        if (TextUtils.isEmpty(path)) {
            return;
        }
        File f = new File(path);
        if (f.exists()) {
            currentDir = f.getParentFile() != null ? f.getParentFile() : currentDir;
            openArchive(f, null);
        }
    }

    private String copyToCache(Uri u) throws Exception {
        String name = "incoming";
        android.database.Cursor c = getContentResolver().query(u, null, null, null, null);
        if (c != null) {
            try {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && idx >= 0) {
                    String n = c.getString(idx);
                    if (!TextUtils.isEmpty(n)) {
                        name = n;
                    }
                }
            } finally {
                c.close();
            }
        }
        File dir = new File(getCacheDir(), "incoming");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File out = new File(dir, name);
        InputStream in = getContentResolver().openInputStream(u);
        if (in == null) {
            return null;
        }
        OutputStream os = new FileOutputStream(out);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            os.write(buf, 0, n);
        }
        os.close();
        in.close();
        return out.getAbsolutePath();
    }
}
