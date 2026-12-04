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
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import android.view.MenuItem;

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

    private TextView statusTv;
    private EditText searchEt;
    private ListView listView;
    private AppAdapter adapter;
    private final List<AppEntry> all = new ArrayList<>();

    static final class AppEntry {
        String pkg;
        String label;
        boolean selected;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ThemeUtil.applyBeforeSuper(this);
        super.onCreate(savedInstanceState);
        ThemeUtil.applyAfterSuper(this);
        setContentView(buildUi());
        registerShizukuListeners();
        loadApps();
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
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

        // 标题行：左标题 + 右设置按钮

        statusTv = new TextView(this);
        statusTv.setTextSize(14);
        statusTv.setPadding(0, dp(10), 0, dp(8));
        root.addView(statusTv);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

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

        return root;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private void registerShizukuListeners() {
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(() -> refreshStatus());
            rikka.shizuku.Shizuku.addBinderDeadListener(this::refreshStatus);
            rikka.shizuku.Shizuku.addRequestPermissionResultListener((code, grant) -> {
                runOnUiThread(() -> {
                    refreshStatus();
                });
            });
        } catch (Throwable ignored) {}
    }

    @Override
    public boolean onCreateOptionsMenu(android.view.Menu menu) {
        // 直接 add menu item
        menu.add(0, 999, 0, "设置").setIcon(android.R.drawable.ic_menu_preferences)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == 999) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void refreshStatus() {
        runOnUiThread(() -> {
            StringBuilder sb = new StringBuilder();
            boolean binder = ShizukuShell.isBinderAlive();
            boolean perm = ShizukuShell.hasPermission();
            boolean enh = GuardEngine.enhancedGuard(this);
            if (binder && perm) {
                sb.append("模式：Shizuku（增强守护").append(enh ? "开" : "关").append("）");
            } else if (binder && !perm) {
                sb.append("模式：待授权（增强守护").append(enh ? "开" : "关").append("）");
            } else {
                sb.append("模式：兜底（增强守护").append(enh ? "开" : "关").append("）");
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
        ThemeUtil.dialog(this)
                .setTitle("需要 Shizuku")
                .setMessage(
                        "隐藏其他应用的卡片，必须借 shell 身份执行启动命令，"
                                + "普通应用没有这个权限。\n\n"
                                + "没有 Shizuku 时，你可以：\n\n"
                                + "1. 进入设置开启「隐藏本应用的最近任务卡片」开关"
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
