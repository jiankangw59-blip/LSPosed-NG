package org.lsposed.ng.core;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.Resources;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.util.AndroidRuntimeException;
import android.util.ArrayMap;
import android.util.Log;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full 1:1 official LSPosed (`ParasiticManagerHooker`) implementation running inside the
 * dedicated `org.lsposed.manager` process (UID 2000, package `com.android.shell`).
 *
 * Installs all 8 official lifecycle hooks BEFORE `ActivityThread.handleBindApplication` runs:
 *   1. `ActivityThread.handleBindApplication` — parses `manager.apk` via `getPackageArchiveInfo`,
 *      transplants host identity + `credentialProtectedDataDir` (`/data/user/0/com.android.shell`),
 *      evicts any pre-cached `LoadedApk`, and swaps `bindData.appInfo` so `LoadedApk`,
 *      `PathClassLoader`, `Resources`, `CoreComponentFactory`, and `org.lsposed.manager.App`
 *      all initialize natively with credential-protected storage!
 *   2. `LoadedApk.getClassLoader` — verifies `manager.apk` is in `PathClassLoader`, trusts it,
 *      delivers `ILSPManagerService` binder to `org.lsposed.manager.Constants.setBinder(binder)`,
 *      and unhooks itself.
 *   3. `ActivityThread$ActivityClientRecord` constructors (+ `performLaunchActivity` guard) —
 *      replaces `ActivityInfo` with the real `MainActivity` `ActivityInfo` from `manager.apk`
 *      manifest, rewrites `Intent` component, and restores captured instance state.
 *   4. `ActivityThread.handleReceiver` — finishes host `PendingResult` broadcasts cleanly.
 *   5. `ActivityThread.installProvider` — spoofs `originalContext` for host providers.
 *   6. `WebViewFactory.getProvider` — instantiates Chromium `WebViewFactoryProvider` directly
 *      with `WebViewDelegate` and caches `sProviderInstance`.
 *   7. `ActivityThread.performStopActivityInner` — captures `state` / `persistentState`.
 *   8. `ActivityThread.handleNewIntent` — rewrites manager re-launch intents cleanly.
 */
public final class ParasiticClientHooker {
    private static final String MANAGER_CONSTANTS_CLASS = "org.lsposed.manager.Constants";
    private static final String MANAGER_MAIN_ACTIVITY = "org.lsposed.manager.ui.activity.MainActivity";
    private static final int PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE = resolveStaticInt(
            ApplicationInfo.class, "PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE", 1 << 5);

    private static volatile boolean sArmed = false;
    private static volatile String sManagerApkPath = null;
    private static volatile IBinder sManagerBinder = null;
    private static volatile PackageInfo sManagerPkgInfo = null;
    private static volatile HookBridge.HookEntry sClassLoaderHook = null;
    private static final AtomicBoolean sBinderDelivered = new AtomicBoolean(false);

    private static final ConcurrentHashMap<String, Bundle> sStates = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, PersistableBundle> sPersistentStates = new ConcurrentHashMap<>();

