package io.github.ming.recentsguard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 读取任务当前状态。
 *
 * 两套查询路径：
 * - scan()     → dumpsys activity recents（用户可见视图，EXCLUDE_FROM_RECENTS 的 task 会被过滤掉）
 * - scanAll()  → dumpsys activity activities（全量 dump，不过滤，能看到 EXCLUDE 的 task）
 */
final class TaskScanner {

    static final int FLAG_EXCLUDE_FROM_RECENTS = 0x00800000;

    static final class TaskInfo {
        int taskId = -1;
        String pkg = "";
        int flags = 0;
        boolean visibleInRecents = true;

        boolean excluded() {
            return (flags & FLAG_EXCLUDE_FROM_RECENTS) != 0;
        }
    }

    private static final Pattern P_TASK_ID = Pattern.compile("#(\\d+)");
    // recents dump 任务行：
    //   A=10520:com.tencent.mm       （affinity 形式，带 userId）
    //   I=com.xxx/.LauncherFrost     （intent 形式，无 userId）
    private static final Pattern P_PKG = Pattern.compile("(?:[AI]=)(?:\\d+:)?([a-zA-Z][\\w.]*)(?:/[\\w.$]+)?");
    private static final Pattern P_FLAGS = Pattern.compile("flg=0x([0-9a-fA-F]+)");

    // activities dump 里 TaskRecord 行：
    // TaskRecord{12345 u0 com.xxx/.MainActivity}
    // ActivityRecord 行：
    //   ActivityRecord{abc com.xxx/.MainActivity t12345}
    private static final Pattern P_ACT_TASK = Pattern.compile("t(\\d+)[\\s}]");
    private static final Pattern P_ACT_PKG = Pattern.compile("ActivityRecord\\{[^}]*\\s([a-zA-Z][\\w.]*)/");

    private TaskScanner() {}

