package io.github.ming.recentsguard;


import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;

import rikka.shizuku.Shizuku;

/**
 * 通过 Shizuku 以 shell(uid 2000) 身份执行命令。
 * 任务操作与用户明确请求的单应用 Doze 豁免。
 */
final class ShizukuShell {

    private static Method sNewProcess;

    private ShizukuShell() {}

    static boolean isAvailable() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isBinderAlive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean hasPermission() {
        try {
            return Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static void requestPermission(int code) {
        try {
            Shizuku.requestPermission(code);
        } catch (Throwable ignored) {}
    }

    /** 反射拿 private 的 Shizuku.newProcess —— 它在我们的 APK 内，不受隐藏 API 限制。 */
    private static Method newProcessMethod() throws Exception {
        if (sNewProcess == null) {
            Method m = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            sNewProcess = m;
        }
        return sNewProcess;
    }

    static final class Result {
        final int code;
        final String out;

        Result(int code, String out) {
            this.code = code;
            this.out = out;
        }

        boolean ok() {
            return code == 0;
        }
    }

    static Result exec(String command, long timeoutMs) {
        Process p = null;
        try {
            Method m = newProcessMethod();
            p = (Process) m.invoke(null,
                    new String[]{"sh", "-c", command}, null, null);
            if (p == null) {
                return new Result(-1, "newProcess returned null");
            }
            final Process proc = p;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            final boolean[] eof = {false};
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                } catch (Throwable ignored) {
                } finally {
                    eof[0] = true;
                }
            });
            reader.setDaemon(true);
            reader.start();

            // 不用 waitFor(timeout, unit)：ShizukuRemoteProcess 的该实现会在进程
            // 未退出时抛 IllegalArgumentException，且轮询不可靠。
            // 改为轮询 alive()，它在进程退出后安全返回 false。
            long deadline = System.currentTimeMillis() + timeoutMs;
            boolean exited = false;
            while (System.currentTimeMillis() < deadline) {
                if (!isAlive(proc)) {
                    exited = true;
                    break;
                }
                if (eof[0]) {
                    // 输出已读完，再多等一小会确认退出
                    Thread.sleep(50);
                    if (!isAlive(proc)) {
                        exited = true;
                        break;
                    }
                }
                Thread.sleep(80);
            }

            if (!exited) {
                try { proc.destroy(); } catch (Throwable ignored) {}
                reader.join(400);
                return new Result(-1, "timeout: " + command);
            }

            // 等输出流读完，最多再等 1.5 秒
            long readDeadline = System.currentTimeMillis() + 1500;
            while (!eof[0] && System.currentTimeMillis() < readDeadline) {
                Thread.sleep(50);
            }

            int code = 0;
            try {
                code = proc.exitValue();
            } catch (Throwable t) {
                // 进程已退出但 exitValue 仍可能不可用，用 0 兜底，
                // 因为输出内容本身才是我们关心的
                code = 0;
            }
            return new Result(code, buf.toString("UTF-8"));
        } catch (Throwable t) {
            return new Result(-1, t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    /** ShizukuRemoteProcess 提供了 alive()，普通 Process 用 isAlive() 兜底。 */
    private static boolean isAlive(Process p) {
        try {
            if (p instanceof rikka.shizuku.ShizukuRemoteProcess) {
                return ((rikka.shizuku.ShizukuRemoteProcess) p).alive();
            }
        } catch (Throwable ignored) {}
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException stillRunning) {
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static Result exec(String command) {
        return exec(command, 15000);
    }
}
