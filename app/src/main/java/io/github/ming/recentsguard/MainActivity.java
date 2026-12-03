package io.github.ming.recentsguard;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 主界面：模式指示 + 应用列表 + 一键接管。
 * 全程纯 Java 构建 UI，不依赖任何资源布局，方便在无 IDE 环境下打包。
 */
public class MainActivity extends Activity {

    private static final int REQ_SHIZUKU = 1001;

    private TextView statusTv;
    private EditText searchEt;
    private ListView listView;
    private AppAdapter adapter;
    private CheckBox hideSelfSwitch;
    private final List<AppEntry> all = new ArrayList<>();

    static final class AppEntry {
        String pkg;
        String label;
        boolean selected;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        registerShizukuListeners();
        loadApps();
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从「已守护」页返回时同步开关真实状态
        if (hideSelfSwitch != null) {
            boolean saved = GuardEngine.hideSelf(this);
            if (hideSelfSwitch.isChecked() != saved) {
                hideSelfSwitch.setOnCheckedChangeListener(null);
                hideSelfSwitch.setChecked(saved);
                hideSelfSwitch.setOnCheckedChangeListener((b, c) -> onToggleHideSelf(c));
            }
        }
        // 从 SP 同步守护勾选状态（跨页删守护后内存要跟上）
        syncSelected();
        refreshStatus();
    }

