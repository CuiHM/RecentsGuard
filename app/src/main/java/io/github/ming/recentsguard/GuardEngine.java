package io.github.ming.recentsguard;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 维护已守护应用的任务 flag。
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
    private static final String KEY_ENHANCED_GUARD = "enhanced_guard";

    /** 正在执行 resurrect 的包名，防止并发重复拉起。 */
    private static final Set<String> resurrecting =
            Collections.synchronizedSet(new HashSet<>());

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

    /** 增强守护开关（默认关闭）：进程被杀时自动 resurrect。 */
    static boolean enhancedGuard(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENHANCED_GUARD, false);
    }

    static void setEnhancedGuard(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENHANCED_GUARD, v).apply();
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
        if (stored == null) return new HashSet<>();
        return new HashSet<>(stored);
    }

    static void setTargets(Context ctx, Set<String> pkgs) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_TARGETS, new HashSet<>(pkgs)).apply();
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
        boolean enhanced = enhancedGuard(ctx);
        List<TaskScanner.TaskInfo> tasks = TaskScanner.scanAll();
        for (String pkg : targets) {
            rep.checked++;
            TaskScanner.TaskInfo t = TaskScanner.find(tasks, pkg);
            boolean alive = TaskScanner.isProcessAlive(pkg);

            if (alive && (t == null || t.excluded())) {
                // 进程活着：task 不存在（本来就没卡片）或 flag 正常 → healthy
                rep.healthy++;
                continue;
            }

            if (alive && t != null && !t.excluded()) {
                // 进程活着但 flag 丢了 → 就地补
                int r = LaunchProxy.setExcluded(ctx, t.taskId, true);
                if (r == TaskApi.OK) {
                    rep.repaired++;
                    rep.notes.add(pkg + ": 已补回隐藏标记");
                } else {
                    rep.skipped++;
                    rep.notes.add(pkg + ": 私有 API 失败，跳过");
                }
                continue;
            }

            // 进程死了
            if (!enhanced) {
                rep.skipped++;
                rep.notes.add(pkg + ": 增强守护关闭，跳过");
                continue;
            }
            // 并发保护：如果正在 resurrect 就跳过
            if (resurrecting.contains(pkg)) {
                rep.skipped++;
                rep.notes.add(pkg + ": 正在复活中，跳过");
                continue;
            }
            ResurrectResult rr = resurrect(ctx, pkg);
            if (rr.success) {
                rep.repaired++;
                rep.notes.add(pkg + ": " + rr.detail);
            } else {
                rep.skipped++;
                rep.notes.add(pkg + ": " + rr.detail);
            }
        }
        return rep;
    }

    static final class ResurrectResult {
        boolean success;
        String detail;
        boolean returnedToPrev;  // 是否切回了原页面（false 表示 goHome 兜底）
    }

    /**
     * 统一守护函数：缓存当前前台 → 拉起目标 → 等待 → 切回原页面（失败则 goHome）。
     * 用于手动守护、手动复活、增强守护自动拉起。
     *
     * 必须在后台线程调用（内部会 sleep 5s）。
     */
    static ResurrectResult resurrect(Context ctx, String pkg) {
        ResurrectResult res = new ResurrectResult();
        if (!resurrecting.add(pkg)) {
            res.success = false;
            res.detail = "正在复活中，跳过";
            return res;
        }
        try {
            return doResurrect(ctx, pkg);
        } finally {
            resurrecting.remove(pkg);
        }
    }

    private static ResurrectResult doResurrect(Context ctx, String pkg) {
        ResurrectResult res = new ResurrectResult();

        // ① 缓存当前前台（mResumedActivity 行，从 dumpsys activity activities 解析）
        String prevComponent = captureForegroundComponent();
        // 如果解析失败，至少记录一下，后面切回就是 goHome 兜底
        boolean prevCaptured = prevComponent != null && !prevComponent.isEmpty();

        // ② 拉起目标（复用 LaunchProxy 内部逻辑）
        //    路径 A：task 已存在 → setExcluded 就地补
        //    路径 B：task 不存在 → am start -f EXCLUDE 冷启动
        LaunchProxy.Mode mode = LaunchProxy.currentMode();
        String component = LaunchProxy.resolveLauncherActivity(ctx, pkg);
        if (component == null) {
            res.success = false;
            res.detail = "找不到可启动的入口 Activity";
            goHome();
            res.returnedToPrev = false;
            return res;
        }
        if (!LaunchProxy.isExported(ctx, pkg, component.substring(component.indexOf('/') + 1))) {
            res.success = false;
            res.detail = "入口未导出，系统拒绝第三方启动";
            goHome();
            res.returnedToPrev = false;
            return res;
        }

        if (mode == LaunchProxy.Mode.SHIZUKU) {
            // 路径 A：task 已存在 → setExcluded 就地改标记
            List<TaskScanner.TaskInfo> tasks = TaskScanner.scanAll();
            TaskScanner.TaskInfo existing = TaskScanner.find(tasks, pkg);
            if (existing != null) {
                int r = LaunchProxy.setExcluded(ctx, existing.taskId, true);
                if (r == TaskApi.OK) {
                    // 就地改完也 am start 一下把它拉到前台让用户看到（仅手动守护时用户主动要求）
                    ShizukuShell.exec("am start -n " + component);
                }
                // 不管 setExcluded 成没成，都继续等 + 切回流程
            } else {
                // 路径 B：冷启动
                ShizukuShell.exec("am start -W -f 0x"
                        + Integer.toHexString(LaunchProxy.COMBINED)
                        + " -n " + component, 20000);
            }
        } else {
            // 无 Shizuku 兜底：直接 startActivity（受 BAL 限制）
            try {
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_MAIN);
                i.addCategory(android.content.Intent.CATEGORY_LAUNCHER);
                i.setComponent(new android.content.ComponentName(pkg,
                        component.substring(component.indexOf('/') + 1)));
                i.addFlags(LaunchProxy.COMBINED);
                ctx.startActivity(i);
            } catch (Throwable t) {
                res.success = false;
                res.detail = "启动失败：" + t.getMessage();
                goHome();
                res.returnedToPrev = false;
                return res;
            }
        }

        // ③ 等 5s
        try { Thread.sleep(5000); } catch (InterruptedException ignored) {}

        // 校验目标是否真的起了
        TaskScanner.TaskInfo info = TaskScanner.find(TaskScanner.scanAll(), pkg);
        boolean targetUp = info != null && info.excluded();
        if (info != null && !targetUp) {
            // task 有但 flag 丢了，再补一次
            LaunchProxy.setExcluded(ctx, info.taskId, true);
            targetUp = true; // 补完就算成功
        }
        res.success = targetUp;
        res.detail = targetUp ? "已拉起并建立隐藏卡片" : "拉起后未建立隐藏卡片";

        // ④ 切回原页面（am start -n 原组件，会重建）
        if (prevCaptured) {
            boolean switched = trySwitchBack(prevComponent);
            res.returnedToPrev = switched;
            if (!switched) {
                // 切回失败 → goHome 兜底
                goHome();
            }
        } else {
            res.returnedToPrev = false;
            goHome();
            res.detail += "（原页面未捕获，已回桌面）";
        }
        return res;
    }

    /** 从 dumpsys activity activities 里读 mResumedActivity 行，返回 "pkg/Activity" 形式。 */
    private static String captureForegroundComponent() {
        ShizukuShell.Result r = ShizukuShell.exec("dumpsys activity activities");
        if (r.out == null) return null;
        // 找 mResumedActivity: ActivityRecord{abc com.xxx/.Main t12345}
        Pattern p = Pattern.compile("mResumedActivity:\\s*ActivityRecord\\{[^}]*\\s([a-zA-Z][\\w.]*/[\\w.$]+)");
        Matcher m = p.matcher(r.out);
        if (m.find()) return m.group(1);
        return null;
    }

    private static boolean trySwitchBack(String component) {
        ShizukuShell.Result r = ShizukuShell.exec("am start -n " + component);
        // am start 命令返回 0 基本就是成功
        return r.ok();
    }

    private static void goHome() {
        ShizukuShell.exec("am start -a android.intent.action.MAIN -c android.intent.category.HOME");
    }
}
