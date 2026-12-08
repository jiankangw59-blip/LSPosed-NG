package org.lsposed.ng.core;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import android.util.Log;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Minimal core bootstrapper (`framework-core.dex`).
 * Dynamically mounts ONLY the API layers actually required by the scoped modules
 * inside isolated child `InMemoryDexClassLoader`s so API 82, API 100, API 101, and API 102
 * all coexist cleanly in the same target process without class collisions.
 *
 * Module instantiation is deferred until `ActivityThread.handleBindApplication` (apps)
 * or `SystemServer.startBootstrapServices` (system_server) — matching real LSPosed — so
 * `ActivityThread.currentActivityThread()` and `Looper.getMainLooper()` are guaranteed
 * initialized before any module `<clinit>`, `JNI_OnLoad`, `onModuleLoaded`, or `initZygote` runs.
 */
public final class Bootstrap {
    public static final int FLAG_NEED_API_82 = 1 << 0;
    public static final int FLAG_NEED_API_102 = 1 << 1;
    public static final int FLAG_HOOK_DEBUG = 1 << 2;
    public static final int FLAG_VERBOSE_LOG = 1 << 3;
    public static final int FLAG_NEED_API_100 = 1 << 5;

    public static final class ModuleSpec {
        public final String packageName;
        public final String apkPath;
        public final String[] initClasses;
        public final int apiVersion;
        public final ByteBuffer[] dexBuffers;

