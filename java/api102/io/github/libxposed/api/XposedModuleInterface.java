package io.github.libxposed.api;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import java.util.List;

/**
 * Modern Xposed API 102 module lifecycle callbacks (including PackageReady and HotReload).
 */
public interface XposedModuleInterface {
    interface ModuleLoadedParam {
        String getProcessName();
        boolean isSystemServer();
    }

    interface PackageLoadedParam {
        String getPackageName();
        ClassLoader getDefaultClassLoader();
        ApplicationInfo getApplicationInfo();
        boolean isFirstPackage();
    }

    interface PackageReadyParam extends PackageLoadedParam {
        ClassLoader getClassLoader();
        AppComponentFactory getAppComponentFactory();
    }

    interface SystemServerStartingParam {
        ClassLoader getClassLoader();
    }

    interface HotReloadingParam {
        Bundle getExtras();
        void setSavedInstanceState(Object state);
    }

    interface HotReloadedParam extends ModuleLoadedParam {
        Bundle getExtras();
        List<XposedInterface.HookHandle> getOldHookHandles();
        Object getSavedInstanceState();
    }

    default void onModuleLoaded(ModuleLoadedParam param) {}
    default void onPackageLoaded(PackageLoadedParam param) {}
    default void onPackageReady(PackageReadyParam param) {}
    default void onSystemServerStarting(SystemServerStartingParam param) {}
    default boolean onHotReloading(HotReloadingParam param) { return false; }
    default void onHotReloaded(HotReloadedParam param) {}
}
