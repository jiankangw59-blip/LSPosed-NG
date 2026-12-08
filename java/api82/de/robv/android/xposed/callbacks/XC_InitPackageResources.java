package de.robv.android.xposed.callbacks;

import android.content.res.XResources;

public abstract class XC_InitPackageResources extends XCallback {
    public XC_InitPackageResources() { super(); }
    public XC_InitPackageResources(int priority) { super(priority); }

    public static final class InitPackageResourcesParam extends XCallback.Param {
        public String packageName;
        public XResources res;
    }

    public abstract void handleInitPackageResources(InitPackageResourcesParam resparam) throws Throwable;
}
