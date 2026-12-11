package org.lsposed.ng.core;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.os.IBinder;
import android.util.Log;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Client-side Parasitic Manager injector running inside `com.android.shell`.
 *
 * When `com.android.shell` is launched with `CATEGORY_LAUNCH_MANAGER` / `EXTRA_PARASITIC`:
 *   1. Fetches `(managerApkPath, ILSPManagerService binder)` from `BridgeHub` in `system_server`
 *   2. Injects `manager.apk` into `LoadedApk` (`PathClassLoader` + `AssetManager` + `Resources`)
 *   3. Delivers `ILSPManagerService` binder to `org.lsposed.manager.Constants.setBinder(binder)`
 *   4. Initializes `org.lsposed.manager.App` and redirects `ActivityClientRecord` to
 *      `org.lsposed.manager.ui.activity.MainActivity`!
 *
 * When `com.android.shell` is launched normally, does NOTHING (zero interference).
 */
public final class ParasiticClientHooker {
    private static final String MANAGER_APP_CLASS = "org.lsposed.manager.App";
    private static final String MANAGER_CONSTANTS_CLASS = "org.lsposed.manager.Constants";
    private static final String MANAGER_MAIN_ACTIVITY = "org.lsposed.manager.ui.activity.MainActivity";
    // Dynamically resolved from framework (fallbacks match AOSP API 24-36)
    private static final int PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE = resolveStaticInt(
            ApplicationInfo.class, "PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE", 1 << 5);
    private static final int CONTEXT_DEVICE_PROTECTED_STORAGE = resolveStaticInt(
            Context.class, "CONTEXT_DEVICE_PROTECTED_STORAGE", 0x00000008);

    private static volatile boolean sArmed = false;
    private static volatile boolean sInjected = false;
    private static volatile ClassLoader sManagerClassLoader = null;
    private static volatile String sManagerApkPath = null;

