package org.lsposed.ng.core;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Minimal core bootstrapper (`framework-core.dex`).
 * Dynamically mounts ONLY the API layers actually required by the scoped modules
 * inside isolated child `InMemoryDexClassLoader`s so API 82, API 100, API 101, and API 102
 * can all coexist cleanly in the same target process without class collisions!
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
                            ByteBuffer[] modBuffers) {
        IpcBridge.setProcessName(processName);
        HookBridge.setHookDebug((apiFlags & FLAG_HOOK_DEBUG) != 0);

        List<ModuleSpec> api102Modules = new ArrayList<>();
        List<ModuleSpec> api100Modules = new ArrayList<>();
        List<ModuleSpec> api82Modules = new ArrayList<>();

        int count = modPkgs != null ? modPkgs.length : 0;
        for (int i = 0; i < count; i++) {
            ModuleSpec spec = new ModuleSpec(
                    modPkgs[i],
                    modApks[i],
                    modInits[i],
                    modApis[i],
                    modBuffers != null ? modBuffers[i] : null);
            if (spec.apiVersion >= 101) {
                api102Modules.add(spec);
            } else if (spec.apiVersion == 100) {
                api100Modules.add(spec);
            } else {
                api82Modules.add(spec);
            }
        }

        // Isolated child ClassLoader for Modern API 101 & 102
        if ((apiFlags & FLAG_NEED_API_102) != 0 && api102Dex != null && !api102Modules.isEmpty()) {
            ClassLoader cl102 = new InMemoryDexClassLoader(api102Dex, coreClassLoader);
            ApiLayerBridge bridge = instantiateBridge(cl102, "org.lsposed.ng.api102.ModernModuleLoader");
            if (bridge != null) {
                bridge.loadModules(cl102, isSystemServer, processName, api102Modules);
                ACTIVE_BRIDGES.add(bridge);
            }
        }

        // Isolated child ClassLoader for Modern API 100 (coexists cleanly with API 101/102!)
        if ((apiFlags & FLAG_NEED_API_100) != 0 && api100Dex != null && !api100Modules.isEmpty()) {
            ClassLoader cl100 = new InMemoryDexClassLoader(api100Dex, coreClassLoader);
            ApiLayerBridge bridge = instantiateBridge(cl100, "org.lsposed.ng.api100.Api100ModuleLoader");
            if (bridge != null) {
                bridge.loadModules(cl100, isSystemServer, processName, api100Modules);
                ACTIVE_BRIDGES.add(bridge);
            }
        }

        // Isolated child ClassLoader for Legacy API 82
        if ((apiFlags & FLAG_NEED_API_82) != 0 && api82Dex != null && !api82Modules.isEmpty()) {
            ClassLoader cl82 = new InMemoryDexClassLoader(api82Dex, coreClassLoader);
            ApiLayerBridge bridge = instantiateBridge(cl82, "org.lsposed.ng.api82.LegacyModuleLoader");
            if (bridge != null) {
                bridge.loadModules(cl82, isSystemServer, processName, api82Modules);
                ACTIVE_BRIDGES.add(bridge);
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
        IpcBridge.sendLog(4, "LSPosed-NG",
                "Bootstrap ready in " + processName + " (bridges=" + ACTIVE_BRIDGES.size()
                        + ", api102=" + api102Modules.size()
                        + ", api100=" + api100Modules.size()
                        + ", api82=" + api82Modules.size() + ")");
    }

    /**
     * Creates an anonymous InMemoryDexClassLoader for a module APK ByteBuffer.
     * Supports both raw DEX buffers and multi-dex APK ZIP archives (extracting all classes*.dex
     * in memory without touching disk!) while preserving native library search paths.
     */
    public static ClassLoader createModuleClassLoader(ByteBuffer apkBuffer, String apkPath, ClassLoader parent) {
        String libPath = (apkPath != null && !apkPath.isEmpty())
                ? (apkPath + "!/lib/arm64-v8a:" + apkPath + "!/lib/armeabi-v7a")
                : null;
        if (apkBuffer != null && apkBuffer.remaining() >= 4) {
            ByteBuffer dup = apkBuffer.duplicate();
            byte b0 = dup.get(0);
            byte b1 = dup.get(1);
            byte b2 = dup.get(2);
            byte b3 = dup.get(3);
            // Raw DEX magic: "dex\n"
            if (b0 == 'd' && b1 == 'e' && b2 == 'x' && b3 == '\n') {
                return buildInMemoryCl(new ByteBuffer[]{dup}, libPath, parent);
            }
            // APK / ZIP magic: "PK\x03\x04"
            if (b0 == 'P' && b1 == 'K' && b2 == 0x03 && b3 == 0x04) {
                try {
                    byte[] zipBytes = new byte[dup.remaining()];
                    dup.get(zipBytes);
                    List<ByteBuffer> dexList = new ArrayList<>();
                    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                        ZipEntry entry;
                        byte[] chunk = new byte[16384];
                        while ((entry = zis.getNextEntry()) != null) {
                            String name = entry.getName();
                            if (!entry.isDirectory() && name.startsWith("classes") && name.endsWith(".dex")
                                    && !name.contains("/")) {
                                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                                int n;
                                while ((n = zis.read(chunk)) > 0) {
                                    baos.write(chunk, 0, n);
                                }
                                dexList.add(ByteBuffer.wrap(baos.toByteArray()));
                            }
                            zis.closeEntry();
                        }
                    }
                    if (!dexList.isEmpty()) {
                        return buildInMemoryCl(dexList.toArray(new ByteBuffer[0]), libPath, parent);
                    }
                } catch (Throwable t) {
                    IpcBridge.sendLog(5, "LSPosed-NG",
                            "In-memory APK DEX extraction fallback for " + apkPath + ": " + t);
                }
            }
        }
        return new PathClassLoader(apkPath != null ? apkPath : "", libPath, parent);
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
