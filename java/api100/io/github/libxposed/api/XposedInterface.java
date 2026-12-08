package io.github.libxposed.api;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;

/**
 * Modern Xposed API 100 interface (`io.github.libxposed:api:100`).
 * Loaded in its own isolated child ClassLoader so API 100 and API 101/102 modules
 * can coexist in the same app without class conflicts.
 */
public interface XposedInterface {
    int API = 100;
    int PRIORITY_DEFAULT = 50;
    int PRIORITY_LOWEST = Integer.MIN_VALUE;
    int PRIORITY_HIGHEST = Integer.MAX_VALUE;

    long PROP_RT_API_PROTECTION = 1L << 2;
    long PROP_CAP_SYSTEM = 1L << 0;
    long PROP_CAP_REMOTE = 1L << 1;

    interface Hooker {}

    interface HookCallback {
        Member getMember();
        Object getThisObject();
        Object[] getArgs();
    }

    interface BeforeHookCallback extends HookCallback {
        void returnAndSkip(Object result);
        void throwAndSkip(Throwable throwable);
    }

    interface AfterHookCallback extends HookCallback {
        Object getResult();
        Throwable getThrowable();
        boolean isSkipped();
        void setResult(Object result);
        void setThrowable(Throwable throwable);
    }

    interface MethodUnhooker<T> {
        T getOrigin();
        void unhook();
    }

    String getFrameworkName();
    String getFrameworkVersion();
    long getFrameworkVersionCode();
    long getFrameworkProperties();

    MethodUnhooker<Method> hook(Method origin, Class<? extends Hooker> hooker);
    MethodUnhooker<Method> hook(Method origin, int priority, Class<? extends Hooker> hooker);
    <T> MethodUnhooker<Constructor<T>> hook(Constructor<T> origin, Class<? extends Hooker> hooker);
    <T> MethodUnhooker<Constructor<T>> hook(Constructor<T> origin, int priority, Class<? extends Hooker> hooker);

    boolean deoptimize(Method method);
    <T> boolean deoptimize(Constructor<T> constructor);

    Object invokeOrigin(Method method, Object thisObject, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException;
    Object invokeSpecial(Method method, Object thisObject, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException;
    <T> T newInstanceOrigin(Constructor<T> constructor, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException;
    <T, U> U newInstanceSpecial(Constructor<T> constructor, Class<U> subClass, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException;

    void log(String message);
    void log(String message, Throwable throwable);

    ApplicationInfo getApplicationInfo();
    SharedPreferences getRemotePreferences(String group);
    String[] listRemoteFiles();
    ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException;
}
