package io.github.ming.recentsguard;

import android.os.IBinder;

/**
 * 通过 shell 身份反射调用 IActivityTaskManager.setExcludeFromRecents(int, boolean)。
 *
 * 为什么必须走 shell：
 * App 进程 uid 通不过服务端校验，Shizuku 的 shell(2000) 才行。
 * Shizuku 的 newProcess 已经在跑 shell，但我们拿不到它的 JVM 反射环境，
 * 因此在 shell 里用 app_process 起一个临时 JVM 执行本类的 main。
 *
 * 参考实现思路来自 czeyu31/RecentsHider（它把代码放在 Shizuku UserService 里，
 * 本质同样是借 shell 身份反射这个私有方法）。
 *
 * 失败时返回 NOT_SUPPORTED，调用方退回 am start 方案。
 */
final class TaskApi {

    static final int NOT_SUPPORTED = 0;
    static final int OK = 1;
    static final int FAILED = -1;

    /** shell 侧执行用的 dex 落盘路径。 */
    static final String SHELL_DEX = "/data/local/tmp/recentsguard_api.dex";

    private TaskApi() {}

    /**
     * 生成在 shell 中执行的命令。
     *
     * 依赖：dex 已由 {@link #ensureShellDex()} 放到 SHELL_DEX，
     * 且 dex 内含 io.github.ming.recentsguard.shell.TaskApiMain。
     */
    static String buildCommand(int taskId, boolean exclude) {
        return "CLASSPATH=" + SHELL_DEX
                + " app_process /system/bin "
                + "io.github.ming.recentsguard.shell.TaskApiMain "
                + taskId + ' ' + (exclude ? "true" : "false");
    }

    static int parseResult(String out) {
        if (out == null) return FAILED;
        if (out.contains("RESULT=OK")) return OK;
        if (out.contains("RESULT=NOT_SUPPORTED")) return NOT_SUPPORTED;
        return FAILED;
    }
}
