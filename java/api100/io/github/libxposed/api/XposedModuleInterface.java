package io.github.libxposed.api;

import android.content.pm.ApplicationInfo;

public interface XposedModuleInterface {
    interface ModuleLoadedParam {
        boolean isSystemServer();
        String getProcessName();
    }

    interface PackageLoadedParam {
        String getPackageName();
        ClassLoader getClassLoader();
        ApplicationInfo getApplicationInfo();
        boolean isFirstPackage();
    }

    interface SystemServerLoadedParam {
        ClassLoader getClassLoader();
    }

    default void onPackageLoaded(PackageLoadedParam param) {}
    default void onSystemServerLoaded(SystemServerLoadedParam param) {}
}
