package android.app;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import de.robv.android.xposed.XSharedPreferences;
import java.lang.reflect.Method;

/**
 * Standard Xposed API 82 `AndroidAppHelper` compatibility helper.
 */
public final class AndroidAppHelper {
    private AndroidAppHelper() {}

    public static Application currentApplication() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getDeclaredMethod("currentApplication");
            m.setAccessible(true);
            return (Application) m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String currentPackageName() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getDeclaredMethod("currentPackageName");
            m.setAccessible(true);
            String pkg = (String) m.invoke(null);
            return pkg != null ? pkg : "android";
        } catch (Throwable ignored) {
            return "android";
        }
    }

    public static String currentProcessName() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getDeclaredMethod("currentProcessName");
            m.setAccessible(true);
            String proc = (String) m.invoke(null);
            return proc != null ? proc : "android";
        } catch (Throwable ignored) {
            return "android";
        }
    }

    public static ApplicationInfo currentApplicationInfo() {
        Application app = currentApplication();
        return app != null ? app.getApplicationInfo() : null;
    }

    public static Resources currentApplicationResources() {
        Application app = currentApplication();
        return app != null ? app.getResources() : null;
    }

    public static SharedPreferences getSharedPreferencesForPackage(String packageName, String prefFileName, int mode) {
        return new XSharedPreferences(packageName, prefFileName);
    }

    public static SharedPreferences getDefaultSharedPreferencesForPackage(String packageName) {
        return new XSharedPreferences(packageName);
    }

    public static void reloadSharedPreferencesIfNeeded(SharedPreferences pref) {
        if (pref instanceof XSharedPreferences) {
            ((XSharedPreferences) pref).reload();
        }
    }
}
