package org.lsposed.ng.core;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Exact 1:1 port of official LSPosed v2.2.2's `PrebuiltMethodsDeopter` (`Ln0` + `Lj2`).
 *
 * On Android 14/15/16/17, ART AOT-inlines hot framework methods inside `boot-framework.oat`
 * (most critically `Application.attach(Context)` inside `Instrumentation.newApplication`,
 * `Instrumentation.newApplication` inside `LoadedApk.makeApplicationInner`,
 * `ContextImpl.getSharedPreferencesPath` inside `ContextImpl.getSharedPreferences`,
 * and `Resources` constructors/factories).
 *
 * Without deoptimizing these prebuilt callers BEFORE `handleBindApplication` runs
 * `makeApplicationInner` / `newApplication`, LSPlant hooks installed by modules on
 * `Application.attach(Context)`, `Application.onCreate()`, `ContextWrapper.attachBaseContext`,
 * `SharedPreferences`, and `Resources` are bypassed by inlined boot-image code!
 */
public final class PrebuiltMethodsDeopter {
    private static final AtomicBoolean sDeopted = new AtomicBoolean(false);

    // Exact official LSPosed boot-image deoptimization targets (+ high-value lifecycle callers)
    private static final String[][] BOOT_METHODS = {
        {"android.app.LoadedApk", "makeApplication"},
        {"android.app.LoadedApk", "makeApplicationInner"},
        {"android.app.LoadedApk", "getResources"},
        {"android.app.Instrumentation", "newApplication"},
        {"android.app.Instrumentation", "callApplicationOnCreate"},
        {"android.app.Instrumentation", "callActivityOnCreate"},
        {"android.app.Activity", "performCreate"},
        {"android.app.ActivityThread", "performLaunchActivity"},
        {"android.app.ContextImpl", "getSharedPreferencesPath"},
        {"android.app.ContextImpl", "getSharedPreferences"},
        {"android.app.ContextImpl", "setResources"},
        {"android.app.ContextImpl", "createAppContext"},
        {"android.content.res.Resources", "getSystem"},
        {"android.app.ApplicationPackageManager", "getResourcesForApplication"},
        {"android.content.res.MiuiResources", "init"},
        {"android.content.res.MiuiResources", "updateMiuiImpl"},
        {"android.content.res.MiuiResources", "setImpl"},
        {"android.content.res.MiuiResources", "loadOverlayValue"},
        {"android.content.res.MiuiResources", "getThemeString"},
        {"android.content.res.MiuiResources", "<init>"},
        {"android.miui.ResourcesManager", "initMiuiResource"},
    };

    private PrebuiltMethodsDeopter() {}

    public static void deoptBootMethods() {
        if (!sDeopted.compareAndSet(false, true)) return;
        int okCount = 0;
        for (String[] entry : BOOT_METHODS) {
            okCount += deoptByName(entry[0], entry[1]);
        }
        IpcBridge.sendLog(4, "LSPosed-NG", "PrebuiltMethodsDeopter: deoptimized " + okCount + " boot methods");
    }

    private static int deoptByName(String className, String methodName) {
        Class<?> cls;
        try {
            cls = Class.forName(className, false, Object.class.getClassLoader());
        } catch (Throwable ignored) {
            return 0;
        }
        int count = 0;
        if ("<init>".equals(methodName)) {
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                if (tryDeopt(c)) count++;
            }
        } else {
            for (Method m : cls.getDeclaredMethods()) {
                if (methodName.equals(m.getName()) && tryDeopt(m)) {
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean tryDeopt(Executable exec) {
        int mods = exec.getModifiers();
        if (Modifier.isAbstract(mods) || Modifier.isNative(mods)) {
            return false;
        }
        try {
            return HookBridge.deoptimizeMethod(exec);
        } catch (Throwable ignored) {
            return false;
        }
    }
}
