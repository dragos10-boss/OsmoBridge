package ro.claude.osmobridge;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/**
 * Jurnal propriu, în fișierul files/osmo.log al aplicației. MagicOS nu arată în logcat
 * mesajele aplicațiilor obișnuite, așa că scriem singuri. Se citește cu:
 * adb shell run-as ro.claude.osmobridge cat files/osmo.log
 */
final class DebugLog {
    private static final long MAX_BYTES = 512 * 1024;
    private static Handler io;
    private static File file;

    /** Jurnal amănunțit (fiecare mișcare și tastă): doar la cerere, din modul de test „verbose”. */
    static volatile boolean verbose;

    private DebugLog() {}

    static synchronized void init(Context c) {
        if (io != null) return;
        HandlerThread t = new HandlerThread("osmo-log");
        t.start();
        io = new Handler(t.getLooper());
        file = new File(c.getFilesDir(), "osmo.log");

        // Orice crash ajunge în fișier, scris imediat (procesul moare după).
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            try (FileWriter fw = new FileWriter(file, true)) {
                java.io.StringWriter sw = new java.io.StringWriter();
                ex.printStackTrace(new java.io.PrintWriter(sw));
                fw.write(SystemClock.uptimeMillis() + " CRASH " + sw + "\n");
            } catch (IOException ignored) {
            }
            if (prev != null) prev.uncaughtException(th, ex);
        });
    }

    static void w(String msg) {
        if (io == null) return;
        String line = SystemClock.uptimeMillis() + " " + msg + "\n";
        io.post(() -> {
            try {
                if (file.length() > MAX_BYTES) file.delete();
                try (FileWriter fw = new FileWriter(file, true)) {
                    fw.write(line);
                }
            } catch (IOException ignored) {
            }
        });
    }
}