    /**
     * 用户可见视图：dumpsys activity recents。
     * EXCLUDE_FROM_RECENTS 的 task 会被系统过滤掉（AOSP RecentTasks.getRecentTasksImpl()）。
     */
    static List<TaskInfo> scan() {
        List<TaskInfo> list = new ArrayList<>();
        ShizukuShell.Result r = ShizukuShell.exec("dumpsys activity recents");
        if (r.out == null || r.out.isEmpty()) return list;

        String[] lines = r.out.split("\n");
        TaskInfo cur = null;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("* Recent #")) {
                cur = new TaskInfo();
                Matcher mtId = P_TASK_ID.matcher(t);
                int hash = t.indexOf("Task{");
                if (hash >= 0) {
                    Matcher m2 = P_TASK_ID.matcher(t.substring(hash));
                    if (m2.find()) cur.taskId = Integer.parseInt(m2.group(1));
                }
                Matcher mPkg = P_PKG.matcher(t);
                if (mPkg.find()) cur.pkg = mPkg.group(1);
                list.add(cur);
                continue;
            }
            if (cur != null && t.startsWith("intent={")) {
                Matcher mf = P_FLAGS.matcher(t);
                if (mf.find()) {
                    cur.flags = (int) Long.parseLong(mf.group(1), 16);
                }
                cur = null;
            }
        }
        return list;
    }

    /**
     * 全量视图：dumpsys activity activities，绕过 EXCLUDE_FROM_RECENTS 过滤。
     * 从 ActivityRecord 反推所属 task 和包名，再合并去重。
     */
    static List<TaskInfo> scanAll() {
        List<TaskInfo> list = new ArrayList<>();
        ShizukuShell.Result r = ShizukuShell.exec("dumpsys activity activities");
        if (r.out == null || r.out.isEmpty()) return list;

        String[] lines = r.out.split("\n");

        // 第一遍：从 TaskRecord 行提取 taskId → base intent flags 映射
        // 第二遍：从 ActivityRecord 行提取 taskId → pkg 映射
        // 然后合并

        // Map<taskId, baseIntentFlags>
        Map<Integer, Integer> taskFlags = new LinkedHashMap<>();
        // Map<taskId, pkg>
        Map<Integer, String> taskPkg = new LinkedHashMap<>();

        int curTaskId = -1;
        for (String line : lines) {
            String t = line.trim();

            // TaskRecord 行：TaskRecord{12345 u0 com.xxx/.MainActivity}
            // 注意：有些 dump 格式是 TaskRecord{12345 0 com.xxx/.MainActivity}
            if (t.startsWith("TaskRecord{")) {
                Matcher m = P_TASK_ID.matcher(t);
                if (m.find()) {
                    curTaskId = Integer.parseInt(m.group(1));
                    // TaskRecord 行里也能解析出包名
                    Matcher p = P_ACT_PKG.matcher(t);
                    if (p.find() && !taskPkg.containsKey(curTaskId)) {
                        taskPkg.put(curTaskId, p.group(1));
                    }
                }
                continue;
            }

            // base intent 行：  baseIntent={Intent { flg=0x10800000 cmp=com.xxx/.MainActivity }}
            if (curTaskId > 0 && (t.contains("baseIntent") || t.startsWith("Intent {"))) {
                Matcher mf = P_FLAGS.matcher(t);
                if (mf.find()) {
                    int f = (int) Long.parseLong(mf.group(1), 16);
                    taskFlags.put(curTaskId, f);
                }
            }

            // ActivityRecord 行：
            //   ActivityRecord{abc com.xxx/.MainActivity t12345}
            //   ActivityRecord{abc u0 com.xxx/.MainActivity t12345}
            if (t.startsWith("ActivityRecord{")) {
                Matcher mActPkg = P_ACT_PKG.matcher(t);
                Matcher mActTask = P_ACT_TASK.matcher(t);
                if (mActPkg.find() && mActTask.find()) {
                    int tid = Integer.parseInt(mActTask.group(1));
                    if (!taskPkg.containsKey(tid)) {
                        taskPkg.put(tid, mActPkg.group(1));
                    }
                }
            }

            // 遇到空行或 TaskRecord 切换，重置 curTaskId
            if (t.isEmpty() || t.startsWith("TaskRecord{")) {
                if (!t.startsWith("TaskRecord{")) curTaskId = -1;
            }
        }

        // 合并
        for (Map.Entry<Integer, String> e : taskPkg.entrySet()) {
            TaskInfo info = new TaskInfo();
            info.taskId = e.getKey();
            info.pkg = e.getValue();
            info.flags = taskFlags.getOrDefault(e.getKey(), 0);
            list.add(info);
        }
        return list;
    }

    static TaskInfo find(List<TaskInfo> all, String pkg) {
        for (TaskInfo t : all) {
            if (t.pkg.equals(pkg)) return t;
        }
        return null;
    }

    /** 进程是否存活（pidof 只读查询）。 */
    static boolean isProcessAlive(String pkg) {
        ShizukuShell.Result r = ShizukuShell.exec("pidof " + pkg);
        return r.out != null && !r.out.trim().isEmpty();
    }

    /**
     * 找目标 App 里能无声拉起进程的入口（exported Service 或 BroadcastReceiver）。
     * 优先 Service（拉起后可能自带前台 Service 保活），其次 Receiver。
     *
     * @return "service:类名" / "receiver:action:组件" / null（找不到）
     */
    static String findSilentEntry(String pkg) {
        ShizukuShell.Result r = ShizukuShell.exec(
                "dumpsys package " + pkg, 10000);
        if (r.out == null || r.out.isEmpty()) return null;

        // 从 dumpsys package 里找 exported=true 的 Service 或 Receiver
        // 格式大致：
        //   Service{1234567 com.xxx/.SomeService}
        //     enabled=true exported=true ...
        //   Receiver{abcdef com.xxx/.BootReceiver}
        //     enabled=true exported=true ...
        String[] lines = r.out.split("\n");
        String currentType = null;       // "service" / "receiver"
        String currentComp = null;       // 类名，如 "com.xxx/.SomeService"
        String currentAction = null;     // receiver 的默认 action
        boolean exported = false;

        // 第一遍：找 Service
        for (String line : lines) {
            String t = line.trim();
            // Service 行示例： Service{1234567 com.tencent.mm/.MMService}
            if (t.startsWith("Service{") || (t.contains(" Service{") && t.contains("} " + pkg))) {
                currentType = "service";
                Matcher m = Pattern.compile("Service\\{[^}]*\\}\\s+([a-zA-Z][\\w.]*)/([\\w.$]+)").matcher(t);
                if (m.find()) currentComp = m.group(1) + "/" + m.group(2);
                exported = false;
                continue;
            }
            // Receiver 行示例： Receiver{abcdef com.xxx/.BootReceiver}
            if (t.startsWith("Receiver{") || (t.contains(" Receiver{") && t.contains("} " + pkg))) {
                currentType = "receiver";
                Matcher m = Pattern.compile("Receiver\\{[^}]*\\}\\s+([a-zA-Z][\\w.]*)/([\\w.$]+)").matcher(t);
                if (m.find()) currentComp = m.group(1) + "/" + m.group(2);
                exported = false;
                currentAction = null;
                continue;
            }
            if (currentType != null && t.contains("exported=true")) {
                exported = true;
            }
            if (currentType != null && t.contains("android.intent.action.BOOT_COMPLETED")) {
                currentAction = "android.intent.action.BOOT_COMPLETED";
            }
            // Service 块结束：遇到空行或下一个 Service/Receiver
            if (currentType != null && (t.isEmpty()
                    || t.startsWith("Service{")
                    || t.startsWith("Receiver{"))) {
                if (exported && currentComp != null) {
                    if ("service".equals(currentType)) {
                        return "service:" + currentComp;
                    } else if ("receiver".equals(currentType) && currentAction != null) {
                        return "receiver:" + currentAction + ":" + currentComp;
                    }
                }
                currentType = null;
                currentComp = null;
                exported = false;
                currentAction = null;
            }
        }
        // 最后一个块
        if (currentType != null && exported && currentComp != null) {
            if ("service".equals(currentType)) {
                return "service:" + currentComp;
            } else if ("receiver".equals(currentType) && currentAction != null) {
                return "receiver:" + currentAction + ":" + currentComp;
            }
        }
        return null;
    }
}
