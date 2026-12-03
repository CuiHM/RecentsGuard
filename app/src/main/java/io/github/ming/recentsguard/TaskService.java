package io.github.ming.recentsguard;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import java.lang.reflect.Method;

import rikka.shizuku.Shizuku;

/**
 * 运行在 shell 身份下的 UserService。
 *
 * 它由 Shizuku 以 shell(2000) 启动，因此可以：
 * 1. 直接拿到 IActivityTaskManager 的 binder 并反射调用私有方法
 * 2. 直接调用没有切面限制的 dumpsys
 *
 * 与 RecentsHider 的做法一致：核心是反射
 * <pre>IActivityTaskManager.setExcludeFromRecents(int taskId, boolean exclude)</pre>
 * 存在时对已存在任务就地修改，不重建、不杀进程。
 */
public class TaskService extends TaskServiceStub {

    private static final String TAG = "RGTaskService";

    @Override
    public int setExcluded(int taskId, boolean exclude) {
        try {
            Method m = findSetExcluded();
            if (m == null) {
                Log.e(TAG, "setExcludeFromRecents(int,boolean) not found");
                return TaskApi.NOT_SUPPORTED;
            }
            Object iatm = activityTaskManager();
            if (iatm == null) return TaskApi.FAILED;
            m.invoke(iatm, taskId, exclude);
            Log.d(TAG, "setExcludeFromRecents(" + taskId + "," + exclude + ") ok");
            return TaskApi.OK;
        } catch (Throwable t) {
            Log.e(TAG, "setExcluded failed", t);
            return TaskApi.FAILED;
        }
    }

    @Override
    public int probe() {
        try {
            return findSetExcluded() != null ? TaskApi.OK : TaskApi.NOT_SUPPORTED;
        } catch (Throwable t) {
            return TaskApi.FAILED;
        }
    }

    /** 找双参数版本的 setExcludeFromRecents。 */
    private Method findSetExcluded() {
        try {
            Object iatm = activityTaskManager();
            if (iatm == null) return null;
            for (Method m : iatm.getClass().getMethods()) {
                if (!"setExcludeFromRecents".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == int.class && p[1] == boolean.class) {
                    return m;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 反射拿 IActivityTaskManager。 */
    private Object activityTaskManager() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class)
                    .invoke(null, "activity_task");
            if (b == null) return null;
            Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
            return stub.getMethod("asInterface", IBinder.class).invoke(null, b);
        } catch (Throwable t) {
            Log.e(TAG, "activityTaskManager failed", t);
            return null;
        }
    }

    @Override
    public String listTasks() {
        return exec("dumpsys activity recents");
    }

    @Override
    public String listProcesses() {
        // 用 lru 而不是 processes：
        //  - `dumpsys activity processes` 输出近 1MB，且大多数行不带 oom
        //  - `dumpsys activity processes -a` 反而只给摘要（实测 3KB）
        //  - `dumpsys activity lru` 紧凑、每个进程都带 adj/procState 标签，最适合展示
        return exec("dumpsys activity lru");
    }

    private String exec(String cmd) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream in = p.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            }
            p.waitFor();
            return buf.toString("UTF-8");
        } catch (Throwable t) {
            Log.e(TAG, "exec failed: " + cmd, t);
            return "ERR:" + t;
        }
    }
}
