package io.github.ming.recentsguard;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * 前台服务，定期巡检已接管任务的 flag。
 * 只读 dumpsys + 必要时重建任务，不碰系统数据。
 */
public class GuardService extends Service {

    private static final long INTERVAL_MS = 90_000L;
    private static final int NOTI_ID = 1001;

    private Handler handler;
    private Runnable loop;

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        loop = () -> {
            try {
                GuardEngine.runOnce(getApplicationContext());
            } catch (Throwable ignored) {}
            handler.postDelayed(loop, INTERVAL_MS);
        };
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground();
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
        if (Build.VERSION.SDK_INT >= 34) {
            // specialUse：不带 6 小时超时限制（dataSync 在 Android 15+ 会被限时）
            startForeground(NOTI_ID, b.build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTI_ID, b.build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTI_ID, b.build());
        }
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
        if (handler != null && loop != null) handler.removeCallbacks(loop);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
