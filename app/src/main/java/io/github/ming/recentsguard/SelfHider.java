package io.github.ming.recentsguard;

import android.app.ActivityManager;
import android.content.Context;

import java.util.List;

/**
 * 让本应用自己的最近任务卡片消失。
 *
 * 两条路：
 * 1. 优先用 shell 侧私有 API 就地改本应用任务的标记 —— 立即生效，可反复切换。
 * 2. 退回 ActivityManager.AppTask#setExcludeFromRecents（标准 API，无需特权）。
 *
 * 为什么需要第 1 条：标准 API 只改 base intent，对**已存在**的任务不生效，
 * 要等任务重建才看得到效果。这导致开关「只生效一次」——第一次切换后，
 * 之后再怎么切都像是无效的。
 */
final class SelfHider {

    private SelfHider() {}

    /** 读回当前任务是否已带隐藏标记。 */
    static boolean currentState(Context ctx) {
        Boolean r = readExcluded(ctx);
        return r != null && r;
    }

    private static Boolean readExcluded(Context ctx) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return null;
        List<ActivityManager.AppTask> tasks;
        try {
            tasks = am.getAppTasks();
        } catch (Throwable t) {
            return null;
        }
        if (tasks == null || tasks.isEmpty()) return null;
        boolean any = false;
        for (ActivityManager.AppTask task : tasks) {
            try {
                ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                if (info == null || info.baseIntent == null) continue;
                if ((info.baseIntent.getFlags()
                        & android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0) {
                    any = true;
                }
            } catch (Throwable ignored) {}
        }
        return any;
    }

    /** 取本应用当前任务的 taskId，拿不到返回 -1。 */
    private static int selfTaskId() {
        List<TaskScanner.TaskInfo> all = TaskScanner.scanAll();
        for (TaskScanner.TaskInfo t : all) {
            if (BuildConfig.PKG.equals(t.pkg)) return t.taskId;
        }
        return -1;
    }

    /**
     * 应用开关。
     *
     * @return null 表示成功；非 null 为失败原因
     */
    static String apply(Context ctx, boolean hide) {
        // 先试私有 API：就地生效，无需重启任务
        if (ShellService.isAvailable()) {
            int tid = selfTaskId();
            if (tid > 0) {
                int r = LaunchProxy.setExcluded(ctx, tid, hide);
                if (r == TaskApi.OK) {
                    // 同时把 base intent 也改一下，保证任务重建后仍生效
                    applyViaAppTask(ctx, hide);
                    return null;
                }
                if (r == TaskApi.FAILED) {
                    return "私有 API 调用失败（任务 " + tid + "）";
                }
                // NOT_SUPPORTED → 落到下面
            }
        }
        // 退回标准 API（只改 base intent，任务重建后才完整生效）
        return applyViaAppTask(ctx, hide);
    }

    private static String applyViaAppTask(Context ctx, boolean hide) {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return "拿不到 ActivityManager";
        List<ActivityManager.AppTask> tasks;
        try {
            tasks = am.getAppTasks();
        } catch (Throwable t) {
            return "无法获取本应用任务：" + t.getClass().getSimpleName();
        }
        if (tasks == null || tasks.isEmpty()) {
            return "当前没有本应用的任务（请先让本应用出现在最近任务里）";
        }
        int done = 0;
        Throwable last = null;
        for (ActivityManager.AppTask task : tasks) {
            try {
                task.setExcludeFromRecents(hide);
                done++;
            } catch (Throwable t) {
                last = t;
            }
        }
        if (done == 0) {
            return "设置失败：" + (last == null ? "未知原因" : last.getClass().getSimpleName());
        }
        return null;
    }
}
