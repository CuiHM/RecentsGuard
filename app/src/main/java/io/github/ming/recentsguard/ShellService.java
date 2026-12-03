package io.github.ming.recentsguard;

import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.Shizuku;

/**
 * 绑定 Shizuku UserService（shell 身份），提供隐藏与进程查询能力。
 *
 * 与 RecentsHider 的 TaskHideBridge 同理：binder 在进程内共享并缓存，
 * 避免每次调用都重新绑定（首次绑定经常超过 2 秒，磁贴/短任务会超时）。
 */
final class ShellService {

    private static final Object LOCK = new Object();
    private static volatile ITaskService sService;
    private static volatile boolean sBinding;

    private ShellService() {}

    static boolean isAvailable() {
        return ShizukuShell.isAvailable();
    }

    /** 已绑定的服务，可能为 null。 */
    static ITaskService peek() {
        return sService;
    }

    /**
     * 获取服务，必要时绑定。阻塞直到超时。
     *
     * @return 服务实例，失败返回 null
     */
    static ITaskService get(long timeoutMs) {
        ITaskService s = sService;
        if (s != null) return s;

        synchronized (LOCK) {
            s = sService;
            if (s != null) return s;
            if (!Shizuku.pingBinder()) return null;
            try {
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    return null;
                }
            } catch (Throwable t) {
                return null;
            }
            if (sBinding) {
                // 别人正在绑，等它
                try { LOCK.wait(timeoutMs); } catch (InterruptedException ignored) {}
                return sService;
            }
            sBinding = true;
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean failed = new AtomicBoolean(false);

        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                ITaskService svc = TaskServiceStub.asInterface(binder);
                synchronized (LOCK) {
                    sService = svc;
                    sBinding = false;
                    LOCK.notifyAll();
                }
                latch.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                synchronized (LOCK) {
                    sService = null;
                    LOCK.notifyAll();
                }
            }
        };

        try {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(BuildConfig.PKG, TaskService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("tasksvc")
                    .debuggable(false)
                    .version(3);
            Shizuku.bindUserService(args, conn);
        } catch (Throwable t) {
            synchronized (LOCK) {
                sBinding = false;
                LOCK.notifyAll();
            }
            return null;
        }

        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        } finally {
            synchronized (LOCK) {
                if (sService == null) sBinding = false;
                LOCK.notifyAll();
            }
        }
        return sService;
    }
}
