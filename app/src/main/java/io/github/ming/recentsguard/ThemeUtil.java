package io.github.ming.recentsguard;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;

public final class ThemeUtil {
    public static final String PREF_THEME = "theme/mode";
    public static final int MODE_FOLLOW = 0;
    public static final int MODE_LIGHT  = 1;
    public static final int MODE_DARK   = 2;

    private ThemeUtil() {}

    /** 只在 super.onCreate() 之前调：选对 setTheme。不碰 applyOverrideConfiguration。 */
    public static void applyBeforeSuper(Activity activity) {
        int mode = activity.getSharedPreferences("guard", Activity.MODE_PRIVATE)
                .getInt(PREF_THEME, MODE_FOLLOW);
        int themeRes;
        switch (mode) {
            case MODE_LIGHT:
                themeRes = android.R.style.Theme_DeviceDefault_Light;
                break;
            case MODE_DARK:
                themeRes = android.R.style.Theme_DeviceDefault; // 默认就是 Dark
                break;
            case MODE_FOLLOW:
            default:
                themeRes = android.R.style.Theme_DeviceDefault_DayNight;
                break;
        }
        activity.setTheme(themeRes);
    }

    /** 空方法，调用方统一写法用 */
    public static void applyAfterSuper(Activity activity) {}

    public static boolean isDark(Activity activity) {
        int mode = activity.getSharedPreferences("guard", Activity.MODE_PRIVATE)
                .getInt(PREF_THEME, MODE_FOLLOW);
        if (mode == MODE_LIGHT) return false;
        if (mode == MODE_DARK) return true;
        int uiMode = activity.getResources().getConfiguration().uiMode;
        return (uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    public static android.app.AlertDialog.Builder dialog(Activity activity) {
        int themeRes = isDark(activity)
                ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
        return new android.app.AlertDialog.Builder(activity, themeRes);
    }

    public static String currentLabel(Activity activity) {
        switch (activity.getSharedPreferences("guard", Activity.MODE_PRIVATE)
                .getInt(PREF_THEME, MODE_FOLLOW)) {
            case MODE_LIGHT: return "亮色";
            case MODE_DARK:  return "暗黑";
            default:         return "跟随系统";
        }
    }

    /** 主题变了后，重启整个任务栈让所有 Activity 重跑 onCreate。 */
    public static void restartApp(Activity activity) {
        try {
            Intent i = activity.getPackageManager()
                    .getLaunchIntentForPackage(activity.getPackageName());
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                activity.startActivity(i);
                activity.finish();
            }
        } catch (Throwable t) {
            activity.recreate();
        }
    }
}