        public ModuleSpec(String packageName, String apkPath, String initList, int apiVersion, ByteBuffer[] dexBuffers) {
            this.packageName = packageName;
            this.apkPath = apkPath;
            this.apiVersion = apiVersion;
            this.dexBuffers = dexBuffers;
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

    private static final class PendingState {
        final ClassLoader coreClassLoader;
        final ByteBuffer api82Dex;
        final ByteBuffer api100Dex;
        final ByteBuffer api102Dex;
        final int apiFlags;
        final boolean isSystemServer;
        final String processName;
        final List<ModuleSpec> api102Modules;
        final List<ModuleSpec> api100Modules;
        final List<ModuleSpec> api82Modules;

        PendingState(ClassLoader coreClassLoader,
                     ByteBuffer api82Dex,
                     ByteBuffer api100Dex,
                     ByteBuffer api102Dex,
                     int apiFlags,
                     boolean isSystemServer,
                     String processName,
                     List<ModuleSpec> api102Modules,
                     List<ModuleSpec> api100Modules,
                     List<ModuleSpec> api82Modules) {
            this.coreClassLoader = coreClassLoader;
            this.api82Dex = api82Dex;
            this.api100Dex = api100Dex;
            this.api102Dex = api102Dex;
            this.apiFlags = apiFlags;
            this.isSystemServer = isSystemServer;
            this.processName = processName;
            this.api102Modules = api102Modules;
            this.api100Modules = api100Modules;
            this.api82Modules = api82Modules;
        }
    }

    private static final Object LOAD_LOCK = new Object();
    private static final List<ApiLayerBridge> ACTIVE_BRIDGES = new ArrayList<>();
    private static final Set<String> DISPATCHED_KEYS = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile PendingState sPending = null;
    private static volatile boolean sModulesLoaded = false;
    private static volatile boolean sFirstPackageDispatched = false;
    private static volatile boolean sSystemServerDispatched = false;

    public static void init(ClassLoader coreClassLoader,
                            ByteBuffer api82Dex,
                            ByteBuffer api100Dex,
                            ByteBuffer api102Dex,
                            int apiFlags,
                            boolean isSystemServer,
                            String packageName,
                            String processName,
                            String[] modPkgs,
                            String[] modApks,
                            String[] modInits,
                            int[] modApis,
                            ByteBuffer[][] modDexBuffers,
                            String[][] modPrefGroups,
                            String[][] modPrefContents) {
        IpcBridge.setProcessName(processName);
        HookBridge.setHookDebug((apiFlags & FLAG_HOOK_DEBUG) != 0);

        List<ModuleSpec> api102Modules = new ArrayList<>();
        List<ModuleSpec> api100Modules = new ArrayList<>();
        List<ModuleSpec> api82Modules = new ArrayList<>();

        int count = modPkgs != null ? modPkgs.length : 0;
        for (int i = 0; i < count; i++) {
            if (modPrefGroups != null && modPrefContents != null
                    && i < modPrefGroups.length && i < modPrefContents.length) {
                RemotePreferences.registerPreloaded(modPkgs[i], modPrefGroups[i], modPrefContents[i]);
            }
            ModuleSpec spec = new ModuleSpec(
                    modPkgs[i],
                    modApks[i],
                    modInits[i],
                    modApis[i],
                    modDexBuffers != null && i < modDexBuffers.length ? modDexBuffers[i] : null);
            if (spec.initClasses.length == 0) continue;
            if (spec.apiVersion >= 101) {
                api102Modules.add(spec);
            } else if (spec.apiVersion == 100) {
                api100Modules.add(spec);
            } else {
                api82Modules.add(spec);
            }
        }

        if (api102Modules.isEmpty() && api100Modules.isEmpty() && api82Modules.isEmpty()) {
            return;
        }

        sPending = new PendingState(
                coreClassLoader,
                api82Dex,
                api100Dex,
                api102Dex,
                apiFlags,
                isSystemServer,
                processName,
                api102Modules,
                api100Modules,
                api82Modules);

        if (isSystemServer) {
            installSystemServerHook();
        } else {
            installAppBootstrapHooks();
        }
        IpcBridge.sendLog(4, "LSPosed-NG",
                "Bootstrap armed in " + processName
                        + " (api102=" + api102Modules.size()
                        + ", api100=" + api100Modules.size()
                        + ", api82=" + api82Modules.size() + ")");
    }

    private static void ensureModulesLoaded() {
        if (sModulesLoaded) return;
        synchronized (LOAD_LOCK) {
            if (sModulesLoaded) return;
            sModulesLoaded = true;
            PendingState st = sPending;
            sPending = null;
            if (st == null) return;

            if ((st.apiFlags & FLAG_NEED_API_102) != 0 && st.api102Dex != null && !st.api102Modules.isEmpty()) {
                ClassLoader cl102 = new InMemoryDexClassLoader(st.api102Dex, st.coreClassLoader);
                HookBridge.trustClassLoader(cl102);
                ApiLayerBridge bridge = instantiateBridge(cl102, "org.lsposed.ng.api102.ModernModuleLoader");
                if (bridge != null) {
                    bridge.loadModules(cl102, st.isSystemServer, st.processName, st.api102Modules);
                    ACTIVE_BRIDGES.add(bridge);
                }
            }

            if ((st.apiFlags & FLAG_NEED_API_100) != 0 && st.api100Dex != null && !st.api100Modules.isEmpty()) {
                ClassLoader cl100 = new InMemoryDexClassLoader(st.api100Dex, st.coreClassLoader);
                HookBridge.trustClassLoader(cl100);
                ApiLayerBridge bridge = instantiateBridge(cl100, "org.lsposed.ng.api100.Api100ModuleLoader");
                if (bridge != null) {
                    bridge.loadModules(cl100, st.isSystemServer, st.processName, st.api100Modules);
                    ACTIVE_BRIDGES.add(bridge);
                }
            }

            if ((st.apiFlags & FLAG_NEED_API_82) != 0 && st.api82Dex != null && !st.api82Modules.isEmpty()) {
                ClassLoader cl82 = new InMemoryDexClassLoader(st.api82Dex, st.coreClassLoader);
                HookBridge.trustClassLoader(cl82);
                ApiLayerBridge bridge = instantiateBridge(cl82, "org.lsposed.ng.api82.LegacyModuleLoader");
                if (bridge != null) {
                    bridge.loadModules(cl82, st.isSystemServer, st.processName, st.api82Modules);
                    ACTIVE_BRIDGES.add(bridge);
                }
            }

            IpcBridge.sendLog(4, "LSPosed-NG",
                    "Modules loaded in " + st.processName + " (activeBridges=" + ACTIVE_BRIDGES.size() + ")");
        }
    }

    /**
     * Creates an anonymous InMemoryDexClassLoader for a module with full native library search path
     * covering both extracted (`<apkDir>/lib/arm64`) and uncompressed in-APK (`<apk>!/lib/arm64-v8a`) libs.
     */
    public static ClassLoader createModuleClassLoader(ByteBuffer[] dexBuffers, String apkPath, ClassLoader parent) {
        String libPath = buildNativeLibraryPath(apkPath);
        if (dexBuffers != null && dexBuffers.length > 0) {
            List<ByteBuffer> valid = new ArrayList<>();
            for (ByteBuffer b : dexBuffers) {
                if (b != null && b.remaining() > 0) valid.add(b);
            }
            if (!valid.isEmpty()) {
                ClassLoader cl = buildInMemoryCl(valid.toArray(new ByteBuffer[0]), libPath, parent);
                HookBridge.trustClassLoader(cl);
                return cl;
            }
        }
        if (apkPath != null && !apkPath.isEmpty()) {
            try (ZipFile zf = new ZipFile(apkPath)) {
                List<String> dexNames = new ArrayList<>();
                Enumeration<? extends ZipEntry> entries = zf.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    String name = e.getName();
                    if (!e.isDirectory() && name.startsWith("classes") && name.endsWith(".dex") && !name.contains("/")) {
                        dexNames.add(name);
                    }
                }
                Collections.sort(dexNames);
                if (!dexNames.isEmpty()) {
                    ByteBuffer[] bufs = new ByteBuffer[dexNames.size()];
                    byte[] tmp = new byte[32768];
                    for (int i = 0; i < dexNames.size(); i++) {
                        ZipEntry e = zf.getEntry(dexNames.get(i));
                        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.max(4096, e.getSize()));
                        try (InputStream is = zf.getInputStream(e)) {
                            int n;
                            while ((n = is.read(tmp)) > 0) baos.write(tmp, 0, n);
                        }
                        bufs[i] = ByteBuffer.wrap(baos.toByteArray());
                    }
                    ClassLoader cl = buildInMemoryCl(bufs, libPath, parent);
                    HookBridge.trustClassLoader(cl);
                    return cl;
                }
            } catch (Throwable t) {
                IpcBridge.sendLog(5, "LSPosed-NG", "ZipFile in-memory DEX fallback for " + apkPath + ": " + t);
            }
        }
        ClassLoader pcl = new PathClassLoader(apkPath != null ? apkPath : "", libPath, parent);
        HookBridge.trustClassLoader(pcl);
        return pcl;
    }

