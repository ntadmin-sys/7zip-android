// sevenzip_jni.cpp
// JNI bridge for the genuine 7-Zip (25.01) console engine on Android.
//
// The whole 7-Zip source tree (all archive handlers + all coders) is compiled
// into libsevenzipandroid.so.  This file only:
//   * marshals a String[] into the argv that 7-Zip's own entry point expects,
//   * redirects the process' stdout/stderr into a pipe so that the live
//     progress text of 7-Zip can be streamed back to Kotlin/Java,
//   * exposes NConsoleClose::g_BreakCounter so the UI "Cancel" button aborts
//     the running operation exactly the way Ctrl-C does for the CLI.

#include <jni.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <string>
#include <vector>
#include <mutex>

#include <android/log.h>

#define LOG_TAG "7ZipJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---- symbols provided by the 7-Zip sources -------------------------------
// MainAr.cpp is compiled with -Dmain=sevenzip_entry_main
extern int sevenzip_entry_main(int numArgs, char *args[]);

// ConsoleClose.cpp
namespace NConsoleClose {
  extern unsigned g_BreakCounter;
}

// ---- globals -------------------------------------------------------------
static JavaVM *g_vm = NULL;
static std::mutex g_runMutex;

namespace {

struct ReaderCtx {
  JavaVM   *vm;
  jobject   cb;        // global ref, may be NULL
  jmethodID mid;       // void onOutput(byte[])
  int       fd;
};

void emit(JNIEnv *env, ReaderCtx *c, const std::string &s)
{
  if (!c->cb || s.empty())
    return;
  jbyteArray arr = env->NewByteArray((jsize)s.size());
  if (!arr) {
    env->ExceptionClear();
    return;
  }
  env->SetByteArrayRegion(arr, 0, (jsize)s.size(), (const jbyte *)s.data());
  env->CallVoidMethod(c->cb, c->mid, arr);
  if (env->ExceptionCheck())
    env->ExceptionClear();
  env->DeleteLocalRef(arr);
}

void flushLine(JNIEnv *env, ReaderCtx *c, std::string &line)
{
  while (!line.empty() && (line.back() == ' ' || line.back() == '\t'))
    line.pop_back();
  if (!line.empty())
    emit(env, c, line);
  line.clear();
}

void *readerThread(void *p)
{
  ReaderCtx *c = (ReaderCtx *)p;
  JNIEnv *env = NULL;
  JavaVMAttachArgs a;
  a.version = JNI_VERSION_1_6;
  a.name = (char *)"7z-output";
  a.group = NULL;
  // jni.h differs: bionic declares JNIEnv**, the desktop JDK uses void**
#ifdef __ANDROID__
  const jint attached = c->vm->AttachCurrentThread(&env, &a);
#else
  const jint attached = c->vm->AttachCurrentThread(reinterpret_cast<void **>(&env), &a);
#endif
  if (attached != JNI_OK)
    return NULL;

  std::string line;
  line.reserve(1024);
  char buf[8192];
  for (;;) {
    ssize_t n = read(c->fd, buf, sizeof(buf));
    if (n < 0) {
      if (errno == EINTR)
        continue;
      break;
    }
    if (n == 0)
      break;
    for (ssize_t i = 0; i < n; i++) {
      const char ch = buf[i];
      if (ch == '\n' || ch == '\r' || ch == '\b') {
        flushLine(env, c, line);
      } else if (ch != '\0') {
        line.push_back(ch);
        if (line.size() >= 4096)
          flushLine(env, c, line);   // never let a line grow unbounded
      }
    }
  }
  flushLine(env, c, line);
  c->vm->DetachCurrentThread();
  return NULL;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *vm, void *)
{
  g_vm = vm;
  return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sevenzip_android_Sz_version(JNIEnv *env, jclass)
{
  return env->NewStringUTF("7-Zip 25.01 (2025-08-03)");
}

// Abort the running command: 7-Zip polls NConsoleClose::TestBreakSignal(),
// which is exactly what the Ctrl-C handler toggles.
extern "C" JNIEXPORT void JNICALL
Java_com_sevenzip_android_Sz_cancel(JNIEnv *, jclass)
{
  NConsoleClose::g_BreakCounter = 1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sevenzip_android_Sz_isBusy(JNIEnv *, jclass)
{
  return g_runMutex.try_lock() ? (g_runMutex.unlock(), JNI_FALSE) : JNI_TRUE;
}

// int run(String[] args, OutputCallback cb)
// Returns the 7-Zip exit code (0 == OK).
extern "C" JNIEXPORT jint JNICALL
Java_com_sevenzip_android_Sz_run(JNIEnv *env, jclass, jobjectArray jargs, jobject cb)
{
  const int argc = jargs ? env->GetArrayLength(jargs) : 0;

  // 7-Zip expects argv[0] to be the program name and drops it internally,
  // so synthesise one before the real arguments handed over by the UI.
  std::vector<std::string> store;
  store.reserve((size_t)argc + 2);
  store.push_back(std::string("7zz"));

  for (int i = 0; i < argc; i++) {
    jstring js = (jstring)env->GetObjectArrayElement(jargs, i);
    if (!js) {
      store.push_back(std::string());
      continue;
    }
    const char *u = env->GetStringUTFChars(js, NULL);
    store.push_back(u ? u : "");
    if (u)
      env->ReleaseStringUTFChars(js, u);
    env->DeleteLocalRef(js);
  }

  std::vector<char *> argv;
  argv.reserve(store.size() + 1);
  for (size_t i = 0; i < store.size(); i++)
    argv.push_back(const_cast<char *>(store[i].c_str()));
  argv.push_back(NULL);

  std::lock_guard<std::mutex> guard(g_runMutex);

  NConsoleClose::g_BreakCounter = 0;

  ReaderCtx ctx;
  ctx.vm = g_vm;
  ctx.cb = NULL;
  ctx.mid = NULL;
  ctx.fd = -1;

  jclass cbClass = NULL;
  if (cb) {
    ctx.cb = env->NewGlobalRef(cb);
    cbClass = env->GetObjectClass(cb);
    ctx.mid = env->GetMethodID(cbClass, "onOutput", "([B)V");
    env->DeleteLocalRef(cbClass);
    if (!ctx.mid) {
      env->ExceptionClear();
      env->DeleteGlobalRef(ctx.cb);
      ctx.cb = NULL;
    }
  }

  int fds[2];
  if (pipe(fds) != 0) {
    LOGE("pipe() failed: %s", strerror(errno));
    if (ctx.cb)
      env->DeleteGlobalRef(ctx.cb);
    return -100;
  }

  fflush(NULL);

  const int saved_out = dup(1);
  const int saved_err = dup(2);
  const int saved_in  = dup(0);

  setvbuf(stdout, NULL, _IONBF, 0);
  setvbuf(stderr, NULL, _IONBF, 0);

  dup2(fds[1], 1);
  dup2(fds[1], 2);

  // no interactive stdin: a missing password must fail fast, not hang
  int devnull = open("/dev/null", O_RDONLY);
  if (devnull >= 0)
    dup2(devnull, 0);

  close(fds[1]);

  ctx.fd = fds[0];
  pthread_t tid;
  const bool haveThread = (pthread_create(&tid, NULL, readerThread, &ctx) == 0);

  const int code = sevenzip_entry_main((int)store.size(), argv.data());

  fflush(stdout);
  fflush(stderr);

  // restore the real streams; this closes the last write end of the pipe
  dup2(saved_out, 1);
  dup2(saved_err, 2);
  dup2(saved_in, 0);
  if (devnull >= 0)
    close(devnull);

  if (haveThread)
    pthread_join(tid, NULL);
  else
    close(fds[0]);

  close(saved_out);
  close(saved_err);
  close(saved_in);

  if (ctx.cb)
    env->DeleteGlobalRef(ctx.cb);

  NConsoleClose::g_BreakCounter = 0;
  return (jint)code;
}
