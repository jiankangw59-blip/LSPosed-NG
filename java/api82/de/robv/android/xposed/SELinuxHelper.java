package de.robv.android.xposed;

import de.robv.android.xposed.services.BaseService;
import de.robv.android.xposed.services.DirectAccessService;

public final class SELinuxHelper {
    private static final BaseService SERVICE = new DirectAccessService();

    private SELinuxHelper() {}

    public static boolean isSELinuxEnabled() { return true; }
    public static boolean isSELinuxEnforced() { return true; }
    public static String getContext() { return null; }
    public static BaseService getAppDataFileService() { return SERVICE; }
}
