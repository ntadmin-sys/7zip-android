package com.sevenzip.android;

/**
 * Thin JNI surface to the real 7-Zip console engine (7-Zip 25.01, all formats).
 *
 * Everything runs inside the app process: the whole 7-Zip C++ tree is linked
 * into libsevenzipandroid.so, so there is no helper executable, no fork, and no
 * shell that could be blocked by SELinux.
 */
public final class Sz {

    static {
        System.loadLibrary("sevenzipandroid");
    }

    private Sz() {
    }

    /** Receives raw UTF-8 chunks of 7-Zip's console output. */
    public interface OutputCallback {
        void onOutput(byte[] chunk);
    }

    /**
     * Runs one 7-Zip command line in process. Blocking; call from a worker thread.
     *
     * @param args arguments WITHOUT the program name (the native side supplies argv[0])
     * @return 7-Zip exit code (0 = OK, 1 = warning, 2 = fatal error, 7 = command line error, 8 = not enough memory)
     */
    public static native int run(String[] args, OutputCallback cb);

    /** Aborts the running command, exactly like Ctrl-C does for the CLI. */
    public static native void cancel();

    public static native boolean isBusy();

    /** e.g. "7-Zip 25.01 (2025-08-03)" */
    public static native String version();
}
