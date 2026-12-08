package org.lsposed.ng.core;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal core bootstrapper (`framework-core.dex`).
 * Dynamically dispatches ONLY the API layers actually required by the scoped modules:
 *  - Modern API 100-102 (`framework-api102.dex`) when `NEED_API_102` is set
 *  - Legacy API 82 (`framework-api82.dex`) when `NEED_API_82` is set
 */
public final class Bootstrap {
    public static final int FLAG_NEED_API_82 = 1 << 0;
    public static final int FLAG_NEED_API_102 = 1 << 1;
    public static final int FLAG_HOOK_DEBUG = 1 << 2;
    public static final int FLAG_VERBOSE_LOG = 1 << 3;

    public static final class ModuleSpec {
        public final String packageName;
        public final String apkPath;
        public final String[] initClasses;
        public final int apiVersion;
        public final ByteBuffer apkBuffer;

        public ModuleSpec(String packageName, String apkPath, String initList, int apiVersion, ByteBuffer apkBuffer) {
            this.packageName = packageName;
            this.apkPath = apkPath;
            this.apiVersion = apiVersion;
            this.apkBuffer = apkBuffer;
            if (initList != null && !initList.isEmpty()) {
                String[] raw = initList.split("\n");
                List<String> clean = new ArrayList<>();
                for (String s : raw) {
                    String t = s.trim();
                    if (!t.isEmpty()) clean.add(t);
                }
                this.initClasses = clean.toArray(new String[0]);
            } else {
                this.initClasses = new String[0];
            }
        }
    }

    public interface ApiLayerBridge {
        void loadModules(ClassLoader frameworkClassLoader,
                         boolean isSystemServer,
                         String processName,
                         List<ModuleSpec> modules);

        void onPackageLoaded(String packageName,
                             ApplicationInfo appInfo,
                             ClassLoader defaultClassLoader,
                             boolean isFirstPackage);

        void onPackageReady(String packageName,
                            ApplicationInfo appInfo,
                            ClassLoader classLoader,
                            AppComponentFactory appComponentFactory,
                            boolean isFirstPackage);

        void onSystemServerStarting(ClassLoader systemClassLoader);
    }

    private static final List<ApiLayerBridge> ACTIVE_BRIDGES = new ArrayList<>();
    private static volatile boolean sFirstPackageDispatched = false;

    public static void init(ClassLoader frameworkClassLoader,
                            int apiFlags,
                            boolean isSystemServer,
                            String packageName,
                            String processName,
                            String[] modPkgs,
                            String[] modApks,
                            String[] modInits,
                            int[] modApis,
                            ByteBuffer[] modBuffers) {
        IpcBridge.setProcessName(processName);
        HookBridge.setHookDebug((apiFlags & FLAG_HOOK_DEBUG) != 0);

        List<ModuleSpec> modernModules = new ArrayList<>();
        List<ModuleSpec> legacyModules = new ArrayList<>();

        int count = modPkgs != null ? modPkgs.length : 0;
        for (int i = 0; i < count; i++) {
            ModuleSpec spec = new ModuleSpec(
                    modPkgs[i],
                    modApks[i],
                    modInits[i],
                    modApis[i],
                    modBuffers != null ? modBuffers[i] : null);
            if (spec.apiVersion >= 100) {
                modernModules.add(spec);
            } else {
                legacyModules.add(spec);
            }
        }

        // Load ONLY the requested API bridge classes (strict decoupled on-demand loading!)
        if ((apiFlags & FLAG_NEED_API_102) != 0 && !modernModules.isEmpty()) {
            ApiLayerBridge modern = instantiateBridge(
                    frameworkClassLoader, "org.lsposed.ng.api102.ModernModuleLoader");
            if (modern != null) {
                modern.loadModules(frameworkClassLoader, isSystemServer, processName, modernModules);
                ACTIVE_BRIDGES.add(modern);
            }
        }

        if ((apiFlags & FLAG_NEED_API_82) != 0 && !legacyModules.isEmpty()) {
            ApiLayerBridge legacy = instantiateBridge(
                    frameworkClassLoader, "org.lsposed.ng.api82.LegacyModuleLoader");
            if (legacy != null) {
                legacy.loadModules(frameworkClassLoader, isSystemServer, processName, legacyModules);
                ACTIVE_BRIDGES.add(legacy);
            }
        }

        if (ACTIVE_BRIDGES.isEmpty()) {
            return;
        }

        if (isSystemServer) {
            installSystemServerHook();
        } else {
            installLoadedApkHook();
        }
    }

