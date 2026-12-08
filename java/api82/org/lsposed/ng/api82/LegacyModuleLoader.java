package org.lsposed.ng.api82;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lsposed.ng.core.Bootstrap;
import org.lsposed.ng.core.IpcBridge;

/**
 * Loads Legacy Xposed API 82 modules (`assets/xposed_init`) from anonymous memfd ByteBuffers
 * and dispatches `initZygote` + `handleLoadPackage` callbacks.
 */
public final class LegacyModuleLoader implements Bootstrap.ApiLayerBridge {
    private final List<IXposedHookLoadPackage> loadPackageHooks = new ArrayList<>();
    private String processName = "";

    @Override
    public void loadModules(ClassLoader frameworkClassLoader,
                            boolean isSystemServer,
                            String processName,
                            List<Bootstrap.ModuleSpec> modules) {
        this.processName = processName;

        for (Bootstrap.ModuleSpec spec : modules) {
            ClassLoader modCl;
            try {
                modCl = Bootstrap.createModuleClassLoader(
                        spec.dexBuffers, spec.apkPath, frameworkClassLoader);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG",
                        "Failed to create ClassLoader for API 82 module " + spec.packageName + ":\n"
                                + android.util.Log.getStackTraceString(t));
                continue;
            }
            for (String clsName : spec.initClasses) {
                try {
                    Class<?> cls = modCl.loadClass(clsName);
                    java.lang.reflect.Constructor<?> ctor = cls.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    Object instance = ctor.newInstance();
                    if (instance instanceof IXposedHookZygoteInit) {
                        IXposedHookZygoteInit.StartupParam sp = new IXposedHookZygoteInit.StartupParam();
                        sp.modulePath = spec.apkPath;
                        sp.startsSystemServer = isSystemServer;
                        ((IXposedHookZygoteInit) instance).initZygote(sp);
                    }
                    if (instance instanceof IXposedHookLoadPackage) {
                        loadPackageHooks.add((IXposedHookLoadPackage) instance);
                    }
                    IpcBridge.sendLog(4, "LSPosed-NG",
                            "Loaded API 82 module " + spec.packageName + " (" + clsName + ")");
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG",
                            "Failed to load API 82 entry " + spec.packageName + "/" + clsName + ":\n"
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
        // Legacy API 82 dispatches once the final app ClassLoader is ready in onPackageReady.
    }

    @Override
    public void onPackageReady(String packageName,
                               ApplicationInfo appInfo,
                               ClassLoader classLoader,
                               AppComponentFactory appComponentFactory,
                               boolean isFirstPackage) {
        XC_LoadPackage.LoadPackageParam lpp = new XC_LoadPackage.LoadPackageParam();
        lpp.packageName = packageName;
        lpp.processName = this.processName;
        lpp.classLoader = classLoader;
        lpp.appInfo = appInfo;
        lpp.isFirstApplication = isFirstPackage;

        for (IXposedHookLoadPackage hook : loadPackageHooks) {
            try {
                hook.handleLoadPackage(lpp);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "Legacy handleLoadPackage error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }

    @Override
    public void onSystemServerStarting(ClassLoader systemClassLoader) {
        XC_LoadPackage.LoadPackageParam lpp = new XC_LoadPackage.LoadPackageParam();
        lpp.packageName = "android";
        lpp.processName = "android";
        lpp.classLoader = systemClassLoader;
        lpp.appInfo = null;
        lpp.isFirstApplication = true;

        for (IXposedHookLoadPackage hook : loadPackageHooks) {
            try {
                hook.handleLoadPackage(lpp);
            } catch (Throwable t) {
                IpcBridge.sendLog(6, "LSPosed-NG", "Legacy system_server hook error:\n" + android.util.Log.getStackTraceString(t));
            }
        }
    }
}
