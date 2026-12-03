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
        // 从「已接管」页返回时同步开关真实状态
        if (hideSelfSwitch != null) {
            boolean saved = GuardEngine.hideSelf(this);
            if (hideSelfSwitch.isChecked() != saved) {
                hideSelfSwitch.setOnCheckedChangeListener(null);
                hideSelfSwitch.setChecked(saved);
                hideSelfSwitch.setOnCheckedChangeListener((b, c) -> onToggleHideSelf(c));
            }
        }
        refreshStatus();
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
        managedBtn.setText("已接管");
        managedBtn.setOnClickListener(v ->
                startActivity(new Intent(this, ManagedActivity.class)));
        btnRow.addView(managedBtn, weight());

        root.addView(btnRow);

        Button procBtn = new Button(this);
        procBtn.setText("后台进程");
        procBtn.setOnClickListener(v ->
                startActivity(new Intent(this, ProcessActivity.class)));
        root.addView(procBtn);

        Button diagBtn = new Button(this);
        diagBtn.setText("诊断扫描");
        diagBtn.setOnClickListener(v -> showDiagnostics());
        root.addView(diagBtn);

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
        startBtn.setText("加入守护名单并开启巡检");
        startBtn.setOnClickListener(v -> {
            int n = 0;
            for (AppEntry e : all) {
                if (e.selected) n++;
            }
            if (n == 0) {
                toast("先勾选要接管的应用");
                return;
            }
            for (AppEntry e : all) {
                if (e.selected) GuardEngine.addTarget(this, e.pkg);
            }
            Intent svc = new Intent(this, GuardService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            toast("已保存 " + n + " 个目标，守护已启动");
            refreshStatus();
        });
        root.addView(startBtn);

        return root;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    /** 诊断：把扫描结果和原始输出摘要显示出来，用于定位“读不到任务”。 */
    private void showDiagnostics() {
        if (!ShizukuShell.isAvailable()) {
            toast("Shizuku 不可用，诊断需要 Shizuku");
            return;
        }
        toast("正在诊断…");
        new Thread(() -> {
            ShizukuShell.Result raw = ShizukuShell.exec("dumpsys activity recents");
            List<TaskScanner.TaskInfo> parsed = TaskScanner.scanAll();
            int lineCount = raw.out == null ? 0 : raw.out.split("\n").length;
            int recentLines = 0;
            if (raw.out != null) {
                for (String l : raw.out.split("\n")) {
                    if (l.trim().startsWith("* Recent #")) recentLines++;
                }
            }
            StringBuilder sb = new StringBuilder();
            sb.append("exec code=").append(raw.code).append("\n");
            sb.append("原始输出 ").append(raw.out == null ? 0 : raw.out.length())
                    .append(" 字符 / ").append(lineCount).append(" 行\n");
            sb.append("其中 * Recent # 行数 = ").append(recentLines).append("\n");
            sb.append("解析出任务数 = ").append(parsed.size()).append("\n\n");
            int shown = 0;
            for (TaskScanner.TaskInfo t : parsed) {
                sb.append("id=").append(t.taskId)
                        .append(" pkg=").append(t.pkg == null || t.pkg.isEmpty() ? "(空)" : t.pkg)
                        .append(" flg=0x").append(Integer.toHexString(t.flags)).append("\n");
                if (++shown >= 12) { sb.append("…\n"); break; }
            }
            if (parsed.isEmpty() && raw.out != null) {
                sb.append("--- 原始输出前 800 字符 ---\n");
                sb.append(raw.out.length() > 800 ? raw.out.substring(0, 800) : raw.out);
            }
            String msg = sb.toString();
            runOnUiThread(() -> new android.app.AlertDialog.Builder(this)
                    .setTitle("诊断结果")
                    .setMessage(msg)
                    .setPositiveButton("关闭", null)
                    .show());
        }).start();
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
                sb.append("\n已接管 ").append(t.size()).append(" 个应用");
            }
            statusTv.setText(sb.toString());
        });
    }

    /** 无 Shizuku 时点「接管」给出的引导。 */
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
            go.setText("接管");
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
