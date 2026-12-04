package io.github.ming.recentsguard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.content.res.Configuration;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class SettingsActivity extends Activity {

    private static final int REQ_SHIZUKU = 1001;

    private LinearLayout hideSelfRow;
    private LinearLayout enhRow;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ThemeUtil.applyBeforeSuper(this);
        super.onCreate(savedInstanceState);
        ThemeUtil.applyAfterSuper(this);
        setContentView(buildUi());
        registerShizukuListeners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        try { refreshSwitches(); } catch (Throwable ignored) {}
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad + statusBarHeight(), pad, pad);
        root.setFitsSystemWindows(true);


        root.addView(sectionLabel("Shizuku"));

        Button reqBtn = new Button(this);
        reqBtn.setText("授权 Shizuku");
        reqBtn.setOnClickListener(v -> {
            if (!ShizukuShell.isBinderAlive()) {
                toast("Shizuku 服务未运行，请先启动 Shizuku");
                return;
            }
            ShizukuShell.requestPermission(REQ_SHIZUKU);
        });
        root.addView(reqBtn);

        root.addView(sectionLabel("界面"));

        hideSelfRow = buildSwitchRow(
                "隐藏本应用的最近任务卡片",
                "切走后卡片消失，不影响进程存活。",
                GuardEngine.hideSelf(this),
                (b, checked) -> {
                    try { onToggleHideSelf(checked); }
                    catch (Throwable t) { toast("操作失败：" + t); }
                });
        root.addView(hideSelfRow);

        enhRow = buildSwitchRow(
                "增强守护",
                "目标应用进程被杀时自动拉起，短暂闪现后切回原页面。",
                GuardEngine.enhancedGuard(this),
                (b, checked) -> {
                    try { onToggleEnhanced(b, checked); }
                    catch (Throwable t) { toast("操作失败：" + t); }
                });
        root.addView(enhRow);

        Button themeBtn = new Button(this);
        themeBtn.setText("切换主题：" + ThemeUtil.currentLabel(this));
        themeBtn.setOnClickListener(v -> showThemeDialog());
        root.addView(themeBtn);

        root.addView(sectionLabel("系统"));

        Button updateBtn = new Button(this);
        updateBtn.setText("检查更新");
        updateBtn.setOnClickListener(v -> UpdateManager.checkAndInstall(this));
        root.addView(updateBtn);

        Button guideBtn = new Button(this);
        guideBtn.setText("使用指南");
        guideBtn.setOnClickListener(v -> showGuide());
        root.addView(guideBtn);

        Button batteryBtn = new Button(this);
        batteryBtn.setText("打开系统电池优化名单");
        batteryBtn.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Throwable t) { toast("此系统未提供该设置入口"); }
        });
        root.addView(batteryBtn);

        return root;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setAlpha(0.6f);
        tv.setPadding(0, dp(12), 0, dp(4));
        return tv;
    }

    private LinearLayout buildSwitchRow(String title, String desc,
                                         boolean initial,
                                         CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        texts.addView(t);
        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(11);
        d.setAlpha(0.65f);
        texts.addView(d);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        CheckBox cb = new CheckBox(this);
        cb.setChecked(initial);
        cb.setOnCheckedChangeListener(listener);
        row.addView(cb);
        row.setTag(cb);
        return row;
    }

    private void refreshSwitches() {
        if (hideSelfRow != null) {
            CheckBox cb = (CheckBox) hideSelfRow.getTag();
            boolean cur = GuardEngine.hideSelf(this);
            cb.setOnCheckedChangeListener(null);
            if (cb.isChecked() != cur) cb.setChecked(cur);
            cb.setOnCheckedChangeListener((b, c) -> {
                try { onToggleHideSelf(c); }
                catch (Throwable t) { toast("操作失败：" + t); }
            });
        }
        if (enhRow != null) {
            CheckBox cb = (CheckBox) enhRow.getTag();
            boolean cur = GuardEngine.enhancedGuard(this);
            cb.setOnCheckedChangeListener(null);
            if (cb.isChecked() != cur) cb.setChecked(cur);
            cb.setOnCheckedChangeListener((b, c) -> {
                try { onToggleEnhanced(b, c); }
                catch (Throwable t) { toast("操作失败：" + t); }
            });
        }
    }

    private void onToggleHideSelf(boolean checked) {
        String err = SelfHider.apply(this, checked);
        if (err != null) { toast("切换失败：" + err); refreshSwitches(); return; }
        GuardEngine.setHideSelf(this, checked);
        toast(checked ? "已开启" : "已关闭");
    }

    private void onToggleEnhanced(CompoundButton b, boolean checked) {
        if (checked) {
            ThemeUtil.dialog(this)
                    .setTitle("谨慎开启")
                    .setCancelable(true)
                    .setMessage("目标应用进程被杀时自动拉起，界面会短暂闪现，然后切回原页面。")
                    .setNegativeButton("取消", (d, w) -> refreshSwitches())
                    .setPositiveButton("确定", (d, w) -> {
                        GuardEngine.setEnhancedGuard(this, true);
                        toast("已开启增强守护");
                    })
                    .setOnDismissListener(d -> refreshSwitches())
                    .show();
        } else {
            GuardEngine.setEnhancedGuard(this, false);
            toast("已关闭增强守护");
        }
    }

    private void showGuide() {
        ThemeUtil.dialog(this)
                .setTitle("后台保护指南")
                .setMessage("为保证持续工作：\n\n1. 省电策略设为无限制\n\n2. 允许后台自启动\n\n3. 最近任务中锁定卡片\n\n4. 将本应用加入电池优化豁免")
                .setPositiveButton("知道了", null).show();
    }

    private void showThemeDialog() {
        final String[] labels = {"跟随系统", "亮色", "暗黑"};
        final int[] values = {0, 1, 2};
        int current = getSharedPreferences("guard", MODE_PRIVATE)
                .getInt(ThemeUtil.PREF_THEME, 0);
        int sel = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == current) sel = i;
        ThemeUtil.dialog(this)
                .setTitle("选择主题")
                .setSingleChoiceItems(labels, sel, (d, which) -> {
                    getSharedPreferences("guard", MODE_PRIVATE)
                            .edit().putInt(ThemeUtil.PREF_THEME, values[which]).apply();
                    ThemeUtil.restartApp(this);
                })
                .setNegativeButton("取消", null).show();
    }

    private void registerShizukuListeners() {
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(this::refreshSwitches);
            rikka.shizuku.Shizuku.addBinderDeadListener(this::refreshSwitches);
            rikka.shizuku.Shizuku.addRequestPermissionResultListener((code, grant) -> {
                if (code == REQ_SHIZUKU) {
                    runOnUiThread(() -> { refreshSwitches();
                        toast(grant == PackageManager.PERMISSION_GRANTED ? "已授权" : "被拒绝"); });
                }
            });
        } catch (Throwable ignored) {}
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) { int h = getResources().getDimensionPixelSize(id); if (h > 0) return h; }
        return dp(24);
    }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
