# 7-Zip for Android（非官方移植）

把 **7-Zip 25.01 官方 C++ 源码**整体交叉编译到 Android 的移植工程：原生引擎（不是换成 p7zip、
libarchive 或调用外部命令）以 JNI 方式在进程内运行，外壳是一套纯 Java 的文件管理器 UI。

- 引擎：7-Zip 25.01 `CPP/7zip/Bundles/Alone2` 全格式版本，NDK clang 编成 `libsevenzipandroid.so`，
  静态链 libc++，三 ABI（arm64-v8a / armeabi-v7a / x86_64），minSdk 26。
- 图标：压缩包/文件类型图标直接从 7-Zip 源码树的 `.ico`/`.bmp` 转换而来（`native/make_icons.py`），
  和桌面 7-Zip 一致。
- 语言：无第三方 UI 框架，Java + `RecyclerView`，约 3k 行。

## 功能

**压缩 / 解压**
- 全格式：7z、XZ、BZIP2、GZIP、TAR、ZIP、WIM、ISO、RAR、CAB、ARJ、LZH、CHM、MSI、NSIS、UDF、DMG、
  HFS、APM、VHD、VHDX、QCOW2、Mub、SquashFS、CPIO、Z、LZMA、ZSTD、LZFSE、XAR…（创建支持 7z / XZ /
  BZIP2 / GZIP / TAR / ZIP / WIM）
- 就地操作：解压到当前文件夹、解压到 `./<包名>/`、解压…（指定目录）、压缩到 `*.zip` / `*.7z`、压缩…（自定义参数）
- 测试压缩包（`7z t`），进度百分比与实时输出；可随时取消
- APK 也能当压缩包打开：查看、解压、测试——因为 APK 本身就是 zip
- 工具栏图标沿用 7-Zip 源码图标的规格：24px 基准网格、填充 + 1px 黑描边 + 描边外右下 1px 灰色立体阴影；自绘的上级/刷新/选择图标在 8 倍画布上按矢量方式重建（填充 + 外扩 1 单位黑描边 + 右下 1 单位灰阴影），再 LANCZOS 降到各密度；「选择」为纯绿勾无外框
- 工具栏「选择」进入多选（长按全选），选中行高亮，标题显示已选数量
- 排序：名称升序（数字 → 字母 → 符号 → 中文）、降序（反向）、大小、时间、类型；组内按拼音/忽略大小写/数字按数值
- 删除失败有明确原因（EACCES / EROFS / EBUSY）与处置建议，不再静默失败
- SD 卡内返回按路径逐级向上，卡根返回回到刚才所在的内部目录（不是内部存储根）
- 返回键逐层回退：虚拟目录 → 压缩包 → 上级目录 → SD 卡顶层回内部存储，顶层连按两次才退出
- 压缩包内是虚拟目录树：目录可进入/返回，条目可单独解压、提取后分享；`-slt` 列表按 `Path =` 分块解析，
  不受 JNI 丢空行影响

**检索 / 预览 / 校验**
- 搜索过滤：标题栏放大镜或菜单「搜索 / 过滤…」，按名称或扩展名即时过滤，状态栏显示 `命中/总数`；
  换目录自动失效，刷新、删除后保持，菜单可一键清除
- 内置预览：文本（UTF-8 → GB18030 → Latin-1 逐级回退，超过 4 MB 或二进制则拒绝）与图片
  （png/jpg/gif/bmp/webp，按 2048 px 采样解码避免 OOM）；压缩包内条目先解到缓存再预览
- 用其他应用打开：压缩包内条目先提取到缓存再交给系统 `ACTION_VIEW`
- 校验值：调用 `7z h -scrcCRC32 -scrcSHA256`，单个文件或整个目录都能算，结果可复制
- 书签：菜单「添加书签 / 书签…」，最多 20 条，持久化在 SharedPreferences，可跳转、可批量删除
- 压缩包内重命名：`7z rn` 直接改包内条目名，不重新打包
- 深色模式：`values-night` 配色与深色主题，跟随系统开关

**文件管理**
- 单击打开、长按弹文件菜单；内部存储与外置 SD 卡共用同一套菜单
- 复制、剪切、粘贴、重命名、删除、全选、排序、显示/隐藏隐藏文件、分享、属性
- APK 专用菜单：安装、查看、解压、测试、压缩，并直接显示 APK 自身图标（自写 AXML + `resources.arsc`
  解析，见 `ApkIconReader.java`——不依赖 `PackageManager`，因此不兼容本机 / 未安装的 APK 也有图标）
