package io.github.ming.recentsguard;

import android.app.Application;
import android.os.Build;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 全局崩溃捕获：把未捕获异常写到外部文件，便于在没有 adb 的环境下定位问题。
 * 刻意不依赖任何三方库，且自身绝不抛异常。
 */
public class App extends Application {

    private static final String DIR = "/sdcard/Download/DSH-Go/RecentsGuard";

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

        File dir = new File(DIR);
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, "crash.txt");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false)) {
            fos.write(sw.toString().getBytes("UTF-8"));
        } catch (Throwable ignored) {}
    }
}
