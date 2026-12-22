#!/bin/bash
# Cross-compiles the 7-Zip 25.01 engine (all formats + all coders) into
# libsevenzipandroid.so for the requested Android ABIs.
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
SRC="${SEVENZIP_SRC:-$ROOT/src}"   # 7-Zip 源码树；也可用 SEVENZIP_SRC=/path/to/src 指定
NDK="${ANDROID_NDK:-/home/user/android-sdk/ndk/27.0.12077973}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
API=26
JNI_SRC="$ROOT/sevenzip_jni.cpp"
OUT="$ROOT/out/jniLibs"

build_abi() {
  local abi="$1" triple="$2" od="$3"
  local clang="$TC/${triple}-clang"
  local clangxx="$TC/${triple}-clang++"
  local dir="$SRC/CPP/7zip/Bundles/Alone2"
  local obj="$dir/$od"

  echo "=== [$abi] building 7-Zip objects ==="
  make -C "$dir" -f makefile.gcc -j"$(nproc)" \
      CC="$clang" CXX="$clangxx" O="$od" LIB2="" \
      LDFLAGS_STATIC_2="-static-libstdc++ -Wl,-z,max-page-size=16384" >/tmp/sz_$abi.log 2>&1 \
      || { tail -30 /tmp/sz_$abi.log; exit 1; }

  echo "=== [$abi] entry point + JNI glue ==="
  # MainAr.cpp holds main(); rename it so we can call it in-process.
  "$clangxx" -O2 -c -fPIC -DNDEBUG -D_REENTRANT -D_FILE_OFFSET_BITS=64 \
      -D_LARGEFILE_SOURCE -Dmain=sevenzip_entry_main \
      -o "$obj/MainAr_entry.o" "$SRC/CPP/7zip/UI/Console/MainAr.cpp"
  "$clangxx" -O2 -c -fPIC -DNDEBUG -D_REENTRANT \
      -I"$SRC/CPP" -o "$obj/sevenzip_jni.o" "$JNI_SRC"

  echo "=== [$abi] linking libsevenzipandroid.so ==="
  mkdir -p "$OUT/$abi"
  local objs
  objs=$(find "$obj" -maxdepth 1 -name '*.o' ! -name 'MainAr.o' | sort)
  "$clangxx" -shared -o "$OUT/$abi/libsevenzipandroid.so" \
      -static-libstdc++ \
      -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack \
      -Wl,-soname,libsevenzipandroid.so \
      $objs -llog -lm
  "$TC/llvm-strip" --strip-unneeded "$OUT/$abi/libsevenzipandroid.so" || true
  ls -l "$OUT/$abi/libsevenzipandroid.so"
}

case "${1:-all}" in
  arm64) build_abi arm64-v8a   aarch64-linux-android$API obj_arm64 ;;
  armv7) build_abi armeabi-v7a armv7a-linux-androideabi$API obj_armv7 ;;
  x64)   build_abi x86_64      x86_64-linux-android$API obj_x64 ;;
  all)
    build_abi arm64-v8a   aarch64-linux-android$API obj_arm64
    build_abi armeabi-v7a armv7a-linux-androideabi$API obj_armv7
    build_abi x86_64      x86_64-linux-android$API obj_x64
    ;;
  *) echo "usage: $0 [all|arm64|armv7|x64]"; exit 1 ;;
esac
JNI_LIBS="$ROOT/../app/src/main/jniLibs"
if [ -d "$JNI_LIBS" ]; then
  for abi in "$OUT"/*; do
    mkdir -p "$JNI_LIBS/$(basename "$abi")"
    cp "$abi/libsevenzipandroid.so" "$JNI_LIBS/$(basename "$abi")/"
  done
  echo "copied into: $JNI_LIBS"
fi
echo "done: $OUT"
