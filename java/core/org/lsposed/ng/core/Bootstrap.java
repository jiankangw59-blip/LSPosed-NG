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
 *
 * Two-phase architecture (zero GC-flip deadlock on Android 15/16/17):
 *   Phase 1 (`arm`, inside Zygote postServerSpecialize / postAppSpecialize):
 *     Installs ONLY a single lightweight BOOTCLASSPATH hook (`RuntimeInit.findStaticMain`
 *     for system_server, or `ActivityThread.handleBindApplication` + `LoadedApk` for apps).
 *     Performs ZERO module/prefs Java allocations while ART HeapTaskDaemon is stopped!
 *   Phase 2 (`ensureModulesLoaded` -> `nativeConsumePayload` -> `loadPayload`):
 *     Runs AFTER ART GC daemons, Binder, `services.jar` (system_server), and `ActivityThread`
 *     are fully initialized; parses modules & preloaded prefs, mounts ONLY required API layers
 *     (82 / 100 / 101-102) in isolated child ClassLoaders, and dispatches lifecycle callbacks.
 */
public final class Bootstrap {
    public static final int FLAG_NEED_API_82 = 1 << 0;
    public static final int FLAG_NEED_API_102 = 1 << 1;
    public static final int FLAG_HOOK_DEBUG = 1 << 2;
    public static final int FLAG_VERBOSE_LOG = 1 << 3;
    public static final int FLAG_NEED_API_100 = 1 << 5;
    public static final int FLAG_IS_SELF_MODULE = 1 << 6;

    public static final class ModuleSpec {
        public final String packageName;
        public final String apkPath;
        public final String[] initClasses;
        public final int apiVersion;
        public final int modFlags;
        public final ByteBuffer[] dexBuffers;

