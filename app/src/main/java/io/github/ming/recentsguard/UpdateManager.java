package io.github.ming.recentsguard;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub Release 自动更新：查询 latest release → 下载 APK 到缓存目录
 * → 用 Shizuku shell 身份 pm install -r → 安装完成（系统自己处理重启）。
 *
 * 用 shell 身份安装可以绕过 Android 8+ 的 REQUEST_INSTALL_PACKAGES 限制，
 * 所以不需要 FileProvider。
 */
final class UpdateManager {

    private static final String REPO_API =
            "https://api.github.com/repos/CuiHM/RecentsGuard/releases/latest";
    private static final String FILENAME = "RecentsGuard.apk";

    private UpdateManager() {}

    interface Listener {
        void onStatus(String s);
        void onDone(String s);
    }

    static void checkAndInstall(Context ctx, Listener l) {
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> doCheck(ctx, l, h)).start();
    }

    private static void doCheck(Context ctx, Listener l, android.os.Handler h) {
        try {
            if (!ShizukuShell.isAvailable()) {
                h.post(() -> l.onDone("需要 Shizuku 才能自动安装更新"));
                return;
            }
            String pkgName = ctx.getPackageName();
            h.post(() -> l.onStatus("检查更新中…"));

            // 1. 查询 latest release
            URL apiUrl = new URL(REPO_API);
            HttpURLConnection conn = (HttpURLConnection) apiUrl.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            if (conn.getResponseCode() != 200) {
                final int code = conn.getResponseCode();
                h.post(() -> l.onDone("查询失败：HTTP " + code));
                return;
            }
            String json = readAll(conn.getInputStream());
            conn.disconnect();

            // 2. 从 JSON 里找 .apk 下载 URL
            String downloadUrl = findApkUrl(json);
            if (downloadUrl == null) {
                h.post(() -> l.onDone("最新 release 里没找到 APK"));
                return;
            }

            // 3. 下载到缓存目录
            File apk = new File(ctx.getCacheDir(), FILENAME);
            if (apk.exists()) apk.delete();
            h.post(() -> l.onStatus("下载中…"));
            download(downloadUrl, apk);
            if (!apk.exists() || apk.length() < 1024) {
                h.post(() -> l.onDone("下载失败：文件太小或不存在"));
                return;
            }
            h.post(() -> l.onStatus("下载完成，准备安装…"));

            // 4. 用 Shizuku shell 身份安装（pm install -r）
            //    需要 world-readable 才能让 pm 进程读取
            apk.setReadable(true, false);
            String path = apk.getAbsolutePath();
            ShizukuShell.Result r = ShizukuShell.exec("pm install -r " + quote(path), 30000);
            if (r.ok()) {
                // 安装完成，删 APK（pm install 完成后文件不再需要）
                apk.delete();
                h.post(() -> l.onDone("安装成功！系统会自动重启应用"));
            } else {
                h.post(() -> l.onDone("安装失败：" + firstLine(r.out)));
            }
        } catch (Throwable t) {
            h.post(() -> l.onDone("更新出错：" + t.getMessage()));
        }
    }

    private static String findApkUrl(String json) {
        // GitHub Release JSON 的 assets 数组里，每个元素有 browser_download_url
        // 找最后一个以 .apk 结尾的（通常是最新构建）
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
        // 简单处理空格等特殊字符，用单引号包
        if (path.contains("'")) {
            // 单引号在 shell 里转义麻烦，用双引号兜底
            return "\"" + path.replace("\"", "\\\"") + "\"";
        }
        return "'" + path + "'";
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String t = i < 0 ? s : s.substring(0, i);
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }
}
