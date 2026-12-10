package org.lsposed.ng.api102;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lsposed.ng.core.Bootstrap;
import org.lsposed.ng.core.IpcBridge;

/**
 * Loads Modern Xposed API 100-102 modules from anonymous memfd ByteBuffers
 * (falling back to PathClassLoader only if no memfd was attached) and dispatches
 * API 102 lifecycle callbacks.
 */
public final class ModernModuleLoader implements Bootstrap.ApiLayerBridge {
    private final List<XposedModule> loadedModules = new ArrayList<>();

    @Override
    public void loadModules(ClassLoader frameworkClassLoader,
                            boolean isSystemServer,
                            String processName,
                            List<Bootstrap.ModuleSpec> modules) {
        XposedModuleInterface.ModuleLoadedParam loadedParam =
                new XposedModuleInterface.ModuleLoadedParam() {
                    @Override public String getProcessName() { return processName; }
                    @Override public boolean isSystemServer() { return isSystemServer; }
                };

        for (Bootstrap.ModuleSpec spec : modules) {
            ClassLoader modCl;
            ModernXposedImpl impl;
            try {
                modCl = Bootstrap.createModuleClassLoader(
                        spec.dexBuffers, spec.apkPath, frameworkClassLoader);
                impl = new ModernXposedImpl(spec.packageName, spec.apkPath, (spec.modFlags & (1 << 2)) != 0);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG",
                        "Failed to create ClassLoader for API 102 module " + spec.packageName + ":\n"
                                + android.util.Log.getStackTraceString(t));
                continue;
            }
            boolean nativeInitDone = spec.nativeLibs.isEmpty();
            for (String clsName : spec.initClasses) {
                try {
                    Class<?> entryCls = modCl.loadClass(clsName);
                    if (!nativeInitDone) {
                        nativeInitDone = true;
                        Bootstrap.loadNativeInitForClassLoader(modCl, entryCls, spec.apkPath, spec.nativeLibs);
                    }
                    if (!XposedModule.class.isAssignableFrom(entryCls)) {
                        continue;
                    }
                    java.lang.reflect.Constructor<?> ctor;
                    try {
                        ctor = entryCls.getDeclaredConstructor();
                    } catch (NoSuchMethodException ignored) {
                        // Module may list both API 100 (2-arg) and API 101/102 (0-arg) entries (e.g. ShortX)
                        continue;
                    }
                    ctor.setAccessible(true);
                    XposedModule mod = (XposedModule) ctor.newInstance();
                    mod.attachFramework(impl, impl::unhookAll);
                    mod.onModuleLoaded(loadedParam);
                    loadedModules.add(mod);
                    IpcBridge.sendLog(4, "LSPosed-NG",
                            "Loaded API 102 module " + spec.packageName + " (" + clsName + ")");
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG",
                            "Failed to load API 102 entry " + spec.packageName + "/" + clsName + ":\n"
                                    + android.util.Log.getStackTraceString(t));
                }
            }
        }
    }

    @Override
    public void onPackageLoaded(String packageName,
                                ApplicationInfo appInfo,
                                ClassLoader defaultClassLoader,
                                boolean isFirstPackage) {
        XposedModuleInterface.PackageLoadedParam param =
                new XposedModuleInterface.PackageLoadedParam() {
                    @Override public String getPackageName() { return packageName; }
                    @Override public ClassLoader getDefaultClassLoader() { return defaultClassLoader; }
                    @Override public ApplicationInfo getApplicationInfo() { return appInfo; }
                    @Override public boolean isFirstPackage() { return isFirstPackage; }
                };
        for (XposedModule mod : loadedModules) {
            try {
                mod.onPackageLoaded(param);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "onPackageLoaded error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }

    @Override
    public void onPackageReady(String packageName,
                               ApplicationInfo appInfo,
                               ClassLoader classLoader,
                               AppComponentFactory appComponentFactory,
                               boolean isFirstPackage) {
        XposedModuleInterface.PackageReadyParam param =
                new XposedModuleInterface.PackageReadyParam() {
                    @Override public String getPackageName() { return packageName; }
                    @Override public ClassLoader getDefaultClassLoader() { return classLoader; }
                    @Override public ApplicationInfo getApplicationInfo() { return appInfo; }
                    @Override public boolean isFirstPackage() { return isFirstPackage; }
                    @Override public ClassLoader getClassLoader() { return classLoader; }
                    @Override public AppComponentFactory getAppComponentFactory() { return appComponentFactory; }
                };
        for (XposedModule mod : loadedModules) {
            try {
                mod.onPackageReady(param);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "onPackageReady error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }

    @Override
    public void onSystemServerStarting(ClassLoader systemClassLoader) {
        XposedModuleInterface.SystemServerStartingParam param = () -> systemClassLoader;
        for (XposedModule mod : loadedModules) {
            try {
                mod.onSystemServerStarting(param);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "onSystemServerStarting error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }
}
