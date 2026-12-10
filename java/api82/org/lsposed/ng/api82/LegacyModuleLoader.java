package org.lsposed.ng.api82;

import android.app.AppComponentFactory;
import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.content.res.XResources;
import de.robv.android.xposed.IXposedHookInitPackageResources;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_InitPackageResources;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.util.ArrayList;
import java.util.List;
import org.lsposed.ng.core.Bootstrap;
import org.lsposed.ng.core.IpcBridge;

/**
 * Loads Legacy Xposed API 82 modules (`assets/xposed_init`) and dispatches
 * `initZygote`, `handleLoadPackage`, `handleInitPackageResources`, AND callbacks
 * dynamically registered via `XposedBridge.hookLoadPackage` / `hookInitPackageResources`.
 */
public final class LegacyModuleLoader implements Bootstrap.ApiLayerBridge {
    private final List<IXposedHookLoadPackage> loadPackageHooks = new ArrayList<>();
    private final List<IXposedHookInitPackageResources> initResourcesHooks = new ArrayList<>();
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
            boolean nativeInitDone = spec.nativeLibs.isEmpty();
            for (String clsName : spec.initClasses) {
                try {
                    Class<?> cls = modCl.loadClass(clsName);
                    if (!nativeInitDone) {
                        nativeInitDone = true;
                        Bootstrap.loadNativeInitForClassLoader(modCl, cls, spec.apkPath, spec.nativeLibs);
                    }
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
                    if (instance instanceof IXposedHookInitPackageResources) {
                        initResourcesHooks.add((IXposedHookInitPackageResources) instance);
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
        for (Object cb : XposedBridge.getLoadedPackageCallbacksSnapshot()) {
            if (cb instanceof XC_LoadPackage) {
                try {
                    ((XC_LoadPackage) cb).handleLoadPackage(lpp);
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG", "XC_LoadPackage callback error:\n" + android.util.Log.getStackTraceString(t));
                }
            }
        }

        Object[] dynResCbs = XposedBridge.getInitPackageResourcesCallbacksSnapshot();
        if (!initResourcesHooks.isEmpty() || dynResCbs.length > 0) {
            dispatchInitResources(packageName);
        }
    }

    private void dispatchInitResources(String packageName) {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Application app = (Application) atCls.getDeclaredMethod("currentApplication").invoke(null);
            Resources baseRes = app != null ? app.getResources() : Resources.getSystem();
            if (baseRes == null) return;
            XC_InitPackageResources.InitPackageResourcesParam param = new XC_InitPackageResources.InitPackageResourcesParam();
            param.packageName = packageName;
            param.res = new XResources(packageName, baseRes);
            for (IXposedHookInitPackageResources hook : initResourcesHooks) {
                try {
                    hook.handleInitPackageResources(param);
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG", "handleInitPackageResources error:\n" + android.util.Log.getStackTraceString(t));
                }
            }
            for (Object cb : XposedBridge.getInitPackageResourcesCallbacksSnapshot()) {
                if (cb instanceof XC_InitPackageResources) {
                    try {
                        ((XC_InitPackageResources) cb).handleInitPackageResources(param);
                    } catch (Throwable t) {
                        IpcBridge.sendLog(6, "LSPosed-NG", "XC_InitPackageResources callback error:\n" + android.util.Log.getStackTraceString(t));
                    }
                }
            }
        } catch (Throwable ignored) {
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
        for (Object cb : XposedBridge.getLoadedPackageCallbacksSnapshot()) {
            if (cb instanceof XC_LoadPackage) {
                try {
                    ((XC_LoadPackage) cb).handleLoadPackage(lpp);
                } catch (Throwable t) {
                    IpcBridge.sendLog(6, "LSPosed-NG", "XC_LoadPackage system_server error:\n" + android.util.Log.getStackTraceString(t));
                }
            }
        }
    }
}
