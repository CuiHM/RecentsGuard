package io.github.ming.recentsguard;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub Release 自动更新：查询 latest release → 下载 APK 到缓存目录
 * → 用 Shizuku shell 身份 pm install -r → 安装完成后删除 APK。
 *
 * 用 shell 身份安装可以绕过 Android 8+ 的 REQUEST_INSTALL_PACKAGES 限制，
 * 所以不需要 FileProvider。
 *
 * 所有结束状态都弹 AlertDialog：确认（去 GitHub 网页）、取消（关闭）。
 */
final class UpdateManager {

    private static final String REPO_API =
            "https://api.github.com/repos/CuiHM/RecentsGuard/releases/latest";
    private static final String REPO_URL =
            "https://github.com/CuiHM/RecentsGuard/releases";
    private static final String FILENAME = "RecentsGuard.apk";

    private UpdateManager() {}

    /** 检查更新并自动安装。所有 UI 操作在主线程。 */
    static void checkAndInstall(Context ctx) {
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> doCheck(ctx, h)).start();
    }

    private static void doCheck(Context ctx, Handler h) {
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
            URL apiUrl = new URL(REPO_API);
            HttpURLConnection conn = (HttpURLConnection) apiUrl.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            final int code = conn.getResponseCode();
            if (code != 200) {
                String bodyStr = "";
                try { bodyStr = readAll(conn.getErrorStream()); } catch (Throwable ignored) {}
                conn.disconnect();
                final String finalBody = bodyStr.length() > 200 ? bodyStr.substring(0, 200) : bodyStr;
                final String msg = "GitHub API 返回 HTTP " + code + "。\n"
                        + (finalBody.isEmpty() ? "" : finalBody);
                h.post(() -> showResult(ctx, "检查失败", msg, false));
                return;
            }
            String json = readAll(conn.getInputStream());
            conn.disconnect();

            // 2. 找 APK 下载 URL
            String downloadUrl = findApkUrl(json);
            if (downloadUrl == null) {
                h.post(() -> showResult(ctx,
                        "没有 APK",
                        "最新 release 里没找到可下载的 APK 文件。可能是 CI 还没构建完成。",
                        false));
                return;
            }

            h.post(() -> showStatus(ctx, "下载中…"));

            // 3. 下载
            File apk = new File(ctx.getCacheDir(), FILENAME);
            if (apk.exists()) apk.delete();
            download(downloadUrl, apk);
            if (!apk.exists() || apk.length() < 1024) {
                h.post(() -> showResult(ctx,
                        "下载失败",
                        "APK 文件过小或不存在，可能是网络中断。",
                        false));
                return;
            }

            h.post(() -> showStatus(ctx, "下载完成，准备安装…"));

            // 4. pm install -r
            apk.setReadable(true, false);
            String path = apk.getAbsolutePath();
            ShizukuShell.Result r = ShizukuShell.exec("pm install -r " + quote(path), 30000);
            if (r.ok()) {
                apk.delete();
                h.post(() -> showResult(ctx,
                        "安装成功",
                        "新版本已安装，系统会自动重启应用。",
                        true));
            } else {
                String detail = firstLine(r.out);
                h.post(() -> showResult(ctx,
                        "安装失败",
                        "pm install 返回错误。\n\n"
                                + (detail.isEmpty() ? "(无输出)" : detail),
                        false));
            }
        } catch (Throwable t) {
            h.post(() -> showResult(ctx,
                    "更新出错",
                    "可能是网络问题。\n\n" + t.getMessage(),
                    false));
        }
    }

    /** 显示状态 toast（非终态，用户不需要操作）。 */
    private static void showStatus(Context ctx, String s) {
        android.widget.Toast.makeText(ctx, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 终态弹窗：确认（去 GitHub Release 网页）、取消、或者只有取消。 */
    private static void showResult(Context ctx, String title, String message, boolean positive) {
        AlertDialog.Builder b = new AlertDialog.Builder(ctx)
                .setTitle(title)
                .setMessage(message)
                .setCancelable(true);
        if (positive) {
            // 成功场景：只有"知道了"，不用去 GitHub
            b.setPositiveButton("知道了", null);
        } else {
            // 失败/检查不到场景：三按钮——确认(去GitHub)、取消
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

    // ---------- 下载/解析工具 ----------

    private static String findApkUrl(String json) {
        Pattern p = Pattern.compile("\"browser_download_url\"\\s*:\\s*\"([^\"]+\\.apk)\"");
        Matcher m = p.matcher(json);
        String last = null;
        while (m.find()) last = m.group(1);
        return last;
    }

    private static void download(String urlStr, File out) throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(30000);
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", "RecentsGuard-updater/0.1");
        InputStream in = c.getInputStream();
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        fos.close();
        in.close();
        c.disconnect();
    }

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
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }
}
