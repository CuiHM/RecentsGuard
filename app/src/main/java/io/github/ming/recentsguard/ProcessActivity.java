package io.github.ming.recentsguard;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 后台进程总览。
 *
 * 数据来自 shell 身份执行 `dumpsys activity processes -a`，
 * 按 oom 值从低到高排序（数值越小越重要，越不容易被系统回收）。
 */
public class ProcessActivity extends Activity {

    private ListView listView;
    private ProcessAdapter adapter;
    private EditText searchEt;
    private TextView summaryTv;
    private final List<Proc> all = new ArrayList<>();

    static final class Proc {
        int pid;
        int index;        // LRU 序号，越大越靠前
        String adj = "";  // fg / vis / prcp / svc / cch ...
        String name = "";
        String state = "";

        /** adj 前缀转中文档位。adj 可能带 +N 后缀（如 cch+10），需前缀匹配。 */
        String tag() {
            String a = adj == null ? "" : adj;
            if (a.startsWith("sys")) return "系统";
            if (a.startsWith("pers")) return "常驻";
            if (a.startsWith("fg")) return "前台";
            if (a.startsWith("vis")) return "可见";
            if (a.startsWith("prcp")) return "可感知";
            if (a.startsWith("prcl")) return "可感知低";
            if (a.startsWith("psvc")) return "常驻服务";
            if (a.startsWith("prev")) return "上一应用";
            if (a.startsWith("svcb")) return "服务B";
            if (a.startsWith("svc")) return "服务";
            if (a.startsWith("cch")) return "缓存";
            if (a.startsWith("bkup")) return "备份";
            return a.isEmpty() ? "未知" : a;
        }

        /** 数值越小越重要，用于排序。 */
        int rank() {
            String a = adj == null ? "" : adj;
            if (a.startsWith("sys")) return 0;
            if (a.startsWith("pers")) return 1;
            if (a.startsWith("fg")) return 2;
            if (a.startsWith("vis")) return 3;
            if (a.startsWith("prcp")) return 4;
            if (a.startsWith("prcl")) return 5;
            if (a.startsWith("prev")) return 6;
            if (a.startsWith("psvc")) return 7;
            if (a.startsWith("svc")) return 8;
            if (a.startsWith("bkup")) return 9;
            if (a.startsWith("cch")) return 10;
            return 11;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        reload();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad + statusBarHeight(), pad, pad);
        root.setFitsSystemWindows(true);

        TextView title = new TextView(this);
        title.setText("后台进程");
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, 0, 0, dp(6));
        root.addView(title);

        summaryTv = new TextView(this);
        summaryTv.setTextSize(12);
        summaryTv.setAlpha(0.7f);
        summaryTv.setText("正在读取…");
        summaryTv.setPadding(0, 0, 0, dp(8));
        root.addView(summaryTv);

