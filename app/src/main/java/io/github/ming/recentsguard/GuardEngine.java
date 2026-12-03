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

    /**
     * 读取守护名单。
     *
     * 必须返回副本：SharedPreferences.getStringSet() 返回的是内部集合的同一个引用，
     * 直接往里 add 会让"写入前"和"写入后"是同一个对象，diff 认为没变化，导致保存丢失。
     * 这是"只能接管第一个应用"的根因。
     */
    static Set<String> targets(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        Set<String> stored = sp.getStringSet(KEY_TARGETS, null);
        if (stored == null) return new java.util.HashSet<>();
        return new java.util.HashSet<>(stored);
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
            // flag 丢了（通常是桌面启动触发 RESET_TASK_IF_NEEDED）。
            // 优先用私有 API 就地补，不重建、不杀进程 —— 这正是 RecentsHider 的做法。
            int r = LaunchProxy.setExcluded(ctx, t.taskId, true);
            if (r == TaskApi.OK) {
                rep.repaired++;
                rep.notes.add(pkg + ": 已就地补回隐藏标记");
                continue;
            }
            if (r == TaskApi.FAILED) {
                rep.skipped++;
                rep.notes.add(pkg + ": 私有 API 调用失败");
                continue;
            }
            // NOT_SUPPORTED：退回带 flag 冷启动
            String comp = LaunchProxy.resolveLauncherActivity(ctx, pkg);
            if (comp == null) {
                rep.skipped++;
                rep.notes.add(pkg + ": 找不到入口，跳过");
                continue;
            }
            ShizukuShell.exec(
                    "am start -f 0x" + Integer.toHexString(LaunchProxy.COMBINED) + " -n " + comp,
                    15000);
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            TaskScanner.TaskInfo now = TaskScanner.find(TaskScanner.scan(), pkg);
            if (now != null && now.excluded()) {
                rep.repaired++;
                rep.notes.add(pkg + ": 已重新带上隐藏标记");
            } else {
                rep.skipped++;
                rep.notes.add(pkg + ": 私有 API 不可用且任务被复用，需手动接管");
            }
        }
        return rep;
    }
}
