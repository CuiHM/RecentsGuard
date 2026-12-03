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
        List<TaskScanner.TaskInfo> tasks = TaskScanner.scanAll();
        for (String pkg : targets) {
            rep.checked++;
            TaskScanner.TaskInfo t = TaskScanner.find(tasks, pkg);
            if (t != null && t.excluded()) {
                // 任务存在且 flag 正常 → 不动
                rep.healthy++;
                continue;
            }

            // 进入修复流程：task 不存在 或 flag 丢失
            // 优先尝试私有 API 就地补 flag（仅当 task 存在时才有意义）
            boolean repaired = false;
            String detail;
            if (t != null) {
                int r = LaunchProxy.setExcluded(ctx, t.taskId, true);
                if (r == TaskApi.OK) {
                    repaired = true;
                    detail = "已就地补回隐藏标记";
                } else {
                    // FAILED / NOT_SUPPORTED → 统一走 am start 兜底
                    repaired = tryLaunchWithFlag(ctx, pkg);
                    detail = "私有 API " + (r == TaskApi.FAILED ? "调用失败" : "不支持")
                            + "，已静默拉起带隐藏标记";
                }
            } else {
                // task 不存在（进程已死）→ 静默拉起
                repaired = tryLaunchWithFlag(ctx, pkg);
                detail = "无任务，已静默拉起带隐藏标记";
            }

            if (repaired) {
                rep.repaired++;
                rep.notes.add(pkg + ": " + detail);
            } else {
                rep.skipped++;
                rep.notes.add(pkg + ": " + detail + "（无入口或拉起失败）");
            }
        }
        return rep;
    }

    /** 代发 am start -f EXCLUDE_FROM_RECENTS，静默拉起目标应用。 */
    private static boolean tryLaunchWithFlag(android.content.Context ctx, String pkg) {
        String comp = LaunchProxy.resolveLauncherActivity(ctx, pkg);
        if (comp == null) return false;
        ShizukuShell.exec(
                "am start -f 0x" + Integer.toHexString(LaunchProxy.COMBINED) + " -n " + comp,
                15000);
        try { Thread.sleep(500); } catch (InterruptedException ignored) {}
        TaskScanner.TaskInfo now = TaskScanner.find(TaskScanner.scanAll(), pkg);
        return now != null && now.excluded();
    }
}
