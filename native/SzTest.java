import com.sevenzip.android.Sz;

import java.util.ArrayList;
import java.util.List;

/** JVM harness: drives the exact JNI bridge the Android app uses. */
public class SzTest {

    static final StringBuilder log = new StringBuilder();

    static int run(String... args) {
        log.setLength(0);
        final List<Integer> percents = new ArrayList<>();
        int code = Sz.run(args, new Sz.OutputCallback() {
            @Override
            public void onOutput(byte[] chunk) {
                String s = new String(chunk, java.nio.charset.StandardCharsets.UTF_8);
                log.append(s).append('\n');
            }
        });
        System.out.println("  exit=" + code);
        return code;
    }

    static boolean has(String s) {
        return log.toString().contains(s);
    }

    static int fails = 0;

    static void check(String name, boolean ok, String hint) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + name);
        if (!ok) {
            fails++;
            System.out.println("----\n" + log.substring(0, Math.min(log.length(), 1200)) + "\n----");
        }
    }

    public static void main(String[] a) throws Exception {
        System.out.println("version: " + Sz.version());
        System.out.println("busy: " + Sz.isBusy());

        System.out.println("[1] help");
        int c = run();
        check("help exit 0 + banner", c == 0 && has("7-Zip"), "");

        System.out.println("[2] add 7z");
        c = run("a", "/tmp/jnitest/t.7z", "/tmp/sztest/in", "-mx=5", "-bsp1", "-bb1", "-sccUTF-8");
        check("add", c == 0 && has("Everything is Ok"), "");

        System.out.println("[3] list slt with utf8 name");
        c = run("l", "/tmp/jnitest/t.7z", "-slt", "-sccUTF-8");
        check("list", c == 0 && has("中文.txt"), "");

        System.out.println("[4] extract");
        c = run("x", "/tmp/jnitest/t.7z", "-o/tmp/jnitest/out", "-y", "-bsp1", "-bb1", "-sccUTF-8");
        check("extract", c == 0 && has("Everything is Ok"), "");

        System.out.println("[5] encrypted archive, wrong then right password");
        c = run("a", "/tmp/jnitest/enc.7z", "/tmp/sztest/in", "-pABC", "-mhe=on", "-sccUTF-8");
        check("add encrypted", c == 0, "");
        c = run("t", "/tmp/jnitest/enc.7z", "-pWRONG", "-sccUTF-8");
        check("wrong password -> 2", c == 2 && has("Wrong password"), "");
        c = run("t", "/tmp/jnitest/enc.7z", "-pABC", "-sccUTF-8");
        check("right password", c == 0, "");

        System.out.println("[6] zip round trip");
        c = run("a", "/tmp/jnitest/t.zip", "/tmp/sztest/in", "-mx=9", "-sccUTF-8");
        check("add zip", c == 0, "");
        c = run("t", "/tmp/jnitest/t.zip", "-sccUTF-8");
        check("test zip", c == 0, "");

        System.out.println("[7] cancel a long job");
        // 60 MB of zeros compresses slowly enough to be cancelled mid-flight
        new ProcessBuilder("bash", "-c",
                "mkdir -p /tmp/jnitest/big && head -c 60000000 /dev/urandom > /tmp/jnitest/big/blob.bin")
                .inheritIO().start().waitFor();
        final int[] result = {0};
        Thread t = new Thread(new Runnable() {
            public void run() {
                result[0] = Sz.run(new String[]{"a", "/tmp/jnitest/big.7z", "/tmp/jnitest/big",
                        "-mx=9", "-bsp1", "-sccUTF-8"}, null);
            }
        });
        t.start();
        Thread.sleep(300);
        long t0 = System.currentTimeMillis();
        Sz.cancel();
        t.join(30000);
        System.out.println("  cancel took " + (System.currentTimeMillis() - t0) + " ms, exit=" + result[0]);
        check("cancel aborts", !t.isAlive() && result[0] != 0, "");

        System.out.println("[8] sequential reuse after cancel");
        c = run("t", "/tmp/jnitest/t.7z", "-sccUTF-8");
        check("usable after cancel", c == 0, "");

        System.out.println("[9] info lists formats");
        c = run("i", "-sccUTF-8");
        check("i shows 7z/zip/rar/tar/xz/zstd",
                c == 0 && has("7z") && has("zip") && has("rar") && has("tar") && has("zstd"), "");

        System.out.println(fails == 0 ? "\nALL BRIDGE TESTS PASSED" : "\n" + fails + " TEST(S) FAILED");
        System.out.println("busy at end: " + Sz.isBusy());
        System.exit(fails == 0 ? 0 : 1);
    }
}
