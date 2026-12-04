package io.github.ming.recentsguard;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub Release 自动更新：
 * - 拉 latest release → 解析 tag_name 里的版本号（vX.Y.Z 格式）
 * - 比当前 versionCode → 已是最新就弹窗，不下载
 * - 有更新 → 下载 APK 到缓存目录（带进度 ProgressDialog）→ Shizuku shell pm install -r 2>&1（合并 stderr）
 *         → 安装成功删 APK → 失败弹窗显示完整 stderr
 *
 * 所有终态弹 AlertDialog（成功=单按钮；失败/无更新=双按钮「去 GitHub」+「关闭」）。
 */
final class UpdateManager {

    private static final String REPO_API =
            "https://api.github.com/repos/CuiHM/RecentsGuard/releases/latest";
    private static final String REPO_URL =
            "https://github.com/CuiHM/RecentsGuard/releases";
    private static final String FILENAME = "RecentsGuard.apk";

    private static final java.util.concurrent.atomic.AtomicBoolean RUNNING = new java.util.concurrent.atomic.AtomicBoolean();

    private UpdateManager() {}

    /** 检查更新并自动安装。所有 UI 操作在主线程。 */
    static void checkAndInstall(Context ctx) {
        if (!RUNNING.compareAndSet(false, true)) {
            showStatus(ctx, "更新正在进行中");
            return;
        }
        final Handler h = new Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            try { doCheck(ctx, h); } finally { RUNNING.set(false); }
        }).start();
    }

    private static void doCheck(Context ctx, Handler h) {
        File apk = new File(ctx.getCacheDir(), FILENAME);
        try {
            if (!ShizukuShell.isAvailable()) {
                h.post(() -> showResult(ctx,
                        "需要 Shizuku",
                        "自动更新依赖 Shizuku shell 身份（pm install -r）。\n\n"
                                + "你也可以去 GitHub Release 页面手动下载 APK 安装。",
                        false));
                return;
            }

            h.post(() -> showStatus(ctx, "检查更新中…"));

            // 1. 查询 latest release
            String json;
            try {
                json = httpGet(REPO_API);
            } catch (HttpFail e) {
                String errMsg = e.status + (e.body.isEmpty() ? "" : "\n" + firstLine(e.body));
                h.post(() -> showResult(ctx, "检查失败",
                        "GitHub API 返回 HTTP " + errMsg + "。", false));
                return;
            }

            // 2. 比版本：直接比 versionName（major.minor.patch 数值），不碰 Android versionCode
            String remoteTag = extractString(json, "tag_name");
            String remoteName = stripTagPrefix(remoteTag);
            if (remoteName.isEmpty()) {
                h.post(() -> showResult(ctx, "无法解析版本",
                        "latest release 的 tag_name 为空", false));
                return;
            }
            String localName;
            try {
                localName = ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), 0).versionName;
            } catch (Throwable t) {
                localName = "";
            }

            int cmp = compareVersions(remoteName, localName);
            if (cmp <= 0) {
                final String finalLocal = localName;
                final String finalRemote = remoteTag;
                h.post(() -> showResult(ctx, "已是最新",
                        "当前版本：v" + finalLocal + "\n最新版本：" + finalRemote,
                        true));
                return;
            }

            // 3. 找 APK 下载 URL
            String downloadUrl = findApkUrl(json);
            if (downloadUrl == null) {
                h.post(() -> showResult(ctx,
                        "没有 APK",
                        "最新 release（" + remoteTag + "）里没找到可下载的 APK。CI 可能还没构建完。",
                        false));
                return;
            }

            // 4. 下载（带 ProgressDialog）
            if (apk.exists()) apk.delete();
            downloadWithProgress(ctx, h, downloadUrl, apk);

            if (!apk.exists() || apk.length() < 1024) {
                h.post(() -> showResult(ctx, "下载失败",
                        "APK 文件过小或不存在，可能是网络中断。", false));
                return;
            }

            h.post(() -> showStatus(ctx, "下载完成，准备安装…"));

            // Stream bytes as the application; shell never opens our private cache path.
            ShizukuShell.Result r = installFromStream(apk);
            if (r.ok() && r.out.trim().equals("Success")) {
                apk.delete();
                h.post(() -> showResult(ctx,
                        "安装成功",
                        "新版本已安装，如应用退出请手动重新打开。",
                        true));
            } else {
                String detail = firstLine(r.out);
                String codeStr = "（exit " + r.code + "）";
                h.post(() -> showResult(ctx, "安装失败",
                        "pm install 返回错误" + codeStr + "。\n\n"
                                + (detail.isEmpty() ? "(无输出)" : detail),
                        false));
            }
        } catch (Throwable t) {
            h.post(() -> showResult(ctx, "更新出错",
                    "下载或安装失败。\n\n" + t.getMessage(), false));
        } finally {
            apk.delete();
        }
    }

    private static ShizukuShell.Result installFromStream(File apk) throws Exception {
        Process process = (Process) ShizukuShell.newProcessMethod().invoke(null,
                new String[]{"sh", "-c", "pm install -r -S " + apk.length() + " 2>&1"}, null, null);
        if (process == null) throw new java.io.IOException("无法启动安装进程");
        java.util.concurrent.ScheduledExecutorService timer =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        timer.schedule(() -> process.destroy(), 120, java.util.concurrent.TimeUnit.SECONDS);
        try {
            // Read output concurrently so installer errors cannot block the input writer.
            java.util.concurrent.FutureTask<String> output = new java.util.concurrent.FutureTask<>(
                    () -> readAll(process.getInputStream()));
            Thread reader = new Thread(output, "Update-install-output");
            reader.setDaemon(true);
            reader.start();
            try (InputStream input = new java.io.FileInputStream(apk);
                 java.io.OutputStream sink = process.getOutputStream()) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) sink.write(buffer, 0, count);
            }
            int code = process.waitFor();
            return new ShizukuShell.Result(code, output.get(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            timer.shutdownNow();
            process.destroy();
        }
    }

    // ---------- 带进度下载 ----------

    private static void downloadWithProgress(Context ctx, Handler h, String urlStr, File out) throws Exception {
        ProgressInfo info = new ProgressInfo();
        final ProgressDialog[] dialogHolder = new ProgressDialog[1];
        final long startTime = System.currentTimeMillis();

        // 在主线程创建 ProgressDialog
        h.post(() -> {
            if (ctx instanceof Activity) {
                Activity act = (Activity) ctx;
                if (act.isFinishing() || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) return;
                ProgressDialog pd = new ProgressDialog(act);
                pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
                pd.setCancelable(false);
                pd.setTitle("下载更新");
                pd.setMessage("连接中…");
                pd.setIndeterminate(false);
                pd.show();
                dialogHolder[0] = pd;
            }
        });

        URL url = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(30000);
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", "RecentsGuard-updater/0.2");
        try {
        int totalLen = c.getContentLength();
        info.total = totalLen;

        try (InputStream in = c.getInputStream();
             FileOutputStream fos = new FileOutputStream(out)) {
        byte[] buf = new byte[8192];
        int n;
        final long[] lastUpdate = {0};

        while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n);
            info.current += n;
            long now = System.currentTimeMillis();
            // 每 200ms 更新一次
            if (now - lastUpdate[0] >= 200) {
                lastUpdate[0] = now;
                final long elapsed = now - startTime;
                final ProgressInfo snap = info.snapshot(elapsed);
                h.post(() -> updateDialog(dialogHolder[0], snap));
            }
        }
        }
        if (totalLen >= 0 && info.current != totalLen) throw new java.io.IOException("下载不完整");
        } finally {
        c.disconnect();

        // dismiss
        h.post(() -> {
            if (dialogHolder[0] != null) {
                try { dialogHolder[0].dismiss(); } catch (Throwable ignored) {}
            }
        });
        }
    }

    private static void updateDialog(ProgressDialog pd, ProgressInfo snap) {
        if (pd == null) return;
        if (snap.total > 0) {
            // ProgressDialog.setMax/setProgress 只接受 int，apk 通常远小于 2GB 所以安全
            int max = snap.total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) snap.total;
            int prog = snap.current > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) snap.current;
            pd.setMax(max);
            pd.setProgress(prog);
            String pct = String.format("%.1f%%", 100.0 * snap.current / snap.total);
            String size = formatSize(snap.current) + " / " + formatSize(snap.total);
            String speed = formatSpeed(snap.bytesPerMs);
            pd.setMessage(pct + "  " + size + "  " + speed);
        } else {
            pd.setIndeterminate(true);
            pd.setMessage(formatSize(snap.current) + "  " + formatSpeed(snap.bytesPerMs));
        }
    }

    /** 内部进度快照，保证 UI 线程读到一致值。 */
    private static final class ProgressInfo {
        long current = 0;
        long total = 0;

        ProgressInfo snapshot(long elapsedMs) {
            ProgressInfo s = new ProgressInfo();
            s.current = current;
            s.total = total;
            s.bytesPerMs = elapsedMs > 0 ? (double) current / elapsedMs : 0.0;
            return s;
        }
        double bytesPerMs = 0.0;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static String formatSpeed(double bytesPerMs) {
        double bytesPerSec = bytesPerMs * 1000.0;
        if (bytesPerSec < 1024 * 1024) return String.format("%.0f KB/s", bytesPerSec / 1024.0);
        return String.format("%.2f MB/s", bytesPerSec / (1024.0 * 1024.0));
    }

    // ---------- HTTP ----------

    private static class HttpFail extends Exception {
        final int status;
        final String body;
        HttpFail(int s, String b) { super(); this.status = s; this.body = b; }
    }

    private static String httpGet(String urlStr) throws HttpFail, Exception {
        URL url = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setRequestMethod("GET");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        int code = c.getResponseCode();
        if (code != 200) {
            String body = "";
            try { body = readAll(c.getErrorStream()); } catch (Throwable ignored) {}
            c.disconnect();
            throw new HttpFail(code, body.length() > 200 ? body.substring(0, 200) : body);
        }
        String json = readAll(c.getInputStream());
        c.disconnect();
        return json;
    }

    // ---------- 版本解析 ----------

    /** 去掉 v 前缀，"v0.2.0" → "0.2.0"。 */
    private static String stripTagPrefix(String tag) {
        if (tag == null) return "";
        return tag.trim().startsWith("v") ? tag.trim().substring(1) : tag.trim();
    }

    /**
     * 按 major.minor.patch 数值比较两个版本字符串。
     * 返回负数=a<b, 正数=a>b, 0=相等。格式不对当 0 处理。
     */
    private static int compareVersions(String a, String b) {
        int[] pa = parseVersionParts(a);
        int[] pb = parseVersionParts(b);
        for (int i = 0; i < 3; i++) {
            if (pa[i] != pb[i]) return pa[i] - pb[i];
        }
        return 0;
    }

    private static int[] parseVersionParts(String v) {
        try {
            String[] s = v.trim().split("\\.");
            int[] out = new int[3];
            for (int i = 0; i < 3 && i < s.length; i++) {
                String num = s[i].replaceAll("\\D", "");
                out[i] = num.isEmpty() ? 0 : Integer.parseInt(num);
            }
            return out;
        } catch (Throwable t) { return new int[]{0, 0, 0}; }
    }

    /** 从 JSON 里提取一个顶层字符串字段，没有返回空串。 */
    private static String extractString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    // ---------- 下载 ----------

    private static String findApkUrl(String json) {
        Pattern p = Pattern.compile("\"browser_download_url\"\\s*:\\s*\"([^\"]+\\.apk)\"");
        Matcher m = p.matcher(json);
        String last = null;
        while (m.find()) last = m.group(1);
        return last;
    }

    // ---------- UI ----------

    private static void showStatus(Context ctx, String s) {
        android.widget.Toast.makeText(ctx, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 终态弹窗：成功=单按钮「知道了」；失败/无更新=双按钮「去 GitHub」+「关闭」。ctx 不一定是 Activity，保持原始 AlertDialog.Builder。 */
    private static void showResult(Context ctx, String title, String message, boolean success) {
        if (!(ctx instanceof Activity) || ((Activity) ctx).isFinishing()
                || ((Activity) ctx).isDestroyed()) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx)
                .setTitle(title)
                .setMessage(message)
                .setCancelable(true);
        if (success) {
            b.setPositiveButton("知道了", null);
        } else {
            b.setPositiveButton("去 GitHub", (d, w) -> openReleasePage(ctx));
            b.setNegativeButton("关闭", null);
        }
        b.show();
    }

    private static void openReleasePage(Context ctx) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    // ---------- 工具 ----------

    private static String readAll(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
        in.close();
        return sb.toString();
    }

    private static String quote(String path) {
        if (path.contains("'")) return "\"" + path.replace("\"", "\\\"") + "\"";
        return "'" + path + "'";
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String t = i < 0 ? s : s.substring(0, i);
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }
}
