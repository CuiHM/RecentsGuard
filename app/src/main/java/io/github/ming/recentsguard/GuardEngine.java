package io.github.ming.recentsguard;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 维护已接管应用的任务 flag。
 *
 * 策略（保守）：
 * - 只处理用户显式配置为「保持」的应用
 * - 只在任务存在但 flag 丢失、且进程有前台服务时才重建
 * - 宁可不动，也不杀进程
 */
final class GuardEngine {

    private static final String TAG = "GuardEngine";
    private static final String PREF = "guard";
    private static final String KEY_TARGETS = "targets";
    private static final String KEY_HIDE_SELF = "hide_self";

    private GuardEngine() {}

    /** 本应用是否隐藏自己的最近任务卡片（默认关闭）。 */
    static boolean hideSelf(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY_HIDE_SELF, false);
    }

    static void setHideSelf(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HIDE_SELF, v).apply();
    }

    static Set<String> targets(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        return sp.getStringSet(KEY_TARGETS, new java.util.HashSet<>());
    }

    static void setTargets(Context ctx, Set<String> pkgs) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_TARGETS, new java.util.HashSet<>(pkgs)).apply();
    }

    static void addTarget(Context ctx, String pkg) {
        Set<String> s = targets(ctx);
        s.add(pkg);
        setTargets(ctx, s);
    }

    static void removeTarget(Context ctx, String pkg) {
        Set<String> s = targets(ctx);
        s.remove(pkg);
        setTargets(ctx, s);
    }

    static final class Report {
        int checked;
        int healthy;
        int repaired;
        int skipped;
        final List<String> notes = new ArrayList<>();
    }

    /** 跑一轮巡检。只在 Shizuku 可用时才有意义。 */
    static Report runOnce(Context ctx) {
        Report rep = new Report();
        if (!ShizukuShell.isAvailable()) {
            rep.notes.add("Shizuku 不可用，跳过巡检");
            return rep;
        }
        Set<String> targets = targets(ctx);
        if (targets.isEmpty()) {
            rep.notes.add("未配置目标应用");
            return rep;
        }
        List<TaskScanner.TaskInfo> tasks = TaskScanner.scan();
        for (String pkg : targets) {
            rep.checked++;
            TaskScanner.TaskInfo t = TaskScanner.find(tasks, pkg);
            if (t == null) {
                rep.skipped++;
                rep.notes.add(pkg + ": 无任务，不动（重建会冷启）");
                continue;
            }
            if (t.excluded()) {
                rep.healthy++;
                continue;
            }
            // flag 丢了
            if (!LaunchProxy.hasForegroundService(pkg)) {
                rep.skipped++;
                rep.notes.add(pkg + ": flag 丢失但无前台服务，跳过以免杀进程");
                continue;
            }
            String comp = LaunchProxy.resolveLauncherActivity(ctx, pkg);
            if (comp == null) {
                rep.skipped++;
                rep.notes.add(pkg + ": 找不到入口，跳过");
                continue;
            }
            ShizukuShell.exec("cmd activity stack remove " + t.taskId);
            try { Thread.sleep(700); } catch (InterruptedException ignored) {}
            ShizukuShell.Result r = ShizukuShell.exec(
                    "am start -W -f 0x" + Integer.toHexString(LaunchProxy.COMBINED) + " -n " + comp,
                    20000);
            try { Thread.sleep(600); } catch (InterruptedException ignored) {}
            TaskScanner.TaskInfo now = TaskScanner.find(TaskScanner.scan(), pkg);
            if (now != null && now.excluded()) {
                rep.repaired++;
                rep.notes.add(pkg + ": 已修复");
            } else {
                rep.skipped++;
                rep.notes.add(pkg + ": 修复失败");
            }
        }
        Log.d(TAG, "巡检完成 checked=" + rep.checked + " repaired=" + rep.repaired);
        return rep;
    }
}
