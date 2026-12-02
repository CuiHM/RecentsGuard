package io.github.ming.recentsguard;

import android.app.ActivityManager;
import android.content.Context;

import java.util.List;

/**
 * 让本应用自己的最近任务卡片消失。
 *
 * 原理：android.app.ActivityManager.AppTask#setExcludeFromRecents(boolean)
 * 只作用调用者自己的任务，uid 校验通过，因此不需要 root / Shizuku / 任何权限。
 * 它只改 base intent 的 FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS，
 * 不删除任务、不影响进程存活。
 */
final class SelfHider {

    private SelfHider() {}

    /** 开关是否已生效（读回当前任务的 flag 状态）。 */
    static boolean currentState(Context ctx) {
        Boolean r = readExcluded(ctx);
        return r != null && r;
    }

    /** 读不到任务时返回 null。 */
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
        // 任一本应用任务带了排除标记，即认为已隐藏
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

    /**
     * 应用开关。
     *
     * @return null 表示成功；非 null 为失败原因
     */
    static String apply(Context ctx, boolean hide) {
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
