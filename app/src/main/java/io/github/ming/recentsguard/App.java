package io.github.ming.recentsguard;

import android.app.Application;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 全局崩溃捕获。
 *
 * 关键点：日志必须写到**应用私有目录**。
 * Android 11+ 分区存储下，普通应用无法直接写 /sdcard，之前的实现因此静默失败，
 * crash.txt 一直停留在旧内容，导致无法定位崩溃。
 */
public class App extends Application {

    private static final String TAG = "RecentsGuard";
    private static final String FILE = "crash.txt";

    @Override
    public void onCreate() {
        super.onCreate();
        installHandler();
    }

    private void installHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                dump(t, e);
            } catch (Throwable ignored) {
                // 绝不因为写日志而二次崩溃
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    private void dump(Thread t, Throwable e) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("=== RecentsGuard crash ===");
        pw.println("time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        pw.println("thread: " + t.getName());
        pw.println("device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " / Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        pw.println();
        e.printStackTrace(pw);
        pw.flush();
        String text = sw.toString();

        // 双保险 1：logcat（部分 ROM 会过滤，但成本为零）
        Log.e(TAG, text);

        // 双保险 2：私有目录，一定能写
        try {
            File f = new File(getFilesDir(), FILE);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false)) {
                fos.write(text.getBytes("UTF-8"));
            }
        } catch (Throwable ignored) {}

        // 双保险 3：尽力再写一份到外部目录，成功与否不影响
        try {
            File ext = getExternalFilesDir(null);
            if (ext != null) {
                File f2 = new File(ext, FILE);
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f2, false)) {
                    fos.write(text.getBytes("UTF-8"));
                }
            }
        } catch (Throwable ignored) {}
    }
}
