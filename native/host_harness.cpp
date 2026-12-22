// Host-side harness: exercises exactly the same entry point + stdout pipe
// redirect that the Android JNI bridge uses, but called several times inside
// one process.  This proves 7-Zip's engine can be re-entered from a long-lived
// app process (the riskiest assumption of the port).

#include <unistd.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>
#include <string>
#include <vector>

extern int sevenzip_entry_main(int numArgs, char *args[]);

namespace NConsoleClose { extern unsigned g_BreakCounter; }

static std::string g_out;

static void *reader(void *p)
{
  int fd = *(int *)p;
  char buf[4096];
  ssize_t n;
  while ((n = read(fd, buf, sizeof(buf))) > 0)
    g_out.append(buf, (size_t)n);
  return NULL;
}

static int run(std::vector<std::string> args)
{
  std::vector<char *> argv;
  argv.push_back((char *)"7zz");
  for (size_t i = 0; i < args.size(); i++)
    argv.push_back((char *)args[i].c_str());
  argv.push_back(NULL);

  g_out.clear();
  fflush(NULL);
  int fds[2];
  if (pipe(fds) != 0) return -1;
  int so = dup(1), se = dup(2), si = dup(0);
  setvbuf(stdout, NULL, _IONBF, 0);
  setvbuf(stderr, NULL, _IONBF, 0);
  dup2(fds[1], 1);
  dup2(fds[1], 2);
  int dn = open("/dev/null", O_RDONLY);
  if (dn >= 0) dup2(dn, 0);
  close(fds[1]);

  pthread_t t;
  pthread_create(&t, NULL, reader, &fds[0]);
  int code = sevenzip_entry_main((int)argv.size() - 1, argv.data());
  fflush(stdout); fflush(stderr);
  dup2(so, 1); dup2(se, 2); dup2(si, 0);
  if (dn >= 0) close(dn);
  pthread_join(t, NULL);
  close(fds[0]); close(so); close(se); close(si);
  return code;
}

static bool has(const char *s) { return g_out.find(s) != std::string::npos; }

int main()
{
  system("rm -rf /tmp/sztest && mkdir -p /tmp/sztest/in/sub && "
         "echo hello-7zip > /tmp/sztest/in/a.txt && "
         "head -c 200000 /dev/urandom > /tmp/sztest/in/sub/b.bin && "
         "echo 中文测试 > /tmp/sztest/in/中文.txt");

  int fails = 0;
  struct T { std::vector<std::string> a; int expect; const char *must; const char *name; };
  std::vector<T> tests;
  tests.push_back({{}, 0, "7-Zip", "help/banner"});
  tests.push_back({{"a", "/tmp/sztest/t.7z", "/tmp/sztest/in", "-mx=5", "-sccUTF-8"}, 0, "Everything is Ok", "add 7z"});
  tests.push_back({{"l", "/tmp/sztest/t.7z", "-sccUTF-8"}, 0, "中文.txt", "list utf8"});
  tests.push_back({{"t", "/tmp/sztest/t.7z", "-sccUTF-8"}, 0, "Everything is Ok", "test 7z"});
  tests.push_back({{"x", "/tmp/sztest/t.7z", "-o/tmp/sztest/out7z", "-y", "-sccUTF-8"}, 0, "Everything is Ok", "extract 7z"});
  tests.push_back({{"a", "/tmp/sztest/t.zip", "/tmp/sztest/in", "-mx=9", "-sccUTF-8"}, 0, "Everything is Ok", "add zip"});
  tests.push_back({{"x", "/tmp/sztest/t.zip", "-o/tmp/sztest/outzip", "-y", "-sccUTF-8"}, 0, "Everything is Ok", "extract zip"});
  tests.push_back({{"a", "/tmp/sztest/enc.7z", "/tmp/sztest/in", "-pSECRET", "-mhe=on", "-sccUTF-8"}, 0, "Everything is Ok", "add encrypted"});
  tests.push_back({{"t", "/tmp/sztest/enc.7z", "-pWRONG", "-sccUTF-8"}, 2, "Wrong password", "wrong password"});
  tests.push_back({{"t", "/tmp/sztest/enc.7z", "-pSECRET", "-sccUTF-8"}, 0, "Everything is Ok", "right password"});
  tests.push_back({{"a", "/tmp/sztest/t.tar", "/tmp/sztest/in", "-sccUTF-8"}, 0, "Everything is Ok", "add tar"});
  tests.push_back({{"i", "-sccUTF-8"}, 0, "7z", "info"});

  for (auto &t : tests) {
    int c = run(t.a);
    bool ok = (c == t.expect) && has(t.must);
    printf("%-16s exit=%d (want %d) %s\n", t.name, c, t.expect, ok ? "OK" : "FAIL");
    if (!ok) {
      fails++;
      printf("---- output ----\n%s\n----------------\n", g_out.substr(0, 1500).c_str());
    }
  }

  // verify extracted content is identical
  int d = system("diff -r /tmp/sztest/in /tmp/sztest/out7z/in >/dev/null && echo IDENTICAL");
  printf("extract-compare: %s\n", d == 0 ? "PASS" : "FAIL");
  fails += (d != 0);

  printf("\n%s (%d failures)\n", fails ? "SOME TESTS FAILED" : "ALL TESTS PASSED", fails);
  return fails ? 1 : 0;
}
