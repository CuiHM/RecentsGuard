package io.github.ming.recentsguard;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.io.*;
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

    private static void shLog(String msg) {
        try {
            String s = msg.replace("'", " ");
            Runtime.getRuntime().exec(new String[]{"sh", "-c",
                "echo '[RG] " + s + "' >> /sdcard/Download/rg.log"});
        } catch (Throwable ignored) {}
    }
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
            ResurrectResult rr = resurrect(ctx, pkg, false);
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
        boolean returnedToPrev;  // 是否切回了原页面（手动模式下永远为 false）
    }

    /**
     * 统一守护函数：拉起目标 → 等待 → 可选切回原页面。
     *
     * @param skipSwitchBack true=手动触发（startBtn / 「守护」按钮 / 「复活」按钮），
     *                       只拉起不切回；false=自动触发（增强守护巡检进程死亡），
     *                       拉起后切回原页面，失败则 goHome。
     *
     * 必须在后台线程调用（内部会 sleep 5s）。
     */
    static ResurrectResult resurrect(Context ctx, String pkg, boolean skipSwitchBack) {
        ResurrectResult res = new ResurrectResult();
        if (!resurrecting.add(pkg)) {
            res.success = false;
            res.detail = "正在复活中，跳过";
            return res;
        }
        try {
            return doResurrect(ctx, pkg, skipSwitchBack);
        } finally {
            resurrecting.remove(pkg);
        }
    }

    /** 便捷入口：手动模式（skipSwitchBack = true）。 */
    static ResurrectResult resurrect(Context ctx, String pkg) {
        return resurrect(ctx, pkg, true);
    }

    private static ResurrectResult doResurrect(Context ctx, String pkg, boolean skipSwitchBack) {
        ResurrectResult res = new ResurrectResult();

        // ① 手动模式不需要缓存前台；自动模式才要
        String prevComponent = skipSwitchBack ? null : captureForegroundComponent();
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

        // ③ 轮询确认目标抢前台：am start -W 已保证 task 存在，
        //    这里只需要确认它真的在前台（不是 launcher 或跳板）。
        //    单个 dumpsys activity activities + topResumedActivity 正则，
        //    比原来 scanAll() + dumpsys top 两个 shell 命令轻很多。
        String pkgPfx = pkg + "/";
        long deadline = System.currentTimeMillis() + 3000;
        shLog("poll start target=" + pkg);
        boolean targetOnTop = false;
        while (System.currentTimeMillis() < deadline) {
            ShizukuShell.Result r = ShizukuShell.exec("dumpsys activity activities");
            if (r.out != null) {
                // topResumedActivity=ActivityRecord{... pkg/.Activity ...}
                String top = matchFirst(r.out,
                        "topResumedActivity\\s*=\\s*ActivityRecord\\{[^}]*?\\s([a-zA-Z][\\w.]*/[\\w.$]+)");
                if (top == null) {
                    // 旧版本兜底：mResumedActivity: ActivityRecord{...}
                    top = matchFirst(r.out,
                            "mResumedActivity\\s*:\\s*ActivityRecord\\{[^}]*?\\s([a-zA-Z][\\w.]*/[\\w.$]+)");
                }
                if (top != null && top.startsWith(pkgPfx)) {
                    targetOnTop = true;
                    break;
                }
            }
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
        }
        shLog("poll done target=" + pkg + " onTop=" + targetOnTop);

        // 确认 task 状态 + flag
        List<TaskScanner.TaskInfo> tasks = TaskScanner.scanAll();
        TaskScanner.TaskInfo info = TaskScanner.find(tasks, pkg);
        boolean targetUp = false;
        if (info != null && info.excluded()) {
            targetUp = true;
        } else if (info != null) {
            // task 有但 flag 丢了，补一次
            LaunchProxy.setExcluded(ctx, info.taskId, true);
            targetUp = true;
        }
        res.success = targetUp;
        res.detail = targetUp ? "已拉起并建立隐藏卡片" : "拉起后未建立隐藏卡片";

        // 手动模式：拉起完就停，不切回不 goHome，让用户停在目标应用
        if (skipSwitchBack) {
            res.returnedToPrev = false;
            return res;
        }

        // 自动模式（增强守护）：拉起后切回原页面；抓不到原页面就停在目标应用（不 goHome）
        if (prevCaptured) {
            boolean switched = trySwitchBack(prevComponent);
            res.returnedToPrev = switched;
            if (!switched) {
                // 切回失败 → goHome 兜底（总比留在刚拉起的目标应用好）
                goHome();
            }
        } else {
            res.returnedToPrev = false;
            // 原页面没抓到，不回桌面——停在刚拉起的目标应用
            res.detail += "（原页面未捕获，停留在目标应用）";
        }
        return res;
    }

    /** 读当前前台 Activity 组件名，返回 "pkg/Activity" 形式，失败返回 null。 */
    private static String captureForegroundComponent() {
        ShizukuShell.Result r = ShizukuShell.exec("dumpsys activity activities");
        if (r.out == null) return null;
        // 方案 1：Android 15+（API 35+）— topResumedActivity=ActivityRecord{... pkg/.Activity ...}
        // ActivityRecord{ hash u0 pkg/.Activity taskId }
        // 用非贪婪 [^}]*? 避免把 pkg 也吞掉
        String hit = matchFirst(
                r.out,
                "topResumedActivity\\s*=\\s*ActivityRecord\\{[^}]*?\\s([a-zA-Z][\\w.]*/[\\w.$]+)\\s");
        if (hit == null) {
            // 尝试末尾空格后没更多内容的场景
            hit = matchFirst(
                    r.out,
                    "topResumedActivity\\s*=\\s*ActivityRecord\\{[^}]*\\s([a-zA-Z][\\w.]*/[\\w.$]+)\\}");
        }
        if (hit != null) return hit;
        // 方案 2：旧版本 — mResumedActivity: ActivityRecord{... pkg/.Activity}
        hit = matchFirst(
                r.out,
                "mResumedActivity\\s*:\\s*ActivityRecord\\{[^}]*?\\s([a-zA-Z][\\w.]*/[\\w.$]+)\\s");
        if (hit == null) {
            hit = matchFirst(
                    r.out,
                    "mResumedActivity\\s*:\\s*ActivityRecord\\{[^}]*\\s([a-zA-Z][\\w.]*/[\\w.$]+)\\}");
        }
        if (hit != null) return hit;
        // 方案 3（兜底）：dumpsys activity top → ACTIVITY pkg/Activity ...
        r = ShizukuShell.exec("dumpsys activity top");
        if (r.out != null) {
            hit = matchFirst(
                    r.out,
                    "^ACTIVITY\\s+([a-zA-Z][\\w.]*/[\\w.$]+)\\b");
            if (hit != null) return hit;
        }
        return null;
    }

    /** 在文本里找第一个匹配正则的 pkg/Activity（单行模式，不跨行）。 */
    private static String matchFirst(String text, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static boolean trySwitchBack(String component) {
        ShizukuShell.Result r = ShizukuShell.exec("am start -n " + component);
        shLog("trySwitchBack cmd=am start -n " + component + " code=" + r.code + " out=" + (r.out!=null?r.out.substring(0,Math.min(200,r.out.length())):"null"));
        // am start 命令返回 0 基本就是成功
        return r.ok();
    }

    private static void goHome() {
        ShizukuShell.exec("am start -a android.intent.action.MAIN -c android.intent.category.HOME");
    }
}