    /** 轻量同步：从 SP 回拉守护名单到内存勾选，不重跑 loadApps。 */
    private void syncSelected() {
        Set<String> t = GuardEngine.targets(this);
        for (AppEntry e : all) e.selected = t.contains(e.pkg);
        adapter.notifyDataSetChanged();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        // 顶部留出状态栏高度，避免内容顶到状态栏下面
        root.setPadding(pad, pad + statusBarHeight(), pad, 0);
        // 让根布局自动避开状态栏/导航栏（API 35 边到边默认开启时尤其必要）
        root.setFitsSystemWindows(true);

        TextView titleTv = new TextView(this);
        titleTv.setText("卡片隐形");
        titleTv.setTextSize(20);
        titleTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleTv.setPadding(0, 0, 0, dp(10));
        root.addView(titleTv);

        statusTv = new TextView(this);
        statusTv.setTextSize(14);
        statusTv.setPadding(0, 0, 0, dp(8));
        root.addView(statusTv);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button reqBtn = new Button(this);
        reqBtn.setText("授权 Shizuku");
        reqBtn.setOnClickListener(v -> {
            if (!ShizukuShell.isBinderAlive()) {
                toast("Shizuku 服务未运行，请先启动 Shizuku");
                return;
            }
            ShizukuShell.requestPermission(REQ_SHIZUKU);
        });
        btnRow.addView(reqBtn, weight());

        Button refreshBtn = new Button(this);
        refreshBtn.setText("刷新");
        refreshBtn.setOnClickListener(v -> {
            loadApps();
            refreshStatus();
        });
        btnRow.addView(refreshBtn, weight());

        Button managedBtn = new Button(this);
        managedBtn.setText("已守护");
        managedBtn.setOnClickListener(v ->
                startActivity(new Intent(this, ManagedActivity.class)));
        btnRow.addView(managedBtn, weight());

        root.addView(btnRow);

        Button procBtn = new Button(this);
        procBtn.setText("后台进程");
        procBtn.setOnClickListener(v ->
                startActivity(new Intent(this, ProcessActivity.class)));
        root.addView(procBtn);

        // ---- 本应用自我隐藏开关（默认关闭） ----
        LinearLayout selfRow = new LinearLayout(this);
        selfRow.setOrientation(LinearLayout.HORIZONTAL);
        selfRow.setGravity(Gravity.CENTER_VERTICAL);
        selfRow.setPadding(0, dp(8), 0, dp(8));

        LinearLayout selfTexts = new LinearLayout(this);
        selfTexts.setOrientation(LinearLayout.VERTICAL);
        TextView selfTitle = new TextView(this);
        selfTitle.setText("隐藏本应用的最近任务卡片");
        selfTitle.setTextSize(15);
        selfTexts.addView(selfTitle);
        TextView selfDesc = new TextView(this);
        selfDesc.setTextSize(11);
        selfDesc.setAlpha(0.65f);
        selfDesc.setText("仅在切换后生效；不影响进程存活，也不需要 Shizuku");
        selfTexts.addView(selfDesc);
        selfRow.addView(selfTexts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        hideSelfSwitch = new CheckBox(this);
        hideSelfSwitch.setChecked(GuardEngine.hideSelf(this));
        hideSelfSwitch.setOnCheckedChangeListener((b, checked) -> onToggleHideSelf(checked));
        selfRow.addView(hideSelfSwitch);

        root.addView(selfRow);

        // ---- 增强守护开关（默认关闭，开启时弹确认） ----
        LinearLayout enhRow = new LinearLayout(this);
        enhRow.setOrientation(LinearLayout.HORIZONTAL);
        enhRow.setGravity(Gravity.CENTER_VERTICAL);
        enhRow.setPadding(0, dp(4), 0, dp(8));

        LinearLayout enhTexts = new LinearLayout(this);
        enhTexts.setOrientation(LinearLayout.VERTICAL);
        TextView enhTitle = new TextView(this);
        enhTitle.setText("增强守护");
        enhTitle.setTextSize(15);
        enhTexts.addView(enhTitle);
        TextView enhDesc = new TextView(this);
        enhDesc.setTextSize(11);
        enhDesc.setAlpha(0.65f);
        enhDesc.setText("目标应用进程被杀时自动拉起，会短暂闪现然后切回你之前的页面");
        enhTexts.addView(enhDesc);
        enhRow.addView(enhTexts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        CheckBox enhSwitch = new CheckBox(this);
        enhSwitch.setChecked(GuardEngine.enhancedGuard(this));
        enhSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (checked) {
                // 从关→开弹确认，用户点确定才真开
                b.setOnCheckedChangeListener(null);
                b.setChecked(false);  // 先弹回关，等确认再开
                b.setOnCheckedChangeListener((bb, cc) -> onToggleEnhanced(bb, cc));
                new android.app.AlertDialog.Builder(this)
                        .setTitle("谨慎开启")
                        .setMessage("当目标应用进程被杀时自动拉起，界面会短暂闪现，然后程序会尝试切回你之前正在使用的页面。\n\n"
                                + "注意：系统可能在后台静默杀掉它，此时你不会有预期内的闪现。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("确定", (d, w) -> {
                            GuardEngine.setEnhancedGuard(this, true);
                            // UI 已设为关（上面 setChecked(false)），现在手动拉回
                            b.setOnCheckedChangeListener(null);
                            b.setChecked(true);
                            b.setOnCheckedChangeListener((bb, cc) -> onToggleEnhanced(bb, cc));
                            toast("已开启增强守护");
                        })
                        .show();
            } else {
                GuardEngine.setEnhancedGuard(this, false);
                toast("已关闭增强守护");
            }
        });
        enhRow.addView(enhSwitch);

        root.addView(enhRow);

