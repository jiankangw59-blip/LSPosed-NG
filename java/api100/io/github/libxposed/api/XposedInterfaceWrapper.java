package io.github.libxposed.api;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

public class XposedInterfaceWrapper implements XposedInterface {
    private final XposedInterface mBase;

    public XposedInterfaceWrapper(XposedInterface base) {
        this.mBase = base;
    }

    @Override public String getFrameworkName() { return mBase.getFrameworkName(); }
    @Override public String getFrameworkVersion() { return mBase.getFrameworkVersion(); }
    @Override public long getFrameworkVersionCode() { return mBase.getFrameworkVersionCode(); }
    @Override public long getFrameworkProperties() { return mBase.getFrameworkProperties(); }
    @Override public MethodUnhooker<Method> hook(Method origin, Class<? extends Hooker> hooker) { return mBase.hook(origin, hooker); }
    @Override public MethodUnhooker<Method> hook(Method origin, int priority, Class<? extends Hooker> hooker) { return mBase.hook(origin, priority, hooker); }
    @Override public <T> MethodUnhooker<Constructor<T>> hook(Constructor<T> origin, Class<? extends Hooker> hooker) { return mBase.hook(origin, hooker); }
    @Override public <T> MethodUnhooker<Constructor<T>> hook(Constructor<T> origin, int priority, Class<? extends Hooker> hooker) { return mBase.hook(origin, priority, hooker); }
    @Override public boolean deoptimize(Method method) { return mBase.deoptimize(method); }
    @Override public <T> boolean deoptimize(Constructor<T> constructor) { return mBase.deoptimize(constructor); }
    @Override public Object invokeOrigin(Method method, Object thisObject, Object... args) throws InvocationTargetException, IllegalArgumentException, IllegalAccessException { return mBase.invokeOrigin(method, thisObject, args); }
    @Override public Object invokeSpecial(Method method, Object thisObject, Object... args) throws InvocationTargetException, IllegalArgumentException, IllegalAccessException { return mBase.invokeSpecial(method, thisObject, args); }
    @Override public <T> T newInstanceOrigin(Constructor<T> constructor, Object... args) throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException { return mBase.newInstanceOrigin(constructor, args); }
    @Override public <T, U> U newInstanceSpecial(Constructor<T> constructor, Class<U> subClass, Object... args) throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException { return mBase.newInstanceSpecial(constructor, subClass, args); }
    @Override public void log(String message) { mBase.log(message); }
    @Override public void log(String message, Throwable throwable) { mBase.log(message, throwable); }
    @Override public ApplicationInfo getApplicationInfo() { return mBase.getApplicationInfo(); }
    @Override public SharedPreferences getRemotePreferences(String group) { return mBase.getRemotePreferences(group); }
    @Override public String[] listRemoteFiles() { return mBase.listRemoteFiles(); }
    @Override public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException { return mBase.openRemoteFile(name); }
}