        searchEt = new EditText(this);
        searchEt.setHint("搜索进程名");
        searchEt.setSingleLine(true);
        root.addView(searchEt);
        searchEt.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                adapter.filter = s.toString().toLowerCase();
                adapter.notifyDataSetChanged();
            }
            public void afterTextChanged(android.text.Editable s) {}
        });

        listView = new ListView(this);
        adapter = new ProcessAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button refresh = new Button(this);
        refresh.setText("刷新");
        refresh.setOnClickListener(v -> reload());
        root.addView(refresh);

        return root;
    }

    private void reload() {
        if (!ShellService.isAvailable()) {
            summaryTv.setText("需要 Shizuku 才能读取进程列表");
            toast("请先授权 Shizuku");
            return;
        }
        summaryTv.setText("正在读取…");
        new Thread(() -> {
            ITaskService svc = ShellService.get(8000);
            if (svc == null) {
                runOnUiThread(() -> summaryTv.setText("连接 shell 服务失败"));
                return;
            }
            String raw = null;
            try {
                raw = svc.listProcesses();
            } catch (Throwable ignored) {}
            List<Proc> parsed = parse(raw);
            runOnUiThread(() -> {
                all.clear();
                all.addAll(parsed);
                int total = all.size();
                int fg = 0, cached = 0;
                for (Proc pc : all) {
                    String a = pc.adj == null ? "" : pc.adj;
                    if (a.startsWith("fg") || a.startsWith("vis")) fg++;
                    else if (a.startsWith("cch")) cached++;
                }
                summaryTv.setText("共 " + total + " 个进程 · 前台/可见 " + fg
                        + " · 缓存 " + cached + "（按重要性排序）");
                adapter.notifyDataSetChanged();
                if (total == 0) toast("没解析到进程，可能是 dumpsys 输出格式变化");
            });
        }).start();
    }

    /**
     * 解析 `dumpsys activity lru`。实际格式（努比亚 Android 16 实测）：
     * <pre>
     *   #143: fg     TOP  LCMNFUAT 25564:com.xunmeng.pinduoduo/u0a574 act:activities|recents
     *   #140: prcp   IMPB -------T 7919:com.bytedance.android.doubaoime/u0a498 act:treated
     * </pre>
     * 字段依次为：LRU 序号、adj 档位、procState、标志串、pid:进程名/uid。
     */
    private List<Proc> parse(String raw) {
        List<Proc> list = new ArrayList<>();
        if (raw == null) return list;

        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "^\\s*#(\\d+):\\s+(\\S+)\\s+(\\S+)\\s+(\\S+)\\s+(\\d+):([^/\\s]+)");

        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        for (String line : raw.split("\n")) {
            java.util.regex.Matcher m = p.matcher(line);
            if (!m.find()) continue;
            Proc proc = new Proc();
            try {
                proc.index = Integer.parseInt(m.group(1));
                proc.adj = m.group(2);
                proc.state = m.group(3);
                proc.pid = Integer.parseInt(m.group(5));
                proc.name = m.group(6).trim();
            } catch (Throwable t) {
                continue;
            }
            if (proc.pid <= 0 || proc.name.isEmpty()) continue;
            if (!seen.add(proc.pid)) continue;
            list.add(proc);
        }

        // 重要程度由高到低；同档按 LRU 序号降序
        Collections.sort(list, (a, b) -> {
            int r = Integer.compare(a.rank(), b.rank());
            return r != 0 ? r : Integer.compare(b.index, a.index);
        });
        return list;
    }

    private static Integer parseIntSafe(String s) {
        try {
            return Integer.valueOf(s);
        } catch (Throwable t) {
            return null;
        }
    }

    private final class ProcessAdapter extends BaseAdapter {
        String filter = "";

        private List<Proc> visible() {
            if (filter.isEmpty()) return all;
            List<Proc> r = new ArrayList<>();
            for (Proc p : all) {
                if (p.name.toLowerCase().contains(filter)) r.add(p);
            }
            return r;
        }

        public int getCount() { return visible().size(); }
        public Object getItem(int i) { return visible().get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int pos, View cv, ViewGroup parent) {
            Proc p = visible().get(pos);
            LinearLayout row = new LinearLayout(ProcessActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(7), 0, dp(7));
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout texts = new LinearLayout(ProcessActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);

            TextView t1 = new TextView(ProcessActivity.this);
            t1.setText(p.name);
            t1.setTextSize(14);
            texts.addView(t1);

            TextView t2 = new TextView(ProcessActivity.this);
            t2.setText("pid " + p.pid + " · " + p.tag()
                    + (p.state.isEmpty() ? "" : " · " + p.state)
                    + " · LRU #" + p.index);
            t2.setTextSize(11);
            t2.setAlpha(0.6f);
            texts.addView(t2);

            row.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView score = new TextView(ProcessActivity.this);
            score.setText(p.tag());
            score.setTextSize(12);
            score.setAlpha(0.75f);
            row.addView(score);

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