    public static void arm() {
        if (sArmed) return;
        sArmed = true;
        try {
            if (!fetchParasiticInfo()) {
                IpcBridge.sendLog(6, "LSPosed-NG",
                        "ParasiticClientHooker: initial ParasiticInfo fetch deferred");
            }
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Class<?> loadedApkCls = Class.forName("android.app.LoadedApk");
            Class<?> acrCls = Class.forName("android.app.ActivityThread$ActivityClientRecord");

            installHandleBindApplicationHook(atCls);
            installLoadedApkClassLoaderHook(loadedApkCls);
            installActivityClientRecordHooks(atCls, acrCls);
            installHandleReceiverHook(atCls);
            installProviderContextHook(atCls);
            installWebViewFactoryHook();
            installStateCaptureHook(atCls);
            installHandleNewIntentHook(atCls);

            IpcBridge.sendLog(4, "LSPosed-NG",
                    "ParasiticClientHooker armed all 8 official hooks (apk=" + sManagerApkPath + ")");
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG",
                    "ParasiticClientHooker.arm failed:\n" + Log.getStackTraceString(t));
        }
    }

    private static synchronized boolean fetchParasiticInfo() {
        if (sManagerApkPath != null && sManagerBinder != null) return true;
        try {
            BridgeHub.ParasiticInfo info = BridgeHub.clientGetParasiticInfo();
            if (info == null || info.managerApkPath == null || info.managerBinder == null) {
                return false;
            }
            File apk = new File(info.managerApkPath);
            if (!apk.isFile() || !apk.canRead()) {
                IpcBridge.sendLog(6, "LSPosed-NG",
                        "ParasiticClientHooker: manager.apk unreadable: " + info.managerApkPath);
                return false;
            }
            sManagerApkPath = info.managerApkPath;
            sManagerBinder = info.managerBinder;
            return true;
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG",
                    "ParasiticClientHooker.fetchParasiticInfo error: " + t);
            return false;
        }
    }

    /**
     * Exact official LSPosed parity (`ParasiticManagerHooker.getManagerPkgInfo`):
     * Builds a hybrid `PackageInfo` combining `manager.apk`'s manifest/code/activities with
     * `com.android.shell`'s UID, packageName, nativeLibraryDir, overlays, resourceDirs, and
     * **credential-protected** `dataDir` (`/data/user/0/com.android.shell`).
     */
    private static synchronized PackageInfo getManagerPkgInfo(ApplicationInfo hostAppInfo) {
        if (sManagerPkgInfo != null) return sManagerPkgInfo;
        if (hostAppInfo == null) return null;
        if (!fetchParasiticInfo()) return null;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getDeclaredMethod("currentActivityThread").invoke(null);
            Context sysCtx = (Context) atCls.getDeclaredMethod("getSystemContext").invoke(at);
            PackageInfo pkgInfo = sysCtx.getPackageManager()
                    .getPackageArchiveInfo(sManagerApkPath, PackageManager.GET_ACTIVITIES);
            if (pkgInfo == null || pkgInfo.applicationInfo == null) {
                IpcBridge.sendLog(6, "LSPosed-NG",
                        "PackageManager.getPackageArchiveInfo returned null for " + sManagerApkPath);
                return null;
            }

            ApplicationInfo ai = pkgInfo.applicationInfo;
            ai.sourceDir = sManagerApkPath;
            ai.publicSourceDir = sManagerApkPath;
            ai.nativeLibraryDir = hostAppInfo.nativeLibraryDir;
            ai.packageName = hostAppInfo.packageName;

            String credDataDir = getStringField(hostAppInfo, "credentialProtectedDataDir");
            if (credDataDir == null || credDataDir.isEmpty()) {
                int userId = hostAppInfo.uid / 100000;
                credDataDir = "/data/user/" + userId + "/" + hostAppInfo.packageName;
            }
            ai.dataDir = credDataDir;
            setFieldSafe(ApplicationInfo.class, ai, "credentialProtectedDataDir", credDataDir);
            ai.deviceProtectedDataDir = hostAppInfo.deviceProtectedDataDir;
            ai.processName = hostAppInfo.processName;
            ai.uid = hostAppInfo.uid;
            ai.flags |= ApplicationInfo.FLAG_HAS_CODE;

            // Ensure manager never inherits device-protected storage default
            try {
                Field pf = ApplicationInfo.class.getDeclaredField("privateFlags");
                pf.setAccessible(true);
                int cur = pf.getInt(ai);
                pf.setInt(ai, cur & ~PRIVATE_FLAG_DEFAULT_TO_DEVICE_PROTECTED_STORAGE);
            } catch (Throwable ignored) {
            }

            if (Build.VERSION.SDK_INT >= 31) {
                Object overlayPaths = getFieldSafe(ApplicationInfo.class, hostAppInfo, "overlayPaths");
                if (overlayPaths != null) {
                    setFieldSafe(ApplicationInfo.class, ai, "overlayPaths", overlayPaths);
                }
            }
            Object resourceDirs = getFieldSafe(ApplicationInfo.class, hostAppInfo, "resourceDirs");
            if (resourceDirs != null) {
                setFieldSafe(ApplicationInfo.class, ai, "resourceDirs", resourceDirs);
            }

            sManagerPkgInfo = pkgInfo;
            IpcBridge.sendLog(4, "LSPosed-NG",
                    "Constructed parasitic PackageInfo: pkg=" + ai.packageName
                            + " proc=" + ai.processName
                            + " dataDir=" + ai.dataDir
                            + " class=" + ai.className
                            + " activities=" + (pkgInfo.activities != null ? pkgInfo.activities.length : 0));
            return sManagerPkgInfo;
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG",
                    "getManagerPkgInfo failed:\n" + Log.getStackTraceString(t));
            return null;
        }
    }

    private static void evictCachedLoadedApk(Object activityThread, String packageName) {
        if (activityThread == null || packageName == null) return;
        for (String fieldName : new String[]{"mPackages", "mResourcePackages"}) {
            try {
                Object cache = getFieldSafe(activityThread.getClass(), activityThread, fieldName);
                if (cache instanceof ArrayMap<?, ?>) {
                    if (((ArrayMap<?, ?>) cache).remove(packageName) != null) {
                        IpcBridge.sendLog(4, "LSPosed-NG",
                                "Evicted pre-cached LoadedApk of " + packageName + " from " + fieldName);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // Hook 1: Swap ApplicationInfo during host binding BEFORE LoadedApk/Application creation
    private static void installHandleBindApplicationHook(Class<?> atCls) {
        for (Method m : atCls.getDeclaredMethods()) {
            if (!"handleBindApplication".equals(m.getName())) continue;
            HookBridge.registerHook(m, "lspd-ng:parasitic-bind", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        try {
                            Object[] args = chain.getArgsArray();
                            if (args.length >= 1 && args[0] != null) {
                                Object bindData = args[0];
                                Object hostAiObj = getFieldSafe(bindData.getClass(), bindData, "appInfo");
                                if (hostAiObj instanceof ApplicationInfo) {
                                    ApplicationInfo hostAi = (ApplicationInfo) hostAiObj;
                                    PackageInfo pkgInfo = getManagerPkgInfo(hostAi);
                                    if (pkgInfo != null && pkgInfo.applicationInfo != null) {
                                        evictCachedLoadedApk(chain.getThisObject(), hostAi.packageName);
                                        setFieldSafe(bindData.getClass(), bindData, "appInfo", pkgInfo.applicationInfo);
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            IpcBridge.sendLog(6, "LSPosed-NG",
                                    "handleBindApplication hook error:\n" + Log.getStackTraceString(t));
                        }
                        return chain.proceed();
                    });
        }
    }

    // Hook 2: Verify manager.apk is in LoadedApk ClassLoader and deliver ILSPManagerService binder
    private static void installLoadedApkClassLoaderHook(Class<?> loadedApkCls) {
        try {
            Method getCl = loadedApkCls.getDeclaredMethod("getClassLoader");
            sClassLoaderHook = HookBridge.registerHook(getCl, "lspd-ng:parasitic-cl", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        Object res = chain.proceed();
                        if (sBinderDelivered.get() || !(res instanceof ClassLoader)) {
                            return res;
                        }
                        PackageInfo pkgInfo = sManagerPkgInfo;
                        if (pkgInfo == null || pkgInfo.applicationInfo == null) {
                            return res;
                        }
                        Object loadedApk = chain.getThisObject();
                        Object mAppInfo = getFieldSafe(loadedApk.getClass(), loadedApk, "mApplicationInfo");
                        if (mAppInfo != pkgInfo.applicationInfo) {
                            return res;
                        }
                        try {
                            ClassLoader cl = (ClassLoader) res;
                            String dexPath = pkgInfo.applicationInfo.sourceDir;
                            try {
                                Object pathList = getFieldSafe(cl.getClass(), cl, "pathList");
                                if (pathList != null) {
                                    Method getDexPaths = pathList.getClass().getDeclaredMethod("getDexPaths");
                                    getDexPaths.setAccessible(true);
                                    Object paths = getDexPaths.invoke(pathList);
                                    if (paths instanceof List<?> && !((List<?>) paths).contains(dexPath)) {
                                        Method addDexPath = cl.getClass().getMethod("addDexPath", String.class);
                                        addDexPath.invoke(cl, dexPath);
                                    }
                                }
                            } catch (Throwable ignored) {
                            }

                            HookBridge.trustClassLoader(cl);

                            if (sBinderDelivered.compareAndSet(false, true)) {
                                IBinder binder = sManagerBinder;
                                if (binder == null && fetchParasiticInfo()) {
                                    binder = sManagerBinder;
                                }
                                if (binder != null) {
                                    Class<?> constantsCls = cl.loadClass(MANAGER_CONSTANTS_CLASS);
                                    Method setBinder = constantsCls.getDeclaredMethod("setBinder", IBinder.class);
                                    setBinder.setAccessible(true);
                                    Object ok = setBinder.invoke(null, binder);
                                    IpcBridge.sendLog(4, "LSPosed-NG",
                                            "Official manager Constants.setBinder returned: " + ok);
                                }
                                HookBridge.HookEntry entry = sClassLoaderHook;
                                if (entry != null) {
                                    HookBridge.unregisterHook(entry);
                                    sClassLoaderHook = null;
                                }
                            }
                        } catch (Throwable t) {
                            IpcBridge.sendLog(6, "LSPosed-NG",
                                    "LoadedApk.getClassLoader hook error:\n" + Log.getStackTraceString(t));
                        }
                        return res;
                    });
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "installLoadedApkClassLoaderHook error: " + t);
        }
    }

    private static ActivityInfo findManagerMainActivityInfo(ApplicationInfo fallbackHostAi) {
        PackageInfo pkgInfo = getManagerPkgInfo(fallbackHostAi);
        if (pkgInfo == null || pkgInfo.activities == null) return null;
        for (ActivityInfo candidate : pkgInfo.activities) {
            if (MANAGER_MAIN_ACTIVITY.equals(candidate.name)) {
                candidate.applicationInfo = pkgInfo.applicationInfo;
                return candidate;
            }
        }
        return null;
    }

    // Hook 3: ActivityClientRecord constructors (+ performLaunchActivity safety net)
    private static void installActivityClientRecordHooks(Class<?> atCls, Class<?> acrCls) {
        for (Constructor<?> ctor : acrCls.getDeclaredConstructors()) {
            HookBridge.registerHook(ctor, "lspd-ng:parasitic-acr", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        Object[] args = chain.getArgsArray();
                        boolean modified = false;
                        ActivityInfo replacedInfo = null;
                        for (int i = 0; i < args.length; i++) {
                            Object arg = args[i];
                            if (arg instanceof ActivityInfo) {
                                ActivityInfo orig = (ActivityInfo) arg;
                                ActivityInfo mgrAct = findManagerMainActivityInfo(orig.applicationInfo);
                                if (mgrAct != null) {
                                    args[i] = mgrAct;
                                    replacedInfo = mgrAct;
                                    modified = true;
                                }
                            } else if (arg instanceof Intent) {
                                Intent intent = (Intent) arg;
                                ComponentName cmp = intent.getComponent();
                                String pkg = cmp != null ? cmp.getPackageName() : ParasiticManagerHost.PARASITIC_HOST_PKG;
                                intent.setComponent(new ComponentName(pkg, MANAGER_MAIN_ACTIVITY));
                            }
                        }
                        Object res = modified ? chain.proceed(args) : chain.proceed();
                        Object record = chain.getThisObject();
                        if (record != null && replacedInfo != null) {
                            Bundle saved = sStates.get(replacedInfo.name);
                            if (saved != null) {
                                setFieldSafe(record.getClass(), record, "state", saved);
                            }
                            PersistableBundle pSaved = sPersistentStates.get(replacedInfo.name);
                            if (pSaved != null) {
                                setFieldSafe(record.getClass(), record, "persistentState", pSaved);
                            }
                        }
                        return res;
                    });
        }

        // Safety net for any ActivityClientRecord populated via 0-arg constructor before performLaunchActivity
        for (Method m : atCls.getDeclaredMethods()) {
            if (!"performLaunchActivity".equals(m.getName())) continue;
            HookBridge.registerHook(m, "lspd-ng:parasitic-launch-guard", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        try {
                            Object[] args = chain.getArgsArray();
                            if (args.length >= 1 && args[0] != null) {
                                Object rec = args[0];
                                Object aiObj = getFieldSafe(rec.getClass(), rec, "activityInfo");
                                if (aiObj instanceof ActivityInfo) {
                                    ActivityInfo cur = (ActivityInfo) aiObj;
                                    if (!MANAGER_MAIN_ACTIVITY.equals(cur.name)) {
                                        ActivityInfo mgrAct = findManagerMainActivityInfo(cur.applicationInfo);
                                        if (mgrAct != null) {
                                            setFieldSafe(rec.getClass(), rec, "activityInfo", mgrAct);
                                        }
                                    }
                                }
                                Object intentObj = getFieldSafe(rec.getClass(), rec, "intent");
                                if (intentObj instanceof Intent) {
                                    Intent intent = (Intent) intentObj;
                                    ComponentName cmp = intent.getComponent();
                                    if (cmp == null || !MANAGER_MAIN_ACTIVITY.equals(cmp.getClassName())) {
                                        String pkg = cmp != null ? cmp.getPackageName() : ParasiticManagerHost.PARASITIC_HOST_PKG;
                                        intent.setComponent(new ComponentName(pkg, MANAGER_MAIN_ACTIVITY));
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
        }
    }

    // Hook 4: Suppress host broadcast receivers (e.g., com.android.shell.HeapDumpReceiver)
    private static void installHandleReceiverHook(Class<?> atCls) {
        for (Method m : atCls.getDeclaredMethods()) {
            if (!"handleReceiver".equals(m.getName())) continue;
            HookBridge.registerHook(m, "lspd-ng:parasitic-receiver", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        for (Object arg : chain.getArgsArray()) {
                            if (arg instanceof BroadcastReceiver.PendingResult) {
                                try {
                                    ((BroadcastReceiver.PendingResult) arg).finish();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        return null;
                    });
        }
    }

    // Hook 5: Spoof original host Context for host ContentProviders (exact official parity)
    private static void installProviderContextHook(Class<?> atCls) {
        final Context[] cachedOrigCtx = new Context[1];
        for (Method m : atCls.getDeclaredMethods()) {
            if (!"installProvider".equals(m.getName())) continue;
            HookBridge.registerHook(m, "lspd-ng:parasitic-provider", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        Object[] args = chain.getArgsArray();
                        Context ctx = null;
                        ProviderInfo info = null;
                        int ctxIdx = -1;
                        for (int i = 0; i < args.length; i++) {
                            if (args[i] instanceof Context && ctxIdx < 0) {
                                ctx = (Context) args[i];
                                ctxIdx = i;
                            } else if (args[i] instanceof ProviderInfo) {
                                info = (ProviderInfo) args[i];
                            }
                        }
                        PackageInfo pkgInfo = sManagerPkgInfo;
                        if (ctx != null && info != null && info.applicationInfo != null
                                && pkgInfo != null && pkgInfo.applicationInfo != null) {
                            String managerPkg = pkgInfo.applicationInfo.packageName;
                            if (managerPkg != null && managerPkg.equals(info.applicationInfo.packageName)) {
                                try {
                                    if (cachedOrigCtx[0] == null) {
                                        info.applicationInfo.packageName = managerPkg + ".origin";
                                        try {
                                            Method getCompat = Resources.class.getDeclaredMethod("getCompatibilityInfo");
                                            getCompat.setAccessible(true);
                                            Object compatInfo = getCompat.invoke(ctx.getResources());

                                            Object at = atCls.getDeclaredMethod("currentActivityThread").invoke(null);
                                            Method getPkgNoCheck = atCls.getDeclaredMethod(
                                                    "getPackageInfoNoCheck",
                                                    ApplicationInfo.class,
                                                    compatInfo.getClass());
                                            getPkgNoCheck.setAccessible(true);
                                            Object origLoadedApk = getPkgNoCheck.invoke(at, info.applicationInfo, compatInfo);
                                            setFieldSafe(origLoadedApk.getClass(), origLoadedApk, "mPackageName", managerPkg);

                                            Class<?> ctxImplCls = Class.forName("android.app.ContextImpl");
                                            Method createAppCtx = null;
                                            for (Method cm : ctxImplCls.getDeclaredMethods()) {
                                                if ("createAppContext".equals(cm.getName()) && cm.getParameterCount() == 2) {
                                                    createAppCtx = cm;
                                                    break;
                                                }
                                            }
                                            if (createAppCtx != null) {
                                                createAppCtx.setAccessible(true);
                                                cachedOrigCtx[0] = (Context) createAppCtx.invoke(null, at, origLoadedApk);
                                            }
                                        } finally {
                                            info.applicationInfo.packageName = managerPkg;
                                        }
                                    }
                                    if (cachedOrigCtx[0] != null) {
                                        args[ctxIdx] = cachedOrigCtx[0];
                                        return chain.proceed(args);
                                    }
                                } catch (Throwable t) {
                                    IpcBridge.sendLog(5, "LSPosed-NG",
                                            "installProvider context spoof warning: " + t);
                                }
                            }
                        }
                        return chain.proceed();
                    });
        }
    }

    // Hook 6: Direct WebViewFactory.getProvider() initialization (exact official parity)
    private static void installWebViewFactoryHook() {
        try {
            final Class<?> wvfCls = Class.forName("android.webkit.WebViewFactory");
            final Class<?> wvdCls = Class.forName("android.webkit.WebViewDelegate");
            final Field providerInstField = wvfCls.getDeclaredField("sProviderInstance");
            providerInstField.setAccessible(true);
            Field lockField = null;
            try {
                lockField = wvfCls.getDeclaredField("sProviderLock");
                lockField.setAccessible(true);
            } catch (Throwable ignored) {
            }
            final Object providerLock = (lockField != null && lockField.get(null) != null)
                    ? lockField.get(null)
                    : wvfCls;
            final Method getProviderClassMethod = wvfCls.getDeclaredMethod("getProviderClass");
            getProviderClassMethod.setAccessible(true);
            final Constructor<?> delegateCtor = wvdCls.getDeclaredConstructor();
            delegateCtor.setAccessible(true);

            Method getProvider = wvfCls.getDeclaredMethod("getProvider");
            HookBridge.registerHook(getProvider, "lspd-ng:parasitic-webview", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PASSTHROUGH, "lspd", chain -> {
                        synchronized (providerLock) {
                            Object existing = providerInstField.get(null);
                            if (existing != null) return existing;
                            try {
                                Class<?> providerCls = (Class<?>) getProviderClassMethod.invoke(null);
                                Method createMethod = providerCls.getMethod("create", wvdCls);
                                Object instance = createMethod.invoke(null, delegateCtor.newInstance());
                                providerInstField.set(null, instance);
                                IpcBridge.sendLog(4, "LSPosed-NG",
                                        "Parasitic WebViewFactoryProvider initialized: " + instance);
                                return instance;
                            } catch (Exception e) {
                                IpcBridge.sendLog(6, "LSPosed-NG",
                                        "Parasitic WebViewFactory.getProvider failed:\n" + Log.getStackTraceString(e));
                                throw new AndroidRuntimeException(e);
                            }
                        }
                    });
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "installWebViewFactoryHook warning: " + t);
        }
    }

    // Hook 7: Capture Activity state on stop (exact official parity)
    private static void installStateCaptureHook(Class<?> atCls) {
        for (Method m : atCls.getDeclaredMethods()) {
            if (!"performStopActivityInner".equals(m.getName())) continue;
            HookBridge.registerHook(m, "lspd-ng:parasitic-stop", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        try {
                            Object[] args = chain.getArgsArray();
                            Object thiz = chain.getThisObject();
                            if (args.length >= 1 && args[0] != null && thiz != null) {
                                Object record = args[0];
                                if (record instanceof IBinder) {
                                    Object activities = getFieldSafe(thiz.getClass(), thiz, "mActivities");
                                    if (activities instanceof ArrayMap<?, ?>) {
                                        record = ((ArrayMap<?, ?>) activities).get(record);
                                    }
                                }
                                if (record != null) {
                                    String saveMethodName = Build.VERSION.SDK_INT >= 28
                                            ? "callActivityOnSaveInstanceState"
                                            : "callCallActivityOnSaveInstanceState";
                                    for (Method sm : thiz.getClass().getDeclaredMethods()) {
                                        if (saveMethodName.equals(sm.getName()) && sm.getParameterCount() == 1) {
                                            sm.setAccessible(true);
                                            sm.invoke(thiz, record);
                                            break;
                                        }
                                    }
                                    Object state = getFieldSafe(record.getClass(), record, "state");
                                    Object pState = getFieldSafe(record.getClass(), record, "persistentState");
                                    Object aInfo = getFieldSafe(record.getClass(), record, "activityInfo");
                                    if (aInfo instanceof ActivityInfo) {
                                        String actName = ((ActivityInfo) aInfo).name;
                                        if (actName != null) {
                                            if (state instanceof Bundle) sStates.put(actName, (Bundle) state);
                                            if (pState instanceof PersistableBundle) {
                                                sPersistentStates.put(actName, (PersistableBundle) pState);
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
        }
    }

    // Hook 8: Rewrite incoming re-launch intents cleanly
    private static void installHandleNewIntentHook(Class<?> atCls) {
        for (Method m : atCls.getDeclaredMethods()) {
            if (!"handleNewIntent".equals(m.getName())) continue;
            HookBridge.registerHook(m, "lspd-ng:parasitic-newintent", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        try {
                            for (Object arg : chain.getArgsArray()) {
                                if (arg instanceof List<?>) {
                                    for (Object item : (List<?>) arg) {
                                        if (item instanceof Intent) {
                                            Intent intent = (Intent) item;
                                            if (intent.hasCategory(ParasiticManagerHost.CATEGORY_LAUNCH_MANAGER)) {
                                                intent.setComponent(new ComponentName(
                                                        ParasiticManagerHost.PARASITIC_HOST_PKG,
                                                        MANAGER_MAIN_ACTIVITY));
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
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

    private static Object getFieldSafe(Class<?> cls, Object target, String fieldName) {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String getStringField(Object target, String fieldName) {
        Object val = getFieldSafe(target.getClass(), target, fieldName);
        return val instanceof String ? (String) val : null;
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
