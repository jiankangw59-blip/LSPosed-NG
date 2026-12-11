package org.lsposed.ng.core;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.util.Log;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Minimal core bootstrapper (`framework-core.dex`).
 *
 * Two-phase architecture (zero GC-flip deadlock on Android 15/16/17):
 *   Phase 1 (`arm`, inside Zygote postServerSpecialize / postAppSpecialize):
 *     Installs ONLY lightweight BOOTCLASSPATH hooks (`RuntimeInit.findStaticMain`
 *     for system_server, or `ActivityThread.handleBindApplication` + `LoadedApk` for apps).
 *   Phase 2 (`ensureModulesLoaded` -> `nativeConsumePayload` -> `loadPayload`):
 *     Runs AFTER ART GC daemons, Binder, `services.jar`, and `ActivityThread` are alive.
 */
public final class Bootstrap {
    public static final int FLAG_NEED_API_82 = 1 << 0;
    public static final int FLAG_NEED_API_102 = 1 << 1;
    public static final int FLAG_HOOK_DEBUG = 1 << 2;
    public static final int FLAG_VERBOSE_LOG = 1 << 3;
    public static final int FLAG_ENABLE_RES_HOOK = 1 << 4;
    public static final int FLAG_NEED_API_100 = 1 << 5;
    public static final int FLAG_IS_SELF_MODULE = 1 << 6;
    public static final int FLAG_IS_PARASITIC_HOST = 1 << 7;

    public static final class ModuleSpec {
        public final String packageName;
        public final String apkPath;
        public final String[] initClasses;
        public final String nativeLibs;
        public final int apiVersion;
        public final int modFlags;
        public final ByteBuffer[] dexBuffers;

        public ModuleSpec(String packageName,
                          String apkPath,
                          String initList,
                          String nativeLibs,
                          int packedApiAndFlags,
                          ByteBuffer[] dexBuffers) {
            this.packageName = packageName;
            this.apkPath = apkPath;
            this.nativeLibs = nativeLibs != null ? nativeLibs : "";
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
    private static final Set<String> DISPATCHED_READY_KEYS = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> DISPATCHED_LOADED_KEYS = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile ClassLoader sCoreClassLoader = null;
    private static volatile String sTargetPackage = "";
    private static volatile boolean sIsSelfModule = false;
    private static volatile boolean sIsParasiticHost = false;
    private static volatile boolean sModulesLoaded = false;
    private static volatile boolean sFirstPackageDispatched = false;
    private static volatile boolean sSystemServerHooked = false;
    private static volatile boolean sSystemServerDispatched = false;

    private static native void nativeConsumePayload(ClassLoader coreClassLoader);

    public static void arm(ClassLoader coreClassLoader,
                           int apiFlags,
                           boolean isSystemServer,
                           String packageName,
                           String processName,
                           int bridgeTxCode,
                           int bridgeTokenSeed) {
        sCoreClassLoader = coreClassLoader;
        sTargetPackage = packageName != null ? packageName : "";
        sIsSelfModule = (apiFlags & FLAG_IS_SELF_MODULE) != 0;
        sIsParasiticHost = (apiFlags & FLAG_IS_PARASITIC_HOST) != 0;
        BridgeHub.configure(bridgeTxCode, bridgeTokenSeed);
        IpcBridge.setProcessInfo(processName, isSystemServer);
        HookBridge.setHookDebug((apiFlags & FLAG_HOOK_DEBUG) != 0);

        if (sIsSelfModule) {
            SelfXposedService.installContextModeHook();
        }
        if (sIsParasiticHost) {
            PrebuiltMethodsDeopter.deoptBootMethods();
            ParasiticClientHooker.arm();
            return;
        }
        if (isSystemServer) {
            installSystemServerEntryHook();
        } else {
            installAppBootstrapHooks();
        }
    }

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
                                   String[] modNatives,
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
            String nativeLibs = (modNatives != null && i < modNatives.length) ? modNatives[i] : "";
            ModuleSpec spec = new ModuleSpec(
                    modPkgs[i],
                    modApks[i],
                    modInits[i],
                    nativeLibs,
                    modApis[i],
                    modDexBuffers != null && i < modDexBuffers.length ? modDexBuffers[i] : null);

            // Pure native_init.list module (no java_init.list): load directly via native dlopen
            if (spec.initClasses.length == 0) {
                if (!spec.nativeLibs.isEmpty()) {
                    try {
                        HookBridge.nativeLoadNativeInit(spec.apkPath, spec.nativeLibs);
                    } catch (Throwable t) {
                        IpcBridge.sendLog(5, "LSPosed-NG",
                                "pure native_init load failed for " + spec.packageName + ": " + t);
                    }
                }
                continue;
            }
            if (spec.apiVersion >= 101) {
                api102Modules.add(spec);
            } else if (spec.apiVersion == 100) {
                api100Modules.add(spec);
            } else {
                api82Modules.add(spec);
            }
        }

