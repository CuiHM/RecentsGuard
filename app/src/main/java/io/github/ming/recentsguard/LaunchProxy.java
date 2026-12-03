package io.github.ming.recentsguard;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;

import java.util.List;

/**
 * 双模式启动代理。
 *
 * 主模式：Shizuku 以 shell 身份执行 am start，带 EXCLUDE_FROM_RECENTS，
 *         并能读回 dumpsys 校验结果。
 * 兜底：本 App 直接 startActivity，受 BAL 与 exported 约束，发完不校验。
 *
 * 红线：全程不修改系统数据、不写 settings、不改任何系统文件。
 */
final class LaunchProxy {

    static final int FLAG_NEW_TASK = 0x10000000;
    static final int FLAG_EXCLUDE = TaskScanner.FLAG_EXCLUDE_FROM_RECENTS;
    static final int COMBINED = FLAG_NEW_TASK | FLAG_EXCLUDE; // 0x10800000

    enum Mode { SHIZUKU, DIRECT }

    interface Callback {
        void onDone(boolean success, Mode mode, String detail);
    }

    private LaunchProxy() {}

    /**
     * 调 shell 侧私有 API 给指定 task 加/去 EXCLUDE_FROM_RECENTS flag。
     * 返回 TaskApi.OK / NOT_SUPPORTED / FAILED。
     * 服务不可用时返回 FAILED。
     */
    static int setExcluded(Context ctx, int taskId, boolean exclude) {
        ITaskService svc = ShellService.get(6000);
        if (svc == null) return TaskApi.FAILED;
        try {
            return svc.setExcluded(taskId, exclude);
        } catch (Throwable t) {
            return TaskApi.FAILED;
        }
    }

    static Mode currentMode() {
        return ShizukuShell.isAvailable() ? Mode.SHIZUKU : Mode.DIRECT;
    }

    /** 找到该包真正落地的 launcher Activity。跳板会吃掉 flag，所以要用 resolve 的结果。 */
    static String resolveLauncherActivity(Context ctx, String pkg) {
        PackageManager pm = ctx.getPackageManager();
        Intent probe = new Intent(Intent.ACTION_MAIN);
        probe.addCategory(Intent.CATEGORY_LAUNCHER);
        probe.setPackage(pkg);
        List<ResolveInfo> ris = pm.queryIntentActivities(probe, 0);
        if (ris == null || ris.isEmpty()) return null;
        ResolveInfo best = null;
        for (ResolveInfo ri : ris) {
            if (ri.activityInfo == null) continue;
            if (best == null) best = ri;
            // 优先 exported 的
            if (ri.activityInfo.exported) { best = ri; break; }
        }
        if (best == null || best.activityInfo == null) return null;
        return best.activityInfo.packageName + "/" + best.activityInfo.name;
    }

    static boolean isExported(Context ctx, String pkg, String activityName) {
        try {
            android.content.pm.ActivityInfo ai = ctx.getPackageManager()
                    .getActivityInfo(new android.content.ComponentName(pkg, activityName), 0);
            return ai.exported;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 统一入口。 */
    static void launch(Context ctx, String pkg, Callback cb) {
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            // 无 Shizuku 模式退化为旧式直接启动（resurrect 需要 shell 身份）
            if (!ShizukuShell.isAvailable()) {
                Mode mode = currentMode();
                String component = resolveLauncherActivity(ctx, pkg);
                if (component == null) {
                    h.post(() -> cb.onDone(false, mode, "找不到可启动的入口 Activity"));
                    return;
                }
                launchDirect(ctx, pkg, component.substring(component.indexOf('/') + 1), mode, cb, h);
                return;
            }
            // 有 Shizuku → 走统一守护函数（自动缓存前台 → 拉起 → 等 → 切回）
            GuardEngine.ResurrectResult rr = GuardEngine.resurrect(ctx, pkg);
            final String finalDetail = rr.detail + (rr.returnedToPrev
                    ? "（已切回原页面）" : "（已回桌面兜底）");
            final boolean finalSuccess = rr.success;
            h.post(() -> cb.onDone(finalSuccess, Mode.SHIZUKU, finalDetail));
        }).start();
    }

    private static void launchDirect(Context ctx, String pkg, String actName,
                                     Mode mode, Callback cb, android.os.Handler h) {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_LAUNCHER);
            i.setComponent(new android.content.ComponentName(pkg, actName));
            i.addFlags(COMBINED);
            i.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
            ctx.startActivity(i);
            // 本应用退出后，用反射读一次自己的任务，能读到就说明大概率生效
            h.postDelayed(() -> {
                Boolean ok = probeSelfTaskFlag(ctx, pkg);
                if (ok == null) {
                    cb.onDone(true, mode,
                            "已发送启动请求。无 Shizuku 时无法校验结果，"
                                    + "请切到别的应用后看最近任务里卡片是否消失。");
                } else if (ok) {
                    cb.onDone(true, mode, "已守护（无 Shizuku 兜底模式）。");
                } else {
                    cb.onDone(false, mode,
                            "任务已建立但 flag 未生效，通常是入口跳转导致。请尝试从其他入口启动。");
                }
            }, 1200);
        } catch (Throwable t) {
            h.post(() -> cb.onDone(false, mode, "启动失败: " + t.getMessage()));
        }
    }

    /**
     * 无 Shizuku 时，尝试用 AppTask 读自己的任务状态。
     * 只能读到本进程自己的任务；目标应用在别的进程时读不到，返回 null。
     */
    private static Boolean probeSelfTaskFlag(Context ctx, String pkg) {
        try {
            if (!pkg.equals(ctx.getPackageName())) return null;
            android.app.ActivityManager am = (android.app.ActivityManager)
                    ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<android.app.ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null || tasks.isEmpty()) return null;
            for (android.app.ActivityManager.AppTask t : tasks) {
                android.app.ActivityManager.RecentTaskInfo info = t.getTaskInfo();
                if (info == null || info.baseIntent == null) continue;
                return (info.baseIntent.getFlags()
                        & TaskScanner.FLAG_EXCLUDE_FROM_RECENTS) != 0;
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
