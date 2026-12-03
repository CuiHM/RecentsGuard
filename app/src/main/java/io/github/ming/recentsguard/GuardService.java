package io.github.ming.recentsguard;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.HandlerThread;

/**
 * 前台服务，定期巡检已接管任务的 flag。
 * 只读 dumpsys + 必要时重建任务，不碰系统数据。
 */
public class GuardService extends Service {

    private static final long INTERVAL_MS = 10_000L;
    private static final int NOTI_ID = 1001;

    private HandlerThread worker;
    private volatile boolean destroyed;
    private Handler handler;
    private Runnable loop;

    @Override
    public void onCreate() {
        super.onCreate();
        worker = new HandlerThread("RecentsGuard-patrol");
        worker.start();
        handler = new Handler(worker.getLooper());
        loop = () -> {
            try {
                GuardEngine.runOnce(getApplicationContext());
            } catch (Throwable t) {
                android.util.Log.e("RecentsGuard", "巡检失败", t);
            }
            if (!destroyed) handler.postDelayed(loop, INTERVAL_MS);
        };
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startAsForeground();
        } catch (Throwable t) {
            // 前台服务启动失败时不能让进程崩溃；退回普通服务继续跑一轮巡检
            android.util.Log.e("RecentsGuard", "startForeground 失败", t);
            try {
                stopSelf();
            } catch (Throwable ignored) {}
            return START_NOT_STICKY;
        }
        handler.removeCallbacks(loop);
        handler.post(loop);
        return START_STICKY;
    }

    private void startAsForeground() {
        android.app.Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new android.app.Notification.Builder(this, ensureChannel());
        } else {
            b = new android.app.Notification.Builder(this);
        }
        b.setContentTitle("卡片隐形守护中")
                .setContentText("正在维持已接管应用的卡片状态")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true);

        // 关键：请求的类型必须与 AndroidManifest 中声明的一致，
        // 否则 startForeground 会抛 SecurityException。
        // 降级构建的 Manifest 是 dataSync，CI 构建是 specialUse，
        // 这里按声明去尝试，失败则逐级回退。
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startForeground(NOTI_ID, b.build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                return;
            } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                startForeground(NOTI_ID, b.build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                return;
            } catch (Throwable ignored) {}
        }
        startForeground(NOTI_ID, b.build());
    }

    private String ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
            String id = "guard";
            if (nm != null && nm.getNotificationChannel(id) == null) {
                nm.createNotificationChannel(new android.app.NotificationChannel(
                        id, "守护服务", android.app.NotificationManager.IMPORTANCE_MIN));
            }
            return id;
        }
        return "";
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (handler != null && loop != null) handler.removeCallbacks(loop);
        if (worker != null) worker.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
