package io.github.ming.recentsguard;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析 dumpsys activity recents，读取任务当前状态。
 * 只读，不修改任何东西。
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
    // 任务行有两种前缀：
    //   A=10520:com.tencent.mm       （affinity 形式，带 userId）
    //   I=com.xxx/.LauncherFrost     （intent 形式，无 userId）
    private static final Pattern P_PKG = Pattern.compile("(?:[AI]=)(?:\\d+:)?([a-zA-Z][\\w.]*)(?:/[\\w.$]+)?");
    private static final Pattern P_FLAGS = Pattern.compile("flg=0x([0-9a-fA-F]+)");

    private TaskScanner() {}

    /** 抓一次全量任务表。 */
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
                // 取 Task{... #12345 里的 id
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
                // intent 行读完就可以收尾这个任务
                cur = null;
            }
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
}
