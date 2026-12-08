package io.github.libxposed.api;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;

public class XposedInterfaceWrapper implements XposedInterface {
    private XposedInterface mBase;
    private Runnable mDetachImpl;

    public XposedInterfaceWrapper() {}

    public final void attachFramework(XposedInterface base, Runnable detachImpl) {
        if (mBase != null) {
            throw new IllegalStateException("Framework already attached");
        }
        mBase = base;
        mDetachImpl = detachImpl;
    }

    public final void detach() {
        Runnable r = mDetachImpl;
        mDetachImpl = null;
        mBase = null;
        if (r != null) r.run();
    }

    private XposedInterface ensureAttached() {
        XposedInterface b = mBase;
        if (b == null) {
            throw new IllegalStateException("Xposed framework is not attached");
        }
        return b;
    }

    @Override public int getApiVersion() { return ensureAttached().getApiVersion(); }
    @Override public String getFrameworkName() { return ensureAttached().getFrameworkName(); }
    @Override public String getFrameworkVersion() { return ensureAttached().getFrameworkVersion(); }
    @Override public long getFrameworkVersionCode() { return ensureAttached().getFrameworkVersionCode(); }
    @Override public long getFrameworkProperties() { return ensureAttached().getFrameworkProperties(); }
    @Override public HookBuilder hook(Executable target) { return ensureAttached().hook(target); }
    @Override public HookBuilder hookClassInitializer(Class<?> origin) { return ensureAttached().hookClassInitializer(origin); }
    @Override public boolean deoptimize(Executable target) { return ensureAttached().deoptimize(target); }
    @Override public Invoker<?, Method> getInvoker(Method method) { return ensureAttached().getInvoker(method); }
    @Override public <T> CtorInvoker<T> getInvoker(Constructor<T> constructor) { return ensureAttached().getInvoker(constructor); }
    @Override public ApplicationInfo getModuleApplicationInfo() { return ensureAttached().getModuleApplicationInfo(); }
    @Override public SharedPreferences getRemotePreferences(String group) { return ensureAttached().getRemotePreferences(group); }
    @Override public String[] listRemoteFiles() { return ensureAttached().listRemoteFiles(); }
    @Override public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException { return ensureAttached().openRemoteFile(name); }
    @Override public void log(int priority, String tag, String msg) { ensureAttached().log(priority, tag, msg); }
    @Override public void log(int priority, String tag, String msg, Throwable tr) { ensureAttached().log(priority, tag, msg, tr); }
}
