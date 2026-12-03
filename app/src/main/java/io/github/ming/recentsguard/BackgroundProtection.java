package io.github.ming.recentsguard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;

/** User-controlled background protection; never launches a target application's UI. */
final class BackgroundProtection {
    private BackgroundProtection() {}

    static void show(Activity activity, String pkg) {
        PowerManager pm = (PowerManager) activity.getSystemService(Activity.POWER_SERVICE);
        boolean exempt = pm != null && pm.isIgnoringBatteryOptimizations(pkg);
        new AlertDialog.Builder(activity)
                .setTitle("后台保护 · " + pkg)
                .setItems(new String[]{
                        "使用指南（省电 / 自启动 / 后台锁定）",
                        "打开应用设置",
                        "打开系统电池优化名单",
                        exempt ? "已豁免 Doze（点击重新检查）" : "通过 Shizuku 添加 Doze 豁免"
                }, (dialog, which) -> {
                    if (which == 0) guide(activity);
                    else if (which == 1) open(activity, new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
                    else if (which == 2) open(activity, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    else confirmExemption(activity, pkg);
                }).setNegativeButton("关闭", null).show();
    }

    private static void guide(Activity activity) {
        new AlertDialog.Builder(activity).setTitle("小米 / HyperOS 后台保护")
                .setMessage("在目标应用的系统设置中，将省电策略设为“无限制”，并允许后台自启动。入口会随系统版本变化，也可在系统设置中搜索“自启动”。\n\n"
                        + "在最近任务中长按目标应用卡片，选择锁定（锁形图标）。已隐藏的卡片可能无法操作，请在接管隐藏前完成锁定。\n\n"
                        + "同样建议为卡片隐形和 Shizuku 配置省电与自启动。重启后仍需按 Shizuku 的要求重新激活服务。\n\n"
                        + "这些设置降低回收概率，不保证进程常驻。自启动和锁定由系统管理，本应用不能可靠读取或自动开启，也不会显示为已完成。")
                .setPositiveButton("知道了", null).show();
    }

    private static void open(Activity activity, Intent intent) {
        try { activity.startActivity(intent); }
        catch (RuntimeException e) {
            new AlertDialog.Builder(activity).setMessage("此系统未提供该设置入口，请手动进入系统设置搜索省电或自启动。")
                    .setPositiveButton("知道了", null).show();
        }
    }

    private static void confirmExemption(Activity activity, String pkg) {
        new AlertDialog.Builder(activity).setTitle("添加系统 Doze 豁免")
                .setMessage("仅为此应用添加系统电池优化豁免，可能增加耗电。不会修改小米自启动或后台锁定，不会启动目标应用。\n\n"
                        + "移出守护名单不会撤销系统设置；可在系统电池优化名单中恢复优化。")
                .setNegativeButton("取消", null)
                .setPositiveButton("添加并检查", (d, w) -> new Thread(() -> {
                    String result;
                    if (!pkg.matches("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")) {
                        result = "包名无效，未执行操作";
                    } else if (!ShizukuShell.isAvailable()) {
                        result = "Shizuku 未连接或未授权，请先启动并授权，或使用系统电池优化名单手动设置";
                    } else {
                        ShizukuShell.exec("cmd deviceidle whitelist +" + pkg, 10000);
                        PowerManager pm = (PowerManager) activity.getSystemService(Activity.POWER_SERVICE);
                        result = pm != null && pm.isIgnoringBatteryOptimizations(pkg)
                                ? "已确认：系统 Doze 豁免已生效。小米省电、自启动、锁定仍需手动设置。"
                                : "未确认豁免生效：系统可能不支持或拒绝操作，请从系统电池优化名单手动设置。";
                    }
                    final String message = result;
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            new AlertDialog.Builder(activity).setMessage(message)
                                    .setPositiveButton("知道了", null).show();
                        }
                    });
                }, "BackgroundProtection").start()).show();
    }
}
