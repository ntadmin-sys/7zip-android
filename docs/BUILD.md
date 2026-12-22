# 编译方法 / Build guide

从零到可安装 APK 的完整步骤。全部命令在仓库根目录执行。

## 0. 概览

```
native/build_native.sh   # 交叉编译 7-Zip 25.01 引擎 → app/src/main/jniLibs/<abi>/*.so
gradlew assembleRelease  # 编译 Java 外壳 + 打入 so → APK
```

产物：`app/build/outputs/apk/release/app-release.apk`（三 ABI 合一）。

## 1. 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | **17**（Temurin/OpenJDK 均可） | AGP 8.7.3 要求 JDK 17；JDK 11 会直接失败 |
| Gradle | 8.9（仓库自带 wrapper） | "Unsupported class file major version" 说明 JDK 版本不对 |
| Android SDK | platform **android-35**、build-tools 34.0.0 或 35.0.0 | `compileSdk 35` / `targetSdk 34` |
| Android NDK | **r27**（如 `27.0.12077973`） | 需要 clang、`llvm-strip`；r25/26 也能编，但 16 KB 对齐参数需自查 |
| GNU make / curl / sha256sum / 7z | 系统自带 | `7z` 只用于解源码包 |
| 平台 | Linux x86_64（macOS 需把 `linux-x86_64` 改成 `darwin-x86_64`） | `build_native.sh` 里有硬编码 toolchain 目录名 |

设置路径（写进环境变量或 `local.properties`）：

```bash
export JAVA_HOME=$HOME/jdk17
export ANDROID_SDK_ROOT=$HOME/android-sdk          # 也可以写进 local.properties: sdk.dir=...
export ANDROID_NDK=$ANDROID_SDK_ROOT/ndk/27.0.12077973
export PATH=$JAVA_HOME/bin:$PATH
```

`local.properties`、`keystore.properties` 均已被 `.gitignore` 排除，请勿提交。

## 2. 取 7-Zip 源码

```bash
./scripts/fetch-7zip.sh
# 等价于：下载 https://www.7-zip.org/a/7z2501-src.7z（1.5 MB），
# 校验 sha256 2aed39b8f1238464475e9de7dda169a5e873a1dc8bbf4f664b943eaba5620181，
# 解压到 native/src/（约 55 MB）
```

也可以自己解压并把 `SEVENZIP_SRC` 指向任意目录：

```bash
SEVENZIP_SRC=/path/to/7z-src ./native/build_native.sh arm64
```

## 3. 编译原生引擎

```bash
./native/build_native.sh            # 三个 ABI：arm64-v8a / armeabi-v7a / x86_64
./native/build_native.sh arm64      # 只编一个：all | arm64 | armv7 | x64
```

脚本做的事（关键点，二次开发时别丢）：

1. 用 7-Zip 自带的 `CPP/7zip/Bundles/Alone2/makefile.gcc` 编出 `7zz` 的全格式目标文件，
   通过 `CC/CXX` 换成 NDK clang，`O=obj_<abi>` 分目录，`API=26` 与 `minSdk 26` 对齐；
2. `LIB2=""`——不要在 Android 上链接 7-Zip 默认的 `-lrt`/`-lpthread` 之类的额外库；
3. `LDFLAGS_STATIC_2="-static-libstdc++ -Wl,-z,max-page-size=16384"`——静态链 libc++，并把
   段对齐做成 16 KB（Android 15+ 的 16 KB page size 设备必需）；
4. `MainAr.cpp` 里的 `main()` 用 `-Dmain=sevenzip_entry_main` 改名，避免和 JNI 库冲突，
   由 `sevenzip_jni.cpp` 在进程内调用；
5. 链接成 `libsevenzipandroid.so`（`-shared -soname`），`llvm-strip --strip-unneeded` 瘦身，
   依赖仅 `libm/libdl/libc`；
6. 自动拷贝到 `app/src/main/jniLibs/<abi>/`。

产物大小参考：arm64 ≈ 3.7 MB、armv7 ≈ 3.2 MB、x86_64 ≈ 3.7 MB。

> 仓库里已经带了编译好的 `app/src/main/jniLibs/**`，只是想出 APK 的话可以跳过第 2、3 步。

## 4. 编译 APK

```bash
./gradlew assembleRelease
```

- 首次运行会自动下载 Gradle 8.9 与 AGP 8.7.3；
- 没有 `keystore.properties` 时输出的是**未签名**包（`app-release-unsigned.apk`），可直接安装前请自行签名；
- 需要的 AndroidX/Material 依赖见 `app/build.gradle`。

## 5. 签名（可选）

```bash
cp keystore.properties.example keystore.properties
# 编辑：storeFile=keystore/release.jks、storePassword、keyAlias、keyPassword
keytool -genkeypair -v -keystore keystore/release.jks -alias release \
        -keyalg RSA -keysize 2048 -validity 10000
./gradlew assembleRelease          # 这次会带签名
```

校验：

```bash
$ANDROID_SDK_ROOT/build-tools/35.0.0/apksigner verify --print-certs \
    app/build/outputs/apk/release/app-release.apk
$ANDROID_SDK_ROOT/build-tools/35.0.0/aapt2 dump badging \
    app/build/outputs/apk/release/app-release.apk | head -3
```

## 6. 安装

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

minSdk 26（Android 8.0）。外置 SD 卡需要用户在"外置存储授权"里手动选择一次目录（SAF）。

## 7. 常见问题

| 现象 | 原因 / 处理 |
|---|---|
| `Unsupported class file major version 61` | Gradle 跑在 JDK 11 上，`export JAVA_HOME` 指到 JDK 17 |
| `make: *** CPP/7zip/Bundles/Alone2: No such file` | 没解源码，或 `SEVENZIP_SRC` 指错目录 |
| `cannot find -lrt` / 未定义 `pthread_*` | 漏了 `LIB2=""`，Android 的 bionic 已内置 |
| `duplicate symbol main` | 漏了 `-Dmain=sevenzip_entry_main` |
| 装到 Android 15 上报 16 KB 兼容性警告 | 链接参数里缺 `-Wl,-z,max-page-size=16384` |
| 编译成功但 APK 里没有 so | `build_native.sh` 的拷贝步骤没执行 / ABI 名不匹配 `abiFilters` |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 换过签名，先 `adb uninstall com.sevenzip.android` |

## 8. 许可提醒

分发本程序的二进制（包括自己编的 APK）时，必须一并提供 LGPL-2.1 许可证全文与第三方声明
（见根目录 `LICENSE`、`NOTICE`、`docs/licenses/`），并保留 7-Zip 的版权声明。