        public ModuleSpec(String packageName, String apkPath, String initList, int packedApiAndFlags, ByteBuffer[] dexBuffers) {
            this.packageName = packageName;
            this.apkPath = apkPath;
            this.apiVersion = packedApiAndFlags & 0xFFFF;
            this.modFlags = (packedApiAndFlags >>> 16) & 0xFFFF;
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

    private static final Object LOAD_LOCK = new Object();
    private static final List<ApiLayerBridge> ACTIVE_BRIDGES = new ArrayList<>();
    private static final Set<String> DISPATCHED_KEYS = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile ClassLoader sCoreClassLoader = null;
    private static volatile String sTargetPackage = "";
    private static volatile boolean sIsSelfModule = false;
    private static volatile boolean sModulesLoaded = false;
    private static volatile boolean sFirstPackageDispatched = false;
    private static volatile boolean sSystemServerHooked = false;
    private static volatile boolean sSystemServerDispatched = false;

    private static native void nativeConsumePayload(ClassLoader coreClassLoader);

    /**
     * Phase 1: Lightweight arming inside Zygote postServerSpecialize / postAppSpecialize.
     * Does ZERO module/pref parsing so ART GC flip never triggers before HeapTaskDaemon starts.
     */
    public static void arm(ClassLoader coreClassLoader,
                           int apiFlags,
                           boolean isSystemServer,
                           String packageName,
                           String processName) {
        sCoreClassLoader = coreClassLoader;
        sTargetPackage = packageName != null ? packageName : "";
        sIsSelfModule = (apiFlags & FLAG_IS_SELF_MODULE) != 0;
        IpcBridge.setProcessName(processName);
        HookBridge.setHookDebug((apiFlags & FLAG_HOOK_DEBUG) != 0);

        if (sIsSelfModule) {
            SelfXposedService.installContextModeHook();
        }
        if (isSystemServer) {
            installSystemServerEntryHook();
        } else {
            installAppBootstrapHooks();
        }
    }

    /**
     * Phase 2: Invoked by `nativeConsumePayload` after ART daemons & runtime are fully alive.
     */
    public static void loadPayload(ClassLoader coreClassLoader,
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

        // Mount shared Legacy API 82 base layer (de.robv.android.xposed.* — zero class collisions
        // with io.github.libxposed.api.*) so hybrid API 100/101/102 modules (me.feimeng.vip, ShortX,
        // YukiHookAPI) can ALSO call XposedBridge / XposedHelpers identically to LSPosed v2.2.2!
        ClassLoader sharedBaseCl = coreClassLoader;
        if (api82Dex != null) {
            ClassLoader cl82 = new InMemoryDexClassLoader(api82Dex, coreClassLoader);
            HookBridge.trustClassLoader(cl82);
            sharedBaseCl = cl82;
            if ((apiFlags & FLAG_NEED_API_82) != 0 && !api82Modules.isEmpty()) {
                ApiLayerBridge bridge = instantiateBridge(cl82, "org.lsposed.ng.api82.LegacyModuleLoader");
                if (bridge != null) {
                    bridge.loadModules(cl82, isSystemServer, processName, api82Modules);
                    ACTIVE_BRIDGES.add(bridge);
                }
            }
        }

        if ((apiFlags & FLAG_NEED_API_102) != 0 && api102Dex != null && !api102Modules.isEmpty()) {
            ClassLoader cl102 = new InMemoryDexClassLoader(api102Dex, sharedBaseCl);
            HookBridge.trustClassLoader(cl102);
            ApiLayerBridge bridge = instantiateBridge(cl102, "org.lsposed.ng.api102.ModernModuleLoader");
            if (bridge != null) {
                bridge.loadModules(cl102, isSystemServer, processName, api102Modules);
                ACTIVE_BRIDGES.add(bridge);
            }
        }

        if ((apiFlags & FLAG_NEED_API_100) != 0 && api100Dex != null && !api100Modules.isEmpty()) {
            ClassLoader cl100 = new InMemoryDexClassLoader(api100Dex, sharedBaseCl);
            HookBridge.trustClassLoader(cl100);
            ApiLayerBridge bridge = instantiateBridge(cl100, "org.lsposed.ng.api100.Api100ModuleLoader");
            if (bridge != null) {
                bridge.loadModules(cl100, isSystemServer, processName, api100Modules);
                ACTIVE_BRIDGES.add(bridge);
            }
        }

        IpcBridge.sendLog(4, "LSPosed-NG",
                "Modules loaded in " + processName
                        + " (bridges=" + ACTIVE_BRIDGES.size()
                        + ", api102=" + api102Modules.size()
                        + ", api100=" + api100Modules.size()
                        + ", api82=" + api82Modules.size() + ")");
    }

    private static void ensureModulesLoaded() {
        if (sModulesLoaded) return;
        synchronized (LOAD_LOCK) {
            if (sModulesLoaded) return;
            sModulesLoaded = true;
            ClassLoader cl = sCoreClassLoader;
            if (cl != null) {
                try {
                    nativeConsumePayload(cl);
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG",
                            "nativeConsumePayload failed:\n" + Log.getStackTraceString(t));
                }
            }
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

    /**
     * In postServerSpecialize, `services.jar` (`com.android.server.SystemServer`) is NOT loaded yet,
     * and ART GC daemons are NOT running yet. Hook `RuntimeInit.findStaticMain` (in BOOTCLASSPATH),
     * which fires AFTER `ZygoteInit.nativeZygoteInit()` with `classLoader = systemServerClassLoader`!
     */
    private static void installSystemServerEntryHook() {
        try {
            Class<?> rtInit = Class.forName("com.android.internal.os.RuntimeInit");
            for (Method m : rtInit.getDeclaredMethods()) {
                if ("findStaticMain".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:runtime-init", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object[] args = chain.getArgsArray();
                                if (!sSystemServerHooked && args.length >= 3
                                        && "com.android.server.SystemServer".equals(args[0])
                                        && args[2] instanceof ClassLoader) {
                                    sSystemServerHooked = true;
                                    hookStartBootstrapServices((ClassLoader) args[2]);
                                }
                                return chain.proceed();
                            });
                    return;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "Failed to hook RuntimeInit.findStaticMain: " + t);
        }
    }

    private static void hookStartBootstrapServices(ClassLoader sysCl) {
        try {
            Class<?> ss = sysCl.loadClass("com.android.server.SystemServer");
            for (Method m : ss.getDeclaredMethods()) {
                if ("startBootstrapServices".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:system-server", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                ensureModulesLoaded();
                                dispatchSystemServer(sysCl);
                                return chain.proceed();
                            });
                    IpcBridge.sendLog(4, "LSPosed-NG", "Armed SystemServer.startBootstrapServices hook");
                    return;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "hookStartBootstrapServices error:\n" + Log.getStackTraceString(t));
        }
    }

    private static void dispatchSystemServer(ClassLoader fallback) {
        if (sSystemServerDispatched) return;
        sSystemServerDispatched = true;
        ClassLoader sysCl = fallback != null ? fallback : Thread.currentThread().getContextClassLoader();
        if (sysCl == null) sysCl = ClassLoader.getSystemClassLoader();
        IpcBridge.sendLog(4, "LSPosed-NG", "Dispatching onSystemServerStarting to " + ACTIVE_BRIDGES.size() + " bridges");
        for (ApiLayerBridge b : ACTIVE_BRIDGES) {
            b.onSystemServerStarting(sysCl);
        }
    }

    private static void installAppBootstrapHooks() {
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

            if (sIsSelfModule && pkg.equals(sTargetPackage)) {
                SelfXposedService.deliverIfPresent(cl, pkg);
            }

            if (ACTIVE_BRIDGES.isEmpty()) return;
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