    private static String buildNativeLibraryPath(String apkPath) {
        if (apkPath == null || apkPath.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        int slash = apkPath.lastIndexOf('/');
        if (slash > 0) {
            String dir = apkPath.substring(0, slash);
            sb.append(dir).append("/lib/arm64:");
            sb.append(dir).append("/lib/arm64-v8a:");
            sb.append(dir).append("/lib/arm:");
        }
        sb.append(apkPath).append("!/lib/arm64-v8a:");
        sb.append(apkPath).append("!/lib/armeabi-v7a");
        return sb.toString();
    }

    private static ClassLoader buildInMemoryCl(ByteBuffer[] dexBuffers, String libPath, ClassLoader parent) {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            return new InMemoryDexClassLoader(dexBuffers, libPath, parent);
        }
        return new InMemoryDexClassLoader(dexBuffers, parent);
    }

    private static ApiLayerBridge instantiateBridge(ClassLoader cl, String className) {
        try {
            Class<?> cls = cl.loadClass(className);
            return (ApiLayerBridge) cls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "Failed to load API bridge " + className + ":\n" + Log.getStackTraceString(t));
            return null;
        }
    }

    private static void installSystemServerHook() {
        try {
            Class<?> ss = Class.forName("com.android.server.SystemServer");
            Method target = null;
            for (Method m : ss.getDeclaredMethods()) {
                if ("startBootstrapServices".equals(m.getName())) {
                    target = m;
                    break;
                }
            }
            if (target != null) {
                HookBridge.registerHook(target, "lspd-ng:system-server", Integer.MAX_VALUE,
                        HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                            ensureModulesLoaded();
                            dispatchSystemServer(ss.getClassLoader());
                            return chain.proceed();
                        });
                return;
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "SystemServer hook fallback: " + t);
        }
        ensureModulesLoaded();
        dispatchSystemServer(ClassLoader.getSystemClassLoader());
    }

    private static void dispatchSystemServer(ClassLoader fallback) {
        if (sSystemServerDispatched) return;
        sSystemServerDispatched = true;
        ClassLoader sysCl = Thread.currentThread().getContextClassLoader();
        if (sysCl == null) sysCl = fallback;
        IpcBridge.sendLog(4, "LSPosed-NG", "Dispatching onSystemServerStarting to " + ACTIVE_BRIDGES.size() + " bridges");
        for (ApiLayerBridge b : ACTIVE_BRIDGES) {
            b.onSystemServerStarting(sysCl);
        }
    }

    private static void installAppBootstrapHooks() {
        // 1. Hook ActivityThread.handleBindApplication so modules load AFTER ActivityThread & MainLooper exist
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            for (Method m : atCls.getDeclaredMethods()) {
                if ("handleBindApplication".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:bind-app", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                ensureModulesLoaded();
                                return chain.proceed();
                            });
                    break;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "ActivityThread.handleBindApplication hook skipped: " + t);
        }

        // 2. Hook LoadedApk.createOrUpdateClassLoaderLocked to dispatch onPackageLoaded / onPackageReady / handleLoadPackage
        try {
            Class<?> loadedApkCls = Class.forName("android.app.LoadedApk");
            for (Method m : loadedApkCls.getDeclaredMethods()) {
                if ("createOrUpdateClassLoaderLocked".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:loaded-apk", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object res = chain.proceed();
                                ensureModulesLoaded();
                                Object loadedApk = chain.getThisObject();
                                if (loadedApk != null) {
                                    dispatchLoadedApk(loadedApkCls, loadedApk);
                                }
                                return res;
                            });
                    break;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "Failed to install LoadedApk hook: " + t);
        }
    }

    private static void dispatchLoadedApk(Class<?> loadedApkCls, Object loadedApk) {
        try {
            java.lang.reflect.Field pkgField = loadedApkCls.getDeclaredField("mPackageName");
            pkgField.setAccessible(true);
            String pkg = (String) pkgField.get(loadedApk);

            java.lang.reflect.Field clField = loadedApkCls.getDeclaredField("mClassLoader");
            clField.setAccessible(true);
            ClassLoader cl = (ClassLoader) clField.get(loadedApk);
            if (pkg == null || cl == null) return;

            String dedupKey = pkg + "@" + System.identityHashCode(cl);
            if (!DISPATCHED_KEYS.add(dedupKey)) return;

            java.lang.reflect.Field aiField = loadedApkCls.getDeclaredField("mApplicationInfo");
            aiField.setAccessible(true);
            ApplicationInfo ai = (ApplicationInfo) aiField.get(loadedApk);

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

            IpcBridge.sendLog(4, "LSPosed-NG", "Dispatching package " + pkg + " (first=" + isFirst + ", bridges=" + ACTIVE_BRIDGES.size() + ")");
            for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                b.onPackageLoaded(pkg, ai, defaultCl, isFirst);
                b.onPackageReady(pkg, ai, cl, factory, isFirst);
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "dispatchLoadedApk error:\n" + Log.getStackTraceString(t));
        }
    }
}