        searchEt = new EditText(this);
        searchEt.setHint("搜索应用");
        searchEt.setSingleLine(true);
        root.addView(searchEt);
        searchEt.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { filter(s.toString()); }
            public void afterTextChanged(android.text.Editable s) {}
        });

        listView = new ListView(this);
        adapter = new AppAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button startBtn = new Button(this);
        startBtn.setText("应用变更并开启巡检");
        startBtn.setOnClickListener(v -> {
            int n = 0;
            Set<String> checked = new java.util.HashSet<>();
            for (AppEntry e : all) {
                if (e.selected) {
                    checked.add(e.pkg);
                    n++;
                }
            }
            // 用当前勾选状态覆盖守护名单
            GuardEngine.setTargets(this, checked);

            Intent svc = new Intent(this, GuardService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }

            // 主动拉起所有勾选项（手动触发，不管增强守护开关）
            final int finalN = n;
            if (!checked.isEmpty()) {
                new Thread(() -> {
                    String[] pkgs = checked.toArray(new String[0]);
                    for (String pkg : pkgs) {
                        GuardEngine.ResurrectResult rr = GuardEngine.resurrect(this, pkg);
                    }
                    runOnUiThread(() -> {
                        toast("守护名单已更新，已拉起 " + finalN + " 个应用");
                        refreshStatus();
                    });
                }).start();
            } else {
                toast("守护名单已清空");
                refreshStatus();
            }
        });
        root.addView(startBtn);

        Button updateBtn = new Button(this);
        updateBtn.setText("检查更新");
        updateBtn.setOnClickListener(v -> UpdateManager.checkAndInstall(this));
        root.addView(updateBtn);

        return root;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }
    /** 本应用自我隐藏开关。 */
    private void onToggleHideSelf(boolean checked) {
        String err = SelfHider.apply(this, checked);
        if (err != null) {
            // 回滚 UI，保持与真实状态一致
            if (hideSelfSwitch != null) {
                hideSelfSwitch.setOnCheckedChangeListener(null);
                hideSelfSwitch.setChecked(!checked);
                hideSelfSwitch.setOnCheckedChangeListener((b, c) -> onToggleHideSelf(c));
            }
            toast("切换失败：" + err);
            return;
        }
        GuardEngine.setHideSelf(this, checked);
        if (checked) {
            toast("已开启。本应用的卡片会在你切走后消失。\n"
                    + "注意：本次任务已经建立，完全生效需重启一次本应用。");
        } else {
            toast("已关闭。卡片恢复显示（同样可能需要重启本应用才完全生效）。");
        }
        refreshStatus();
    }

    /** 防止监听器嵌套递归的占位回调：真正的开关逻辑在上面的 setOnCheckedChangeListener 里。 */
    private void onToggleEnhanced(android.widget.CompoundButton b, boolean c) {
        GuardEngine.setEnhancedGuard(this, c);
    }

    private void registerShizukuListeners() {
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(() -> refreshStatus());
            rikka.shizuku.Shizuku.addBinderDeadListener(this::refreshStatus);
            rikka.shizuku.Shizuku.addRequestPermissionResultListener((code, grant) -> {
                if (code == REQ_SHIZUKU) {
                    runOnUiThread(() -> {
                        refreshStatus();
                        toast(grant == PackageManager.PERMISSION_GRANTED
                                ? "已授权" : "被拒绝");
                    });
                }
            });
        } catch (Throwable ignored) {}
    }

    private void refreshStatus() {
        runOnUiThread(() -> {
            StringBuilder sb = new StringBuilder();
            boolean binder = ShizukuShell.isBinderAlive();
            boolean perm = ShizukuShell.hasPermission();
            if (binder && perm) {
                sb.append("模式：Shizuku（完整功能）\n");
                sb.append("可读回状态、可后台巡检、可隐藏任意应用");
            } else if (binder && !perm) {
                sb.append("模式：待授权\n");
                sb.append("Shizuku 已运行，请点上方按钮授权");
            } else {
                sb.append("模式：兜底（无 Shizuku）\n");
                sb.append("只能隐藏你自己 —— 别人的应用做不到\n");
                sb.append("原因：给别人的任务加 flag 必须借 shell 身份");
            }
            Set<String> t = GuardEngine.targets(this);
            if (!t.isEmpty()) {
                sb.append("\n已守护 ").append(t.size()).append(" 个应用");
            }
            statusTv.setText(sb.toString());
        });
    }

    /** 无 Shizuku 时点「守护」给出的引导。 */
    private void explainNoShizuku() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("需要 Shizuku")
                .setMessage(
                        "隐藏其他应用的卡片，必须借 shell 身份执行启动命令，"
                                + "普通应用没有这个权限。\n\n"
                                + "没有 Shizuku 时，你可以：\n\n"
                                + "1. 使用下方的「隐藏本应用的最近任务卡片」开关"
                                + "——这一项不需要 Shizuku，能隐藏本应用自己。\n\n"
                                + "2. 安装 Shizuku 以获得完整能力。\n"
                                + "   Shizuku 不需要 Root，通过「无线调试」即可启动，"
                                + "重启手机后需重新激活（可在通知栏一键操作）。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void loadApps() {
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            Intent probe = new Intent(Intent.ACTION_MAIN);
            probe.addCategory(Intent.CATEGORY_LAUNCHER);
            List<android.content.pm.ResolveInfo> ris =
                    pm.queryIntentActivities(probe, 0);
            List<AppEntry> tmp = new ArrayList<>();
            Set<String> targets = GuardEngine.targets(this);
            for (android.content.pm.ResolveInfo ri : ris) {
                if (ri.activityInfo == null) continue;
                ApplicationInfo ai = ri.activityInfo.applicationInfo;
                if (ai == null) continue;
                if (ai.packageName.equals(getPackageName())) continue;
                if (!ri.activityInfo.exported) continue;
                AppEntry e = new AppEntry();
                e.pkg = ai.packageName;
                e.label = ai.loadLabel(pm).toString();
                e.selected = targets.contains(e.pkg);
                tmp.add(e);
            }
            // 去重
            List<AppEntry> dedup = new ArrayList<>();
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (AppEntry e : tmp) {
                if (seen.add(e.pkg)) dedup.add(e);
            }
            Collections.sort(dedup, Comparator.comparing(a -> a.label));
            runOnUiThread(() -> {
                all.clear();
                all.addAll(dedup);
                adapter.notifyDataSetChanged();
            });
        }).start();
    }

    private void filter(String q) {
        adapter.filter = q == null ? "" : q.toLowerCase();
        adapter.notifyDataSetChanged();
    }

    private final class AppAdapter extends BaseAdapter {
        String filter = "";

        private List<AppEntry> visible() {
            if (filter.isEmpty()) return all;
            List<AppEntry> r = new ArrayList<>();
            for (AppEntry e : all) {
                if (e.label.toLowerCase().contains(filter)
                        || e.pkg.toLowerCase().contains(filter)) r.add(e);
            }
            return r;
        }

        public int getCount() { return visible().size(); }
        public Object getItem(int i) { return visible().get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            AppEntry e = visible().get(pos);
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(6), 0, dp(6));
            row.setGravity(Gravity.CENTER_VERTICAL);

            CheckBox cb = new CheckBox(MainActivity.this);
            cb.setChecked(e.selected);
            cb.setOnCheckedChangeListener((CompoundButton bv, boolean checked) ->
                    e.selected = checked);
            row.addView(cb);

            LinearLayout texts = new LinearLayout(MainActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView t1 = new TextView(MainActivity.this);
            t1.setText(e.label);
            t1.setTextSize(15);
            TextView t2 = new TextView(MainActivity.this);
            t2.setText(e.pkg);
            t2.setTextSize(11);
            t2.setAlpha(0.6f);
            texts.addView(t1);
            texts.addView(t2);
            row.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button go = new Button(MainActivity.this);
            go.setText("守护");
            go.setOnClickListener(v -> {
                if (!ShizukuShell.isAvailable()) {
                    explainNoShizuku();
                    return;
                }
                LaunchProxy.launch(MainActivity.this, e.pkg,
                        (ok, mode, detail) -> runOnUiThread(() -> {
                            String m = mode == LaunchProxy.Mode.SHIZUKU ? "Shizuku" : "兜底";
                            toast("[" + m + "] " + (ok ? "成功：" : "失败：") + detail);
                        }));
            });
            row.addView(go);
            return row;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /** 状态栏高度（px），拿不到时退回 24dp。 */
    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            int h = getResources().getDimensionPixelSize(id);
            if (h > 0) return h;
        }
        return dp(24);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