    private static ApiLayerBridge instantiateBridge(ClassLoader cl, String className) {
        try {
            Class<?> cls = cl.loadClass(className);
            return (ApiLayerBridge) cls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "Failed to load API bridge " + className + ": " + t);
            return null;
        }
    }

    private static void installSystemServerHook() {
        try {
            Class<?> ss = Class.forName("com.android.server.SystemServer");
            Method startBootstrap = ss.getDeclaredMethod("startBootstrapServices",
                    Class.forName("com.android.server.utils.TimingsTraceAndSlog"));
            HookBridge.registerHook(startBootstrap, "lspd-ng:system-server", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        ClassLoader sysCl = Thread.currentThread().getContextClassLoader();
                        if (sysCl == null) sysCl = ss.getClassLoader();
                        for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                            b.onSystemServerStarting(sysCl);
                        }
                        return chain.proceed();
                    });
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "SystemServer hook fallback: " + t);
            ClassLoader fallback = ClassLoader.getSystemClassLoader();
            for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                b.onSystemServerStarting(fallback);
            }
        }
    }

    private static void installLoadedApkHook() {
        try {
            Class<?> loadedApkCls = Class.forName("android.app.LoadedApk");
            Method createCl = null;
            for (Method m : loadedApkCls.getDeclaredMethods()) {
                if ("createOrUpdateClassLoaderLocked".equals(m.getName())) {
                    createCl = m;
                    break;
                }
            }
            if (createCl == null) return;

            HookBridge.registerHook(createCl, "lspd-ng:loaded-apk", Integer.MAX_VALUE,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        Object res = chain.proceed();
                        Object loadedApk = chain.getThisObject();
                        if (loadedApk != null) {
                            dispatchLoadedApk(loadedApkCls, loadedApk);
                        }
                        return res;
                    });
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "Failed to install LoadedApk hook: " + t);
        }
    }

    private static void dispatchLoadedApk(Class<?> loadedApkCls, Object loadedApk) {
        try {
            java.lang.reflect.Field pkgField = loadedApkCls.getDeclaredField("mPackageName");
            pkgField.setAccessible(true);
            String pkg = (String) pkgField.get(loadedApk);

            java.lang.reflect.Field aiField = loadedApkCls.getDeclaredField("mApplicationInfo");
            aiField.setAccessible(true);
            ApplicationInfo ai = (ApplicationInfo) aiField.get(loadedApk);

            java.lang.reflect.Field clField = loadedApkCls.getDeclaredField("mClassLoader");
            clField.setAccessible(true);
            ClassLoader cl = (ClassLoader) clField.get(loadedApk);

            ClassLoader defaultCl = cl;
            try {
                java.lang.reflect.Field dclField = loadedApkCls.getDeclaredField("mDefaultClassLoader");
                dclField.setAccessible(true);
                ClassLoader candidate = (ClassLoader) dclField.get(loadedApk);
                if (candidate != null) defaultCl = candidate;
            } catch (NoSuchFieldException ignored) {
            }

            AppComponentFactory factory = null;
            try {
                java.lang.reflect.Field fField = loadedApkCls.getDeclaredField("mAppComponentFactory");
                fField.setAccessible(true);
                factory = (AppComponentFactory) fField.get(loadedApk);
            } catch (NoSuchFieldException ignored) {
            }

            boolean isFirst = !sFirstPackageDispatched;
            sFirstPackageDispatched = true;

            for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                b.onPackageLoaded(pkg, ai, defaultCl, isFirst);
                b.onPackageReady(pkg, ai, cl, factory, isFirst);
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "dispatchLoadedApk error: " + t);
        }
    }
}
