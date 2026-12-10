package org.lsposed.ng.api100;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lsposed.ng.core.Bootstrap;
import org.lsposed.ng.core.IpcBridge;

/**
 * Loads Modern Xposed API 100 modules inside the isolated API 100 ClassLoader
 * so they coexist cleanly alongside API 82, API 101, and API 102 modules.
 */
public final class Api100ModuleLoader implements Bootstrap.ApiLayerBridge {
    private final List<XposedModule> loadedModules = new ArrayList<>();

    @Override
    public void loadModules(ClassLoader api100ClassLoader,
                            boolean isSystemServer,
                            String processName,
                            List<Bootstrap.ModuleSpec> modules) {
        XposedModuleInterface.ModuleLoadedParam loadedParam =
                new XposedModuleInterface.ModuleLoadedParam() {
                    @Override public boolean isSystemServer() { return isSystemServer; }
                    @Override public String getProcessName() { return processName; }
                };

        for (Bootstrap.ModuleSpec spec : modules) {
            ClassLoader modCl;
            Api100XposedImpl impl;
            try {
                modCl = Bootstrap.createModuleClassLoader(
                        spec.dexBuffers, spec.apkPath, api100ClassLoader);
                impl = new Api100XposedImpl(spec.packageName, spec.apkPath);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG",
                        "Failed to create ClassLoader for API 100 module " + spec.packageName + ":\n"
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
                    Constructor<?> ctor = entryCls.getDeclaredConstructor(
                            XposedInterface.class, XposedModuleInterface.ModuleLoadedParam.class);
                    ctor.setAccessible(true);
                    XposedModule mod = (XposedModule) ctor.newInstance(impl, loadedParam);
                    loadedModules.add(mod);
                    IpcBridge.sendLog(4, "LSPosed-NG",
                            "Loaded API 100 module " + spec.packageName + " (" + clsName + ")");
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG",
                            "Failed to load API 100 entry " + spec.packageName + "/" + clsName + ":\n"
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
        // Dispatch in onPackageReady where final ClassLoader is guaranteed ready
    }

    @Override
    public void onPackageReady(String packageName,
                               ApplicationInfo appInfo,
                               ClassLoader classLoader,
                               AppComponentFactory appComponentFactory,
                               boolean isFirstPackage) {
        XposedModuleInterface.PackageLoadedParam param =
                new XposedModuleInterface.PackageLoadedParam() {
                    @Override public String getPackageName() { return packageName; }
                    @Override public ClassLoader getClassLoader() { return classLoader; }
                    @Override public ApplicationInfo getApplicationInfo() { return appInfo; }
                    @Override public boolean isFirstPackage() { return isFirstPackage; }
                };
        for (XposedModule mod : loadedModules) {
            try {
                mod.onPackageLoaded(param);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "API 100 onPackageLoaded error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }

    @Override
    public void onSystemServerStarting(ClassLoader systemClassLoader) {
        XposedModuleInterface.SystemServerLoadedParam param = () -> systemClassLoader;
        for (XposedModule mod : loadedModules) {
            try {
                mod.onSystemServerLoaded(param);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "API 100 onSystemServerLoaded error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }
}
