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
        Handler h = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Mode mode = currentMode();
            String component = resolveLauncherActivity(ctx, pkg);
            if (component == null) {
                h.post(() -> cb.onDone(false, mode, "找不到可启动的入口 Activity"));
                return;
            }
            String actName = component.substring(component.indexOf('/') + 1);
            if (!isExported(ctx, pkg, actName)) {
                h.post(() -> cb.onDone(false, mode,
                        "入口未导出，系统拒绝任何第三方启动（含 shell）"));
                return;
            }
            if (mode == Mode.SHIZUKU) {
                launchViaShizuku(ctx, pkg, component, mode, cb, h);
            } else {
                launchDirect(ctx, pkg, actName, mode, cb, h);
            }
        }).start();
    }

    private static void launchViaShizuku(Context ctx, String pkg, String component,
                                         Mode mode, Callback cb, Handler h) {
        List<TaskScanner.TaskInfo> tasks = TaskScanner.scanAll();
        TaskScanner.TaskInfo existing = TaskScanner.find(tasks, pkg);

        // 路径 A：任务已存在 → 优先用私有 API 就地改标记（不重建、不杀进程）
        if (existing != null) {
            int r = setExcluded(ctx, existing.taskId, true);
            if (r == TaskApi.OK) {
                String cmd = "am start -n " + component;
                ShizukuShell.exec(cmd);
                h.post(() -> cb.onDone(true, mode,
                        "已就地隐藏（私有 API），任务与进程均未重建"));
                return;
            }
            if (r == TaskApi.FAILED) {
                // 方法存在但调用失败，别再盲目重建
                h.post(() -> cb.onDone(false, mode,
                        "私有 API 调用失败（任务 " + existing.taskId + "）"));
                return;
            }
            // NOT_SUPPORTED → 继续走下面的重建路径
        }

        // 路径 B：任务不存在或私有 API 不支持 → 带 flag 冷启动
        String cmd = "am start -W -f 0x" + Integer.toHexString(COMBINED) + " -n " + component;
        ShizukuShell.Result r = ShizukuShell.exec(cmd, 20000);

        TaskScanner.TaskInfo after = null;
        List<TaskScanner.TaskInfo> lastScan = null;
        for (int i = 0; i < 4; i++) {
            sleep(i == 0 ? 700 : 900);
            lastScan = TaskScanner.scanAll();
            after = TaskScanner.find(lastScan, pkg);
            if (after != null) break;
        }
        boolean ok = after != null && after.excluded();
        String detail;
        if (after == null) {
            detail = "启动命令已发出，但等 3 秒仍读不到该应用的任务。"
                    + "当前共扫描到 " + (lastScan == null ? 0 : lastScan.size()) + " 个任务"
                    + "（" + samplePkgs(lastScan) + "）。"
                    + (r.ok() ? "" : " am 返回：" + brief(r.out));
        } else if (!ok) {
            // 建了任务但 flag 没留下，再试一次私有 API
            int r2 = setExcluded(ctx, after.taskId, true);
            if (r2 == TaskApi.OK) {
                ok = true;
                detail = "已通过私有 API 补上隐藏标记（任务 " + after.taskId + "）";
            } else {
                detail = "任务已建立但 flag 丢失（入口 Activity 把 flag 洗掉了）。";
            }
        } else {
            detail = "已接管，flag=" + Integer.toHexString(after.flags) + "，切走后卡片不再显示。";
        }
        final boolean okf = ok;
        h.post(() -> cb.onDone(okf, mode, detail));
    }

    /**
     * 调 shell 侧私有 API。返回 TaskApi.OK / NOT_SUPPORTED / FAILED。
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

    private static void launchDirect(Context ctx, String pkg, String actName,
                                     Mode mode, Callback cb, Handler h) {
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
                    cb.onDone(true, mode, "已接管（无 Shizuku 兜底模式）。");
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


    private static String brief(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }

    /** 失败时把实际扫到的包名列几个出来，便于判断是解析问题还是真没任务。 */
    private static String samplePkgs(List<TaskScanner.TaskInfo> list) {
        if (list == null || list.isEmpty()) return "解析到的包名均为空";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (TaskScanner.TaskInfo t : list) {
            if (t.pkg == null || t.pkg.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(t.pkg);
            if (++n >= 4) break;
        }
        return sb.length() == 0 ? "解析到的包名均为空" : sb.toString();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