    public static void arm() {
        if (sArmed) return;
        sArmed = true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            for (Method m : atCls.getDeclaredMethods()) {
                if ("performLaunchActivity".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:parasitic-launch", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object[] args = chain.getArgsArray();
                                if (args.length >= 1 && args[0] != null) {
                                    maybeInjectParasiticRecord(chain.getThisObject(), args[0]);
                                }
                                return chain.proceed();
                            });
                    break;
                }
            }
            // Also hook Instrumentation.newActivity as safety net for classloader resolution
            for (Method m : Instrumentation.class.getDeclaredMethods()) {
                if ("newActivity".equals(m.getName()) && m.getParameterCount() == 3
                        && m.getParameterTypes()[0] == ClassLoader.class) {
                    HookBridge.registerHook(m, "lspd-ng:parasitic-newact", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object[] args = chain.getArgsArray();
                                String clsName = args.length >= 2 && args[1] instanceof String ? (String) args[1] : null;
                                Intent intent = args.length >= 3 && args[2] instanceof Intent ? (Intent) args[2] : null;
                                ClassLoader mgrCl = sManagerClassLoader;
                                if (mgrCl != null && (MANAGER_MAIN_ACTIVITY.equals(clsName) || isParasiticIntent(intent))) {
                                    Class<?> actCls = mgrCl.loadClass(MANAGER_MAIN_ACTIVITY);
                                    return (Activity) actCls.getDeclaredConstructor().newInstance();
                                }
                                return chain.proceed();
                            });
                    break;
                }
            }
            // Hook ContextImpl.isDeviceProtectedStorage so when parasitic manager is active inside
            // com.android.shell, ALL contexts (Activity, Application, WebView, createPackageContext)
            // cleanly use credential-protected storage (/data/user/0/com.android.shell) and WebView
            // in Repository detail pages never throws "WebView cannot be used with device protected storage"!
            try {
                Class<?> ctxImplCls = Class.forName("android.app.ContextImpl");
                Method isDeMethod = ctxImplCls.getDeclaredMethod("isDeviceProtectedStorage");
                HookBridge.registerHook(isDeMethod, "lspd-ng:parasitic-ctx-de", Integer.MAX_VALUE,
                        HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                            if (sInjected) {
                                Object ctx = chain.getThisObject();
                                if (ctx instanceof Context) {
                                    clearContextDeviceProtectedFlag((Context) ctx);
                                }
                                return Boolean.FALSE;
                            }
                            return chain.proceed();
                        });
                for (Method m : ctxImplCls.getDeclaredMethods()) {
                    if ("createActivityContext".equals(m.getName()) || "createAppContext".equals(m.getName())) {
                        HookBridge.registerHook(m, "lspd-ng:parasitic-ctx-create", Integer.MAX_VALUE,
                                HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                    Object res = chain.proceed();
                                    if (sInjected && res instanceof Context) {
                                        clearContextDeviceProtectedFlag((Context) res);
                                    }
                                    return res;
                                });
                    }
                }
            } catch (Throwable t) {
                IpcBridge.sendLog(5, "LSPosed-NG", "Parasitic ContextImpl.isDeviceProtectedStorage hook skipped: " + t);
            }
            // Also hook Activity.attach to clear DE flag on Activity's base ContextImpl before onCreate
            try {
                for (Method m : Activity.class.getDeclaredMethods()) {
                    if ("attach".equals(m.getName()) && m.getParameterCount() >= 1
                            && m.getParameterTypes()[0] == Context.class) {
                        HookBridge.registerHook(m, "lspd-ng:parasitic-act-attach", Integer.MAX_VALUE,
                                HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                    if (sInjected) {
                                        Object[] args = chain.getArgsArray();
                                        if (args.length >= 1 && args[0] instanceof Context) {
                                            clearContextDeviceProtectedFlag((Context) args[0]);
                                        }
                                    }
                                    return chain.proceed();
                                });
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "ParasiticClientHooker arm error: " + t);
        }
    }

    private static boolean isParasiticIntent(Intent intent) {
        if (intent == null) return false;
        try {
            if (intent.hasCategory(ParasiticManagerHost.CATEGORY_LAUNCH_MANAGER)) return true;
            if (intent.getBooleanExtra(ParasiticManagerHost.EXTRA_PARASITIC, false)) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void maybeInjectParasiticRecord(Object activityThread, Object record) {
        try {
            Class<?> recCls = record.getClass();
            Field intentField = recCls.getDeclaredField("intent");
            intentField.setAccessible(true);
            Intent intent = (Intent) intentField.get(record);
            if (!isParasiticIntent(intent)) return;

            Field pkgInfoField = recCls.getDeclaredField("packageInfo");
            pkgInfoField.setAccessible(true);
            Object loadedApk = pkgInfoField.get(record);
            if (loadedApk == null) {
                loadedApk = resolveHostLoadedApk(activityThread);
            }

            Field actInfoField = recCls.getDeclaredField("activityInfo");
            actInfoField.setAccessible(true);
            ActivityInfo ai = (ActivityInfo) actInfoField.get(record);

            if (!ensureManagerInjected(activityThread, loadedApk)) {
                return;
            }

            // Rewrite ActivityClientRecord to launch official MainActivity
            if (ai != null) {
                ai.name = MANAGER_MAIN_ACTIVITY;
                ai.targetActivity = null;
                ai.theme = 0; // let MainActivity's Compose theme / onApplyThemeResource apply cleanly
                ai.configChanges = 0xFFFFFFFF;
                ai.flags |= ActivityInfo.FLAG_HARDWARE_ACCELERATED;
                ai.directBootAware = false;
                if (ai.applicationInfo != null && sManagerApkPath != null) {
                    ai.applicationInfo.sourceDir = sManagerApkPath;
                    ai.applicationInfo.publicSourceDir = sManagerApkPath;
                    ai.applicationInfo.className = MANAGER_APP_CLASS;
                    clearDefaultToDeviceProtectedStorage(ai.applicationInfo);
                }
            }
            if (intent != null && ai != null) {
                intent.setClassName(ai.packageName, MANAGER_MAIN_ACTIVITY);
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG",
                    "maybeInjectParasiticRecord error:\n" + Log.getStackTraceString(t));
        }
    }

    private static Object resolveHostLoadedApk(Object activityThread) {
        if (activityThread == null) return null;
        try {
            Field boundField = activityThread.getClass().getDeclaredField("mBoundApplication");
            boundField.setAccessible(true);
            Object boundApp = boundField.get(activityThread);
            if (boundApp != null) {
                try {
                    Field aiField = boundApp.getClass().getDeclaredField("appInfo");
                    aiField.setAccessible(true);
                    ApplicationInfo boundAi = (ApplicationInfo) aiField.get(boundApp);
                    clearDefaultToDeviceProtectedStorage(boundAi);
                } catch (Throwable ignored) {
                }
                try {
                    Field infoField = boundApp.getClass().getDeclaredField("info");
                    infoField.setAccessible(true);
                    Object info = infoField.get(boundApp);
                    if (info != null) return info;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Field pkgsField = activityThread.getClass().getDeclaredField("mPackages");
            pkgsField.setAccessible(true);
            Object map = pkgsField.get(activityThread);
            if (map instanceof java.util.Map<?, ?>) {
                Object ref = ((java.util.Map<?, ?>) map).get(ParasiticManagerHost.PARASITIC_HOST_PKG);
                if (ref instanceof java.lang.ref.Reference<?>) {
                    Object loaded = ((java.lang.ref.Reference<?>) ref).get();
                    if (loaded != null) return loaded;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static synchronized boolean ensureManagerInjected(Object activityThread, Object loadedApk) {
        if (sInjected && sManagerClassLoader != null) return true;
        try {
            BridgeHub.ParasiticInfo info = BridgeHub.clientGetParasiticInfo();
            if (info == null || info.managerApkPath == null || info.managerBinder == null) {
                IpcBridge.sendLog(6, "LSPosed-NG", "ParasiticInfo unavailable from BridgeHub");
                return false;
            }
            File apkFile = new File(info.managerApkPath);
            if (!apkFile.isFile() || !apkFile.canRead()) {
                IpcBridge.sendLog(6, "LSPosed-NG", "Staged manager.apk unreadable: " + info.managerApkPath);
                return false;
            }
            sManagerApkPath = info.managerApkPath;

            // Create PathClassLoader for official manager.apk chained onto com.android.shell's
            // original ClassLoader so host system components (e.g. com.android.shell.HeapDumpReceiver)
            // still resolve cleanly without ClassNotFoundException!
            ClassLoader hostParent = ClassLoader.getSystemClassLoader();
            if (loadedApk != null) {
                try {
                    Field clField = loadedApk.getClass().getDeclaredField("mClassLoader");
                    clField.setAccessible(true);
                    Object origCl = clField.get(loadedApk);
                    if (origCl instanceof ClassLoader) {
                        hostParent = (ClassLoader) origCl;
                    }
                } catch (Throwable ignored) {
                }
            }
            PathClassLoader mgrCl = new PathClassLoader(sManagerApkPath, null, hostParent);
            HookBridge.trustClassLoader(mgrCl);
            sManagerClassLoader = mgrCl;

            // Patch LoadedApk so resources, classloader, and credential-protected storage come from manager.apk
            android.content.res.Resources savedOldRes = null;
            if (loadedApk != null) {
                Class<?> laCls = loadedApk.getClass();
                try {
                    Field resField = laCls.getDeclaredField("mResources");
                    resField.setAccessible(true);
                    savedOldRes = (android.content.res.Resources) resField.get(loadedApk);
                } catch (Throwable ignored) {
                }
                setFieldSafe(laCls, loadedApk, "mResDir", sManagerApkPath);
                setFieldSafe(laCls, loadedApk, "mAppDir", sManagerApkPath);
                setFieldSafe(laCls, loadedApk, "mClassLoader", mgrCl);
                setFieldSafe(laCls, loadedApk, "mDefaultClassLoader", mgrCl);
                setFieldSafe(laCls, loadedApk, "mResources", null);

                try {
                    Field aiField = laCls.getDeclaredField("mApplicationInfo");
                    aiField.setAccessible(true);
                    ApplicationInfo appInfo = (ApplicationInfo) aiField.get(loadedApk);
                    if (appInfo != null) {
                        appInfo.sourceDir = sManagerApkPath;
                        appInfo.publicSourceDir = sManagerApkPath;
                        appInfo.className = MANAGER_APP_CLASS;
                        clearDefaultToDeviceProtectedStorage(appInfo);
                    }
                } catch (Throwable ignored) {
                }
            }

            // Deliver ILSPManagerService binder to official Constants.setBinder(IBinder)
            Class<?> constantsCls = mgrCl.loadClass(MANAGER_CONSTANTS_CLASS);
            Method setBinder = constantsCls.getDeclaredMethod("setBinder", IBinder.class);
            setBinder.setAccessible(true);
            Object ok = setBinder.invoke(null, info.managerBinder);
            IpcBridge.sendLog(4, "LSPosed-NG", "Official manager Constants.setBinder returned: " + ok);

            // Ensure manager.apk resources are added to current Application & initialize org.lsposed.manager.App
            Application existingApp = null;
            try {
                existingApp = (Application) activityThread.getClass()
                        .getDeclaredMethod("getApplication").invoke(activityThread);
            } catch (Throwable ignored) {
            }
            if (existingApp != null) {
                // Inject manager.apk into existing AssetManager(s) WITHOUT ever nulling mResources
                // (Android 15/16 ClientTransactionListenerController reads mResources directly!).
                addAssetPathSafe(existingApp.getAssets(), sManagerApkPath);
                Context baseCtx = existingApp.getBaseContext();
                if (baseCtx != null) {
                    if (baseCtx.getResources() != null) {
                        addAssetPathSafe(baseCtx.getResources().getAssets(), sManagerApkPath);
                    }
                    // Also refresh LoadedApk resources cleanly and install non-null Resources into baseCtx
                    if (loadedApk != null) {
                        try {
                            android.content.res.Resources freshRes = null;
                            try {
                                freshRes = (android.content.res.Resources)
                                        loadedApk.getClass().getDeclaredMethod("getResources").invoke(loadedApk);
                            } catch (NoSuchMethodException e) {
                                freshRes = (android.content.res.Resources)
                                        loadedApk.getClass().getDeclaredMethod("getResources", activityThread.getClass())
                                                .invoke(loadedApk, activityThread);
                            }
                            if (freshRes != null) {
                                addAssetPathSafe(freshRes.getAssets(), sManagerApkPath);
                                setFieldSafe(baseCtx.getClass(), baseCtx, "mResources", freshRes);
                            } else if (savedOldRes != null) {
                                addAssetPathSafe(savedOldRes.getAssets(), sManagerApkPath);
                                setFieldSafe(loadedApk.getClass(), loadedApk, "mResources", savedOldRes);
                            }
                        } catch (Throwable ignored) {
                            if (savedOldRes != null) {
                                addAssetPathSafe(savedOldRes.getAssets(), sManagerApkPath);
                                setFieldSafe(loadedApk.getClass(), loadedApk, "mResources", savedOldRes);
                            }
                        }
                    }
                }

                // Switch from com.android.shell's device-protected storage context to
                // credential-protected storage (/data/user/0/com.android.shell) so WebView
                // in the Repository detail screen never throws
                // "WebView cannot be used with device protected storage"!
                Context mgrBaseCtx = baseCtx;
                if (baseCtx != null) {
                    if (baseCtx.isDeviceProtectedStorage()) {
                        try {
                            Method createCred = Context.class.getMethod("createCredentialProtectedStorageContext");
                            Context credCtx = (Context) createCred.invoke(baseCtx);
                            if (credCtx != null) {
                                mgrBaseCtx = credCtx;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    clearContextDeviceProtectedFlag(baseCtx);
                    clearContextDeviceProtectedFlag(mgrBaseCtx);
                    if (mgrBaseCtx != baseCtx && baseCtx.getResources() != null) {
                        setFieldSafe(mgrBaseCtx.getClass(), mgrBaseCtx, "mResources", baseCtx.getResources());
                    }
                }

                // Instantiate & initialize org.lsposed.manager.App
                Class<?> appCls = mgrCl.loadClass(MANAGER_APP_CLASS);
                Application mgrApp = (Application) appCls.getDeclaredConstructor().newInstance();
                Method attach = Application.class.getDeclaredMethod("attach", Context.class);
                attach.setAccessible(true);
                if (mgrBaseCtx != null) {
                    try {
                        Method setOuter = mgrBaseCtx.getClass().getDeclaredMethod("setOuterContext", Context.class);
                        setOuter.setAccessible(true);
                        setOuter.invoke(mgrBaseCtx, mgrApp);
                    } catch (Throwable ignored) {
                    }
                    attach.invoke(mgrApp, mgrBaseCtx);
                }
                if (loadedApk != null) {
                    setFieldSafe(loadedApk.getClass(), loadedApk, "mApplication", mgrApp);
                }
                setFieldSafe(activityThread.getClass(), activityThread, "mInitialApplication", mgrApp);
                try {
                    Field allAppsField = activityThread.getClass().getDeclaredField("mAllApplications");
                    allAppsField.setAccessible(true);
                    Object listObj = allAppsField.get(activityThread);
                    if (listObj instanceof java.util.List<?>) {
                        @SuppressWarnings("unchecked")
                        java.util.List<Application> apps = (java.util.List<Application>) listObj;
                        apps.remove(existingApp);
                        if (!apps.contains(mgrApp)) {
                            apps.add(mgrApp);
                        }
                    }
                } catch (Throwable ignored) {
                }
                mgrApp.onCreate();
                IpcBridge.sendLog(4, "LSPosed-NG",
                        "Initialized official org.lsposed.manager.App inside com.android.shell (loadedApk="
                                + (loadedApk != null) + ", appDE=" + mgrApp.isDeviceProtectedStorage() + ")");
            }

            sInjected = true;
            return true;
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG",
                    "ensureManagerInjected failed:\n" + Log.getStackTraceString(t));
            return false;
        }
    }

    private static int resolveStaticInt(Class<?> cls, String fieldName, int fallback) {
        try {
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void clearDefaultToDeviceProtectedStorage(ApplicationInfo appInfo) {
        if (appInfo == null) return;
        try {
            Field pf = ApplicationInfo.class.getDeclaredField("privateFlags");
            pf.setAccessible(true);
            int cur = pf.getInt(appInfo);
            pf.setInt(appInfo, cur & ~PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE);
        } catch (Throwable ignored) {
        }
    }

    private static void clearContextDeviceProtectedFlag(Context ctx) {
        if (ctx == null) return;
        Class<?> cur = ctx.getClass();
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField("mFlags");
                f.setAccessible(true);
                int flags = f.getInt(ctx);
                if ((flags & CONTEXT_DEVICE_PROTECTED_STORAGE) != 0) {
                    f.setInt(ctx, flags & ~CONTEXT_DEVICE_PROTECTED_STORAGE);
                }
                return;
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    private static void addAssetPathSafe(AssetManager am, String path) {
        if (am == null || path == null) return;
        try {
            Method addAssetPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
            addAssetPath.setAccessible(true);
            addAssetPath.invoke(am, path);
        } catch (Throwable ignored) {
        }
    }

    private static void setFieldSafe(Class<?> cls, Object target, String fieldName, Object value) {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            } catch (Throwable ignored) {
                return;
            }
        }
    }
}