- 列表异步加载图标（2 线程池 + LruCache），大目录不卡顿；删除/重命名后保持滚动位置

**外置存储**
- 走 SAF（Storage Access Framework）授权，不申请 `MANAGE_EXTERNAL_STORAGE`
- 授权目录直接并进主列表浏览，带面包屑；用 docId 反推真实路径 `/storage/<vol>/<rel>` 以便直读图标
- 持久化授权失效时自动清理并提示重新授权；授权树根节点受保护，不会误删
- 授权按卡保存（支持多张卡 / 多个目录），重启或切卡后直接复用；物理路径 `/storage/<UUID>/…`
  进不去时自动映射到授权树里的同名目录，不再每次都弹授权；系统选择器定位到卡根；菜单里可
  浏览 / 再授权 / 申请所有文件访问权限 / 撤销全部

## 编译

```bash
./scripts/fetch-7zip.sh          # 下载并校验 7-Zip 25.01 源码 → native/src
./native/build_native.sh         # 交叉编译引擎 → app/src/main/jniLibs/<abi>
./gradlew assembleRelease        # 出 APK
```

需要 JDK 17、Android SDK platform 35、NDK r27。完整步骤、签名、常见错误见
**[docs/BUILD.md](docs/BUILD.md)**。

## 目录结构

```
app/                      Android 外壳
  src/main/java/com/sevenzip/android/
    MainActivity.java     全部界面与流程（浏览/菜单/压缩/解压/授权）
    SevenZip.java         命令构造、Job、进度与输出解析
    Sz.java               JNI 入口（run/cancel/isBusy/version）
    EntryAdapter.java     列表 + 异步图标
    ApkIconReader.java    纯 Java 解析 AndroidManifest.xml + resources.arsc 取图标
    Saf.java              SAF 列目录/复制/删除/建目录/树操作
    Item.java             条目模型（docId / saf / isArchive / isContainer）
  src/main/jniLibs/       预编译的 libsevenzipandroid.so（三 ABI）
native/
  build_native.sh         交叉编译脚本
  sevenzip_jni.cpp        JNI 胶水：pipe+dup2 抓 stdout/stderr，按行回调 Java
  make_icons.py           从 7-Zip 的 .ico/.bmp 生成 drawable
  host_harness.cpp        PC 上的引擎冒烟测试
  SzTest.java             JVM 侧的 9 项驱动测试
docs/BUILD.md             编译方法
docs/licenses/            7-Zip 各文件许可原文、LGPL 全文、unRAR 限制
scripts/fetch-7zip.sh     源码下载 + 校验
LICENSE                   LGPL-2.1（本项目与 7-Zip 引擎）
NOTICE                    第三方组件、版权与商标声明
```

## 实现要点

- **在进程内跑 7zz**：`pipe()` + `dup2()` 重定向 stdout/stderr，按 `\n \r \b` 切行回调 Java；
  取消通过 7-Zip 自己的 `NConsoleClose::g_BreakCounter` 实现，不是杀进程。
- **入口重命名**：`MainAr.cpp` 的 `main()` 用 `-Dmain=sevenzip_entry_main` 改名，JNI 直接调用。
- **16 KB page size**：链接参数 `-Wl,-z,max-page-size=16384`，适配 Android 15+ 的 16 KB 页设备。
- **输出节流**：`7z t` 每个条目打一行，UI 侧合并到 150 ms / 8000 字一次刷新，避免上万次 `setText` 造成 ANR。

## 已知限制

- 只能浏览 SAF 授权范围内的外置存储（Android 11+ 的存储模型所致）
- 无 root，不支持修改系统分区
- 不支持加密压缩包的密码输入框（可在"压缩…"里用自定义参数传 `-p`）
- 未做多语言（界面为中文）、未做平板分栏布局

## 许可证

本项目以 **LGPL-2.1-or-later** 发布；内置的 7-Zip 引擎 Copyright (C) 1999-2025 **Igor Pavlov**，
其 RAR 解压代码另带 **unRAR license restriction**，部分文件为 BSD / public domain。
逐文件说明见 [NOTICE](NOTICE) 与 [docs/licenses/](docs/licenses/)。

"7-Zip" 是 Igor Pavlov 的项目名；本仓库为非官方移植，与官方无隶属关系。若分发 APK，
请一并附上 `LICENSE` 与 `NOTICE`。
