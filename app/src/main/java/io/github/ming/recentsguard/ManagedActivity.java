package io.github.ming.recentsguard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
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
 * 已守护列表：展示守护名单里的应用，状态为四象限（进程存活/死亡 × 有/无卡片）。
 * 每行提供「复活」和「后台保护」两个按钮，以及勾选后批量「取消守护」。
 */
public class ManagedActivity extends Activity {

    private ListView listView;
    private ManagedAdapter adapter;
    private TextView emptyTv;
    private final List<Item> items = new ArrayList<>();

    static final class Item {
        String pkg;
        String label;
        boolean checked;
        boolean processAlive;   // pidof 进程是否活着
        boolean hasTask;        // dumpsys activities 里是否有该包的 task
        boolean excluded;       // task 的 EXCLUDE flag 是否设置
        boolean shizukuAvail;   // 本次 reload 时 Shizuku 是否可用
        String flags = "";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad + statusBarHeight(), pad, pad);
        root.setFitsSystemWindows(true);

        TextView title = new TextView(this);
        title.setText("已守护");
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, 0, 0, dp(8));
        root.addView(title);

        emptyTv = new TextView(this);
        emptyTv.setText("还没有守护任何应用。\n回到首页勾选应用，点「应用变更并开启巡检」。");
        emptyTv.setTextSize(14);
        emptyTv.setPadding(0, dp(24), 0, dp(24));
        emptyTv.setVisibility(View.GONE);
        root.addView(emptyTv);

        listView = new ListView(this);
        adapter = new ManagedAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        Button refresh = new Button(this);
        refresh.setText("刷新状态");
        refresh.setOnClickListener(v -> reload());
        row.addView(refresh, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));


        Button remove = new Button(this);
        remove.setText("取消守护勾选项");
        remove.setOnClickListener(v -> confirmRemove());
        row.addView(remove, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(row);
        return root;
    }

    private void confirmRemove() {
        final List<String> toRemove = new ArrayList<>();
        for (Item it : items) {
            if (it.checked) toRemove.add(it.pkg);
        }
        if (toRemove.isEmpty()) {
            toast("先勾选要取消的应用");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("取消守护")
                .setMessage("将从守护名单移除 " + toRemove.size() + " 个应用。\n\n"
                        + "这只停止后续巡检，不会删除任何任务，也不会杀进程。\n"
                        + "已经带有隐藏属性的任务会保持现状，直到它自己结束。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认移除", (d, w) -> {
                    for (String p : toRemove) {
                        GuardEngine.removeTarget(this, p);
                    }
                    toast("已移除 " + toRemove.size() + " 个");
                    reload();
                })
                .show();
    }

    private void reload() {
        Set<String> targets = GuardEngine.targets(this);
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            List<Item> tmp = new ArrayList<>();
            boolean shizuku = ShizukuShell.isAvailable();
            List<TaskScanner.TaskInfo> tasks = shizuku
                    ? TaskScanner.scanAll() : new ArrayList<>();
            for (String pkg : targets) {
                Item it = new Item();
                it.pkg = pkg;
                it.shizukuAvail = shizuku;
                try {
                    android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    it.label = ai.loadLabel(pm).toString();
                } catch (Throwable t) {
                    it.label = pkg;
                }
                TaskScanner.TaskInfo ti = TaskScanner.find(tasks, pkg);
                it.hasTask = ti != null;
                it.excluded = ti != null && ti.excluded();
                if (ti != null) it.flags = Integer.toHexString(ti.flags);
                // 进程存活（需要 pidof，必须有 Shizuku）
                it.processAlive = shizuku && TaskScanner.isProcessAlive(pkg);
                tmp.add(it);
            }
            Collections.sort(tmp, Comparator.comparing(a -> a.label));
            runOnUiThread(() -> {
                items.clear();
                items.addAll(tmp);
                boolean empty = items.isEmpty();
                emptyTv.setVisibility(empty ? View.VISIBLE : View.GONE);
                listView.setVisibility(empty ? View.GONE : View.VISIBLE);
                adapter.notifyDataSetChanged();
            });
        }).start();
    }

    /** 根据四象限返回状态描述。 */
    private static String stateText(Item it) {
        if (!it.shizukuAvail) {
            // 无 Shizuku 只能看 task
            if (it.hasTask && it.excluded) return "无 Shizuku · 有卡片已隐藏";
            if (it.hasTask) return "无 Shizuku · 有卡片未隐藏";
            return "无 Shizuku · 无卡片";
        }
        // 有 Shizuku：四象限
        boolean alive = it.processAlive;
        boolean has = it.hasTask;
        if (alive && has) return it.excluded
                ? "进程存活 · 有卡片（已隐藏）"
                : "进程存活 · 有卡片（未隐藏）";
        if (alive && !has) return "进程存活 · 无卡片";
        if (!alive && has) return "进程死亡 · 有卡片（残留）";
        return "进程死亡 · 无卡片";
    }

    private final class ManagedAdapter extends BaseAdapter {
        public int getCount() { return items.size(); }
        public Object getItem(int i) { return items.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            Item it = items.get(pos);
            LinearLayout row = new LinearLayout(ManagedActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(8), 0, dp(8));
            row.setGravity(Gravity.CENTER_VERTICAL);

            CheckBox cb = new CheckBox(ManagedActivity.this);
            cb.setChecked(it.checked);
            cb.setOnCheckedChangeListener((b, c) -> it.checked = c);
            row.addView(cb);

            LinearLayout texts = new LinearLayout(ManagedActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);

            TextView t1 = new TextView(ManagedActivity.this);
            t1.setText(it.label);
            t1.setTextSize(15);
            texts.addView(t1);

            TextView t2 = new TextView(ManagedActivity.this);
            t2.setText(it.pkg);
            t2.setTextSize(11);
            t2.setAlpha(0.6f);
            texts.addView(t2);

            TextView t3 = new TextView(ManagedActivity.this);
            t3.setText(stateText(it));
            t3.setTextSize(12);
            t3.setPadding(0, dp(2), 0, 0);
            t3.setAlpha(0.85f);
            texts.addView(t3);

            row.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // 按钮行：复活 | 后台保护
            LinearLayout btnCol = new LinearLayout(ManagedActivity.this);
            btnCol.setOrientation(LinearLayout.VERTICAL);

            Button resurrect = new Button(ManagedActivity.this);
            resurrect.setText("复活");
            resurrect.setOnClickListener(v -> {
                if (!ShizukuShell.isAvailable()) {
                    toast("需要 Shizuku 才能复活应用");
                    return;
                }
                new Thread(() -> {
                    GuardEngine.ResurrectResult rr = GuardEngine.resurrect(
                            ManagedActivity.this, it.pkg);
                    new Handler(Looper.getMainLooper()).post(() -> {
                        String detail = rr.detail;
                        detail += rr.returnedToPrev ? "（已切回原页面）" : "（已回桌面）";
                        toast((rr.success ? "✓ " : "✗ ") + detail);
                        reload();
                    });
                }).start();
            });
            btnCol.addView(resurrect);

            Button protect = new Button(ManagedActivity.this);
            protect.setText("后台保护");
            protect.setOnClickListener(v -> BackgroundProtection.show(ManagedActivity.this, it.pkg));
            btnCol.addView(protect);

            row.addView(btnCol);
            return row;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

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