        // Mount shared Legacy API 82 base layer (de.robv.android.xposed.* — zero class collisions
        // with io.github.libxposed.api.*) so hybrid API 100/101/102 modules can call XposedBridge /
        // XposedHelpers identically to official LSPosed v2.2.2!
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

        if (!ACTIVE_BRIDGES.isEmpty()) {
            IpcBridge.sendLog(4, "LSPosed-NG",
                    "Modules loaded in " + processName
                            + " (bridges=" + ACTIVE_BRIDGES.size()
                            + ", api102=" + api102Modules.size()
                            + ", api100=" + api100Modules.size()
                            + ", api82=" + api82Modules.size() + ")");
        }
    }

    private static void ensureModulesLoaded() {
        if (sModulesLoaded) return;
        synchronized (LOAD_LOCK) {
            if (sModulesLoaded) return;
            sModulesLoaded = true;
            // Official LSPosed parity: deoptimize AOT-inlined boot-image methods
            // (LoadedApk.makeApplicationInner, Instrumentation.newApplication, etc.)
            // BEFORE handleBindApplication creates the Application instance!
            PrebuiltMethodsDeopter.deoptBootMethods();
            installDexFileTrustHooks();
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

    private static volatile boolean sDexTrustHooked = false;

    /**
     * Exact parity with official LSPosed (`Ln2` + `Lw`): mark dynamically opened DEX cookies
     * trusted so module-loaded DEX files (DexKit, dynamic plugins) bypass hidden-API checks.
     */
    private static void installDexFileTrustHooks() {
        if (sDexTrustHooked) return;
        sDexTrustHooked = true;
        try {
            Class<?> dexFileCls = Class.forName("dalvik.system.DexFile");
            for (Method m : dexFileCls.getDeclaredMethods()) {
                String name = m.getName();
                if ("openDexFile".equals(name) || "openInMemoryDexFile".equals(name)
                        || "openInMemoryDexFiles".equals(name)) {
                    HookBridge.registerHook(m, "lspd-ng:dex-trust:" + name, Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object cookie = chain.proceed();
                                if (cookie != null) {
                                    ClassLoader callerCl = null;
                                    Object[] args = chain.getArgsArray();
                                    for (Object a : args) {
                                        if (a instanceof ClassLoader) {
                                            callerCl = (ClassLoader) a;
                                            break;
                                        }
                                    }
                                    if (callerCl != null && isModuleClassLoader(callerCl)) {
                                        HookBridge.setTrusted(cookie);
                                    }
                                }
                                return cookie;
                            });
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isModuleClassLoader(ClassLoader cl) {
        ClassLoader coreCl = sCoreClassLoader;
        if (coreCl == null) return false;
        ClassLoader cur = cl;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur == coreCl) return true;
            cur = cur.getParent();
        }
        return false;
    }

    // Pinned 4 KiB read-only page-cache mappings of loaded module base.apk files so
    // `/proc/self/maps` always exposes the real `/data/app/.../<mod>/base.apk` path
    // even when ART only mmaps precompiled `oat/arm64/base.vdex` (required by native
    // anti-tamper modules like `me.feimeng.vip`'s `libfreemoe-sec.so`), with zero dirty RAM
    // and zero LSPosed/Xposed string footprint!
    private static final CopyOnWriteArrayList<java.nio.MappedByteBuffer> PINNED_APK_MAPS =
            new CopyOnWriteArrayList<>();

    private static void pinApkInMaps(File apkFile) {
        if (apkFile == null || !apkFile.isFile()) return;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(apkFile, "r");
             java.nio.channels.FileChannel ch = raf.getChannel()) {
            long mapLen = Math.min(ch.size(), 4096L);
            if (mapLen > 0) {
                PINNED_APK_MAPS.add(ch.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, mapLen));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Creates a module ClassLoader matching official LSPosed's `LspModuleClassLoader`:
     *   1. Prefers `PathClassLoader(apkPath, libPath, parent)` whenever `apkPath` is readable,
     *      preserving real `base.apk` path (required by native anti-tamper libs like `libfreemoe-sec.so`
     *      and `libastraflow_verify.so`) AND full `ClassLoader.getResource()` / `getResourceAsStream()` support!
     *   2. Pins a 4 KiB read-only mapping of `base.apk` so `/proc/self/maps` always reflects it.
     *   3. Falls back to `InMemoryDexClassLoader` only if `apkPath` is unreadable.
     */
    public static ClassLoader createModuleClassLoader(ByteBuffer[] dexBuffers, String apkPath, ClassLoader parent) {
        String libPath = buildNativeLibraryPath(apkPath);
        if (apkPath != null && !apkPath.isEmpty()) {
            File apkFile = new File(apkPath);
            if (apkFile.isFile() && apkFile.canRead()) {
                pinApkInMaps(apkFile);
                try {
                    ClassLoader pcl = new PathClassLoader(apkPath, libPath, parent);
                    HookBridge.trustClassLoader(pcl);
                    return pcl;
                } catch (Throwable t) {
                    IpcBridge.sendLog(5, "LSPosed-NG", "PathClassLoader fallback for " + apkPath + ": " + t);
                }
            }
        }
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
        ClassLoader pcl = new PathClassLoader(apkPath != null ? apkPath : "", libPath, parent);
        HookBridge.trustClassLoader(pcl);
        return pcl;
    }

    /**
     * Load `META-INF/xposed/native_init.list` libraries THROUGH the module's OWN `ClassLoader`
     * (`Runtime.loadLibrary0(modCl, callerClass, shortName)`) so `native_init` and Java
     * `System.loadLibrary()` share the EXACT single `soinfo` instance inside the module's
     * Android linker namespace (1:1 parity with official LSPosed — prevents duplicate `.so`
     * mappings & split native state!).
     *
     * CRITICAL ART INVARIANT: `callerClass` MUST be a non-null class already defined by `modCl`
     * so ART has initialized `modCl`'s `ClassTable` & `class_loader_allocator` before
     * `JavaVMExt::LoadNativeLibrary` runs!
     */
    public static void loadNativeInitForClassLoader(ClassLoader modCl,
                                                    Class<?> callerClass,
                                                    String apkPath,
                                                    String nativeLibs) {
        if (nativeLibs == null || nativeLibs.isEmpty()) return;
        String[] lines = nativeLibs.split("[\r\n]+");
        boolean canUseRuntimeLoad = (modCl != null && callerClass != null && callerClass.getClassLoader() == modCl);
        for (String raw : lines) {
            String libName = raw.trim();
            if (libName.isEmpty() || libName.startsWith("#")) continue;
            boolean loadedViaCl = false;
            if (canUseRuntimeLoad) {
                String shortName = libName;
                if (shortName.startsWith("lib") && shortName.endsWith(".so") && shortName.length() > 6) {
                    shortName = shortName.substring(3, shortName.length() - 3);
                }
                try {
                    HookBridge.nativeBeginCaptureNativeInit(libName);
                    boolean invoked = false;
                    // Prefer Runtime.loadLibrary0 (exact Android System.loadLibrary path in modCl's linker ns):
                    // Android 10-17: loadLibrary0(ClassLoader, Class<?>, String)
                    // Android 9:     loadLibrary0(ClassLoader, String)
                    try {
                        Method loadLib0 = Runtime.class.getDeclaredMethod(
                                "loadLibrary0", ClassLoader.class, Class.class, String.class);
                        loadLib0.setAccessible(true);
                        loadLib0.invoke(Runtime.getRuntime(), modCl, callerClass, shortName);
                        invoked = true;
                    } catch (NoSuchMethodException ignored) {
                        try {
                            Method loadLib0 = Runtime.class.getDeclaredMethod(
                                    "loadLibrary0", ClassLoader.class, String.class);
                            loadLib0.setAccessible(true);
                            loadLib0.invoke(Runtime.getRuntime(), modCl, shortName);
                            invoked = true;
                        } catch (NoSuchMethodException ignored2) {
                        }
                    }
                    // Fallback: Runtime.nativeLoad(fullPath, modCl, callerClass)
                    if (!invoked && modCl instanceof dalvik.system.BaseDexClassLoader) {
                        String fullPath = ((dalvik.system.BaseDexClassLoader) modCl).findLibrary(shortName);
                        if (fullPath != null && !fullPath.isEmpty()) {
                            try {
                                Method nativeLoad = Runtime.class.getDeclaredMethod(
                                        "nativeLoad", String.class, ClassLoader.class, Class.class);
                                nativeLoad.setAccessible(true);
                                nativeLoad.invoke(null, fullPath, modCl, callerClass);
                                invoked = true;
                            } catch (NoSuchMethodException ignored) {
                                Method nativeLoad = Runtime.class.getDeclaredMethod(
                                        "nativeLoad", String.class, ClassLoader.class);
                                nativeLoad.setAccessible(true);
                                nativeLoad.invoke(null, fullPath, modCl);
                                invoked = true;
                            }
                        }
                    }
                    if (invoked) {
                        loadedViaCl = HookBridge.nativeFinishCaptureNativeInit(libName);
                    } else {
                        HookBridge.nativeFinishCaptureNativeInit(libName);
                    }
                } catch (Throwable t) {
                    HookBridge.nativeFinishCaptureNativeInit(libName);
                    IpcBridge.sendLog(5, "LSPosed-NG",
                            "ClassLoader native_init load fallback for " + libName + ": " + t);
                }
            }
            if (!loadedViaCl) {
                HookBridge.nativeLoadNativeInit(apkPath, libName);
            }
        }
    }

    /**
     * Resolve the REAL `ApplicationInfo` of an installed module via `ActivityThread.getPackageManager()`
     * (preserving real `uid`, `metaData`, `targetSdkVersion`, `splitSourceDirs`, `nativeLibraryDir`).
     */
    public static ApplicationInfo resolveModuleApplicationInfo(String modulePackage, String apkPath) {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method getPm = atCls.getDeclaredMethod("getPackageManager");
            Object ipm = getPm.invoke(null);
            if (ipm != null) {
                int userId = android.os.Process.myUid() / 100000;
                // Try Android 13+ (long flags) then legacy (int flags)
                try {
                    Method m = ipm.getClass().getMethod("getApplicationInfo", String.class, long.class, int.class);
                    ApplicationInfo ai = (ApplicationInfo) m.invoke(ipm, modulePackage, (long) PackageManager.GET_META_DATA, userId);
                    if (ai != null) return ai;
                } catch (NoSuchMethodException ignored) {
                }
                try {
                    Method m = ipm.getClass().getMethod("getApplicationInfo", String.class, int.class, int.class);
                    ApplicationInfo ai = (ApplicationInfo) m.invoke(ipm, modulePackage, PackageManager.GET_META_DATA, userId);
                    if (ai != null) return ai;
                } catch (NoSuchMethodException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = modulePackage;
        ai.sourceDir = apkPath != null ? apkPath : "";
        ai.publicSourceDir = ai.sourceDir;
        ai.dataDir = "/data/user/0/" + modulePackage;
        ai.deviceProtectedDataDir = "/data/user_de/0/" + modulePackage;
        ai.enabled = true;
        ai.flags = ApplicationInfo.FLAG_HAS_CODE;
        ai.targetSdkVersion = 34;
        if (apkPath != null) {
            int idx = apkPath.lastIndexOf('/');
            if (idx > 0) {
                ai.nativeLibraryDir = apkPath.substring(0, idx) + "/lib/arm64";
            }
        }
        return ai;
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
            // Install BridgeHub & ParasiticManagerHost inside system_server
            BridgeHub.installInSystemServer(sysCl);
            ParasiticManagerHost.install(sysCl);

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
        if (!ACTIVE_BRIDGES.isEmpty()) {
            IpcBridge.sendLog(4, "LSPosed-NG", "Dispatching onSystemServerStarting to " + ACTIVE_BRIDGES.size() + " bridges");
            for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                b.onSystemServerStarting(sysCl);
            }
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
                if ("createAppFactory".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:loaded-apk-factory", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                ensureModulesLoaded();
                                Object loadedApk = chain.getThisObject();
                                if (loadedApk != null) {
                                    dispatchPackageLoadedOnly(loadedApkCls, loadedApk);
                                }
                                return chain.proceed();
                            });
                } else if ("createOrUpdateClassLoaderLocked".equals(m.getName())) {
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
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "Failed to install LoadedApk hook: " + t);
        }
    }

    private static boolean shouldSkipLoadedApk(Class<?> loadedApkCls, Object loadedApk, String pkg) {
        if (pkg == null || pkg.isEmpty() || "android".equals(pkg)) return true;
        try {
            java.lang.reflect.Field incField = loadedApkCls.getDeclaredField("mIncludeCode");
            incField.setAccessible(true);
            if (!incField.getBoolean(loadedApk)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void dispatchPackageLoadedOnly(Class<?> loadedApkCls, Object loadedApk) {
        try {
            java.lang.reflect.Field pkgField = loadedApkCls.getDeclaredField("mPackageName");
            pkgField.setAccessible(true);
            String pkg = (String) pkgField.get(loadedApk);
            if (shouldSkipLoadedApk(loadedApkCls, loadedApk, pkg)) return;

            ClassLoader defaultCl = null;
            try {
                java.lang.reflect.Field dclField = loadedApkCls.getDeclaredField("mDefaultClassLoader");
                dclField.setAccessible(true);
                defaultCl = (ClassLoader) dclField.get(loadedApk);
            } catch (NoSuchFieldException ignored) {
            }
            if (defaultCl == null) {
                java.lang.reflect.Field clField = loadedApkCls.getDeclaredField("mClassLoader");
                clField.setAccessible(true);
                defaultCl = (ClassLoader) clField.get(loadedApk);
            }
            if (defaultCl == null) return;

            String key = pkg + "@" + System.identityHashCode(loadedApk);
            if (!DISPATCHED_LOADED_KEYS.add(key)) return;

            java.lang.reflect.Field aiField = loadedApkCls.getDeclaredField("mApplicationInfo");
            aiField.setAccessible(true);
            ApplicationInfo ai = (ApplicationInfo) aiField.get(loadedApk);

            boolean isFirst = !sFirstPackageDispatched
                    && (sTargetPackage.isEmpty() || pkg.equals(sTargetPackage));
            if (ACTIVE_BRIDGES.isEmpty()) return;
            for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                b.onPackageLoaded(pkg, ai, defaultCl, isFirst);
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "dispatchPackageLoadedOnly error:\n" + Log.getStackTraceString(t));
        }
    }

    private static void dispatchLoadedApk(Class<?> loadedApkCls, Object loadedApk) {
        try {
            java.lang.reflect.Field pkgField = loadedApkCls.getDeclaredField("mPackageName");
            pkgField.setAccessible(true);
            String pkg = (String) pkgField.get(loadedApk);
            if (shouldSkipLoadedApk(loadedApkCls, loadedApk, pkg)) return;

            java.lang.reflect.Field clField = loadedApkCls.getDeclaredField("mClassLoader");
            clField.setAccessible(true);
            ClassLoader cl = (ClassLoader) clField.get(loadedApk);
            if (cl == null) return;

            String dedupKey = pkg + "@" + System.identityHashCode(cl);
            if (!DISPATCHED_READY_KEYS.add(dedupKey)) return;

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

            boolean isFirst = !sFirstPackageDispatched
                    && (sTargetPackage.isEmpty() || pkg.equals(sTargetPackage));
            if (isFirst) {
                sFirstPackageDispatched = true;
            }

            if (sIsSelfModule && pkg.equals(sTargetPackage)) {
                SelfXposedService.deliverIfPresent(cl, pkg);
            }

            if (ACTIVE_BRIDGES.isEmpty()) return;
            String loadedKey = pkg + "@" + System.identityHashCode(loadedApk);
            boolean needLoadedFallback = DISPATCHED_LOADED_KEYS.add(loadedKey);
            IpcBridge.sendLog(4, "LSPosed-NG", "Dispatching package " + pkg + " (first=" + isFirst + ", bridges=" + ACTIVE_BRIDGES.size() + ")");
            for (ApiLayerBridge b : ACTIVE_BRIDGES) {
                if (needLoadedFallback) {
                    b.onPackageLoaded(pkg, ai, defaultCl, isFirst);
                }
                b.onPackageReady(pkg, ai, cl, factory, isFirst);
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "dispatchLoadedApk error:\n" + Log.getStackTraceString(t));
        }
    }
}
