package org.lsposed.ng.api100;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.annotations.AfterInvocation;
import io.github.libxposed.api.annotations.BeforeInvocation;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.lsposed.ng.core.HookBridge;
import org.lsposed.ng.core.IpcBridge;
import org.lsposed.ng.core.RemotePreferences;

/**
 * Full runtime implementation of Modern Xposed API 100 (`@BeforeInvocation` / `@AfterInvocation`)
 * bridged onto the shared LSPlant `HookBridge`.
 */
public final class Api100XposedImpl implements XposedInterface {
    private final String modulePackage;
    private final ApplicationInfo appInfo;

    public Api100XposedImpl(String modulePackage, String apkPath) {
        this.modulePackage = modulePackage;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = modulePackage;
        ai.sourceDir = apkPath != null ? apkPath : "";
        ai.publicSourceDir = ai.sourceDir;
        ai.dataDir = "/data/user/0/" + modulePackage;
        ai.deviceProtectedDataDir = "/data/user_de/0/" + modulePackage;
        ai.enabled = true;
        if (apkPath != null) {
            int idx = apkPath.lastIndexOf('/');
            if (idx > 0) {
                ai.nativeLibraryDir = apkPath.substring(0, idx) + "/lib/arm64";
            }
        }
        this.appInfo = ai;
    }

    @Override public String getFrameworkName() { return "LSPosed-NG"; }
    @Override public String getFrameworkVersion() { return "3.0.0-ng"; }
    @Override public long getFrameworkVersionCode() { return 8000L; }
    @Override public long getFrameworkProperties() { return PROP_CAP_SYSTEM | PROP_CAP_REMOTE | PROP_RT_API_PROTECTION; }

    @Override
    public MethodUnhooker<Method> hook(Method origin, Class<? extends Hooker> hooker) {
        return hook(origin, PRIORITY_DEFAULT, hooker);
    }

    @Override
    public MethodUnhooker<Method> hook(Method origin, int priority, Class<? extends Hooker> hooker) {
        return hookExecutable(origin, priority, hooker);
    }

    @Override
    public <T> MethodUnhooker<Constructor<T>> hook(Constructor<T> origin, Class<? extends Hooker> hooker) {
        return hook(origin, PRIORITY_DEFAULT, hooker);
    }

    @Override
    public <T> MethodUnhooker<Constructor<T>> hook(Constructor<T> origin, int priority, Class<? extends Hooker> hooker) {
        return hookExecutable(origin, priority, hooker);
    }

    private <E extends Executable> MethodUnhooker<E> hookExecutable(
            E origin, int priority, Class<? extends Hooker> hookerClass) {
        if (origin == null || hookerClass == null) {
            throw new IllegalArgumentException("origin and hookerClass must not be null");
        }
        Method beforeMethod = null;
        Method afterMethod = null;
        for (Method m : hookerClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (m.isAnnotationPresent(BeforeInvocation.class)) {
                m.setAccessible(true);
                beforeMethod = m;
            }
            if (m.isAnnotationPresent(AfterInvocation.class)) {
                m.setAccessible(true);
                afterMethod = m;
            }
        }
        final Method before = beforeMethod;
        final Method after = afterMethod;

        HookBridge.HookEntry entry = HookBridge.registerHook(
                origin,
                "api100:" + hookerClass.getSimpleName(),
                priority,
                HookBridge.ExceptionPolicy.DEFAULT,
                modulePackage,
                chain -> {
                    final Object thisObj = chain.getThisObject();
                    final Object[] args = chain.getArgsArray();
                    final boolean[] skipped = {false};
                    final Object[] resultHolder = {null};
                    final Throwable[] throwableHolder = {null};

                    Object contextObj = null;
                    if (before != null) {
                        BeforeHookCallback bcb = new BeforeHookCallback() {
                            @Override public Member getMember() { return origin; }
                            @Override public Object getThisObject() { return thisObj; }
                            @Override public Object[] getArgs() { return args; }
                            @Override public void returnAndSkip(Object r) {
                                resultHolder[0] = r;
                                throwableHolder[0] = null;
                                skipped[0] = true;
                            }
                            @Override public void throwAndSkip(Throwable t) {
                                throwableHolder[0] = t;
                                resultHolder[0] = null;
                                skipped[0] = true;
                            }
                        };
                        try {
                            contextObj = before.invoke(null, bcb);
                        } catch (InvocationTargetException e) {
                            log("API 100 @BeforeInvocation error", e.getCause());
                        }
                    }

                    if (!skipped[0]) {
                        try {
                            resultHolder[0] = chain.proceedWith(thisObj, args);
                        } catch (Throwable t) {
                            throwableHolder[0] = t;
                        }
                    }

                    if (after != null) {
                        AfterHookCallback acb = new AfterHookCallback() {
                            @Override public Member getMember() { return origin; }
                            @Override public Object getThisObject() { return thisObj; }
                            @Override public Object[] getArgs() { return args; }
                            @Override public Object getResult() { return resultHolder[0]; }
                            @Override public Throwable getThrowable() { return throwableHolder[0]; }
                            @Override public boolean isSkipped() { return skipped[0]; }
                            @Override public void setResult(Object r) {
                                resultHolder[0] = r;
                                throwableHolder[0] = null;
                            }
                            @Override public void setThrowable(Throwable t) {
                                throwableHolder[0] = t;
                                resultHolder[0] = null;
                            }
                        };
                        try {
                            if (after.getParameterCount() >= 2) {
                                after.invoke(null, acb, contextObj);
                            } else {
                                after.invoke(null, acb);
                            }
                        } catch (InvocationTargetException e) {
                            log("API 100 @AfterInvocation error", e.getCause());
                        }
                    }

                    if (throwableHolder[0] != null) throw throwableHolder[0];
                    return resultHolder[0];
                });

        return new MethodUnhooker<E>() {
            @Override public E getOrigin() { return origin; }
            @Override public void unhook() { HookBridge.unregisterHook(entry); }
        };
    }

    @Override public boolean deoptimize(Method method) { return method != null && HookBridge.deoptimizeMethod(method); }
    @Override public <T> boolean deoptimize(Constructor<T> constructor) { return constructor != null && HookBridge.deoptimizeMethod(constructor); }

    @Override
    public Object invokeOrigin(Method method, Object thisObject, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        try {
            return HookBridge.invokeOriginal(method, thisObject, args);
        } catch (Throwable t) {
            throw new InvocationTargetException(t);
        }
    }

    @Override
    public Object invokeSpecial(Method method, Object thisObject, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        return invokeOrigin(method, thisObject, args);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T newInstanceOrigin(Constructor<T> constructor, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException {
        T inst = (T) HookBridge.allocateObject(constructor.getDeclaringClass());
        try {
            HookBridge.invokeOriginal(constructor, inst, args);
            return inst;
        } catch (Throwable t) {
            throw new InvocationTargetException(t);
        }
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T, U> U newInstanceSpecial(Constructor<T> constructor, Class<U> subClass, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException {
        U inst = (U) HookBridge.allocateObject(subClass);
        try {
            HookBridge.invokeOriginal(constructor, inst, args);
            return inst;
        } catch (Throwable t) {
            throw new InvocationTargetException(t);
        }
    }

    @Override
    public void log(String message) {
        Log.i(modulePackage, message != null ? message : "");
        IpcBridge.sendLog(4, modulePackage, message != null ? message : "");
    }

    @Override
    public void log(String message, Throwable throwable) {
        String full = (message != null ? message : "") + "\n" + Log.getStackTraceString(throwable);
        Log.e(modulePackage, full);
        IpcBridge.sendLog(6, modulePackage, full);
    }

    @Override public ApplicationInfo getApplicationInfo() { return appInfo; }
    @Override public SharedPreferences getRemotePreferences(String group) { return new RemotePreferences(modulePackage, group != null ? group : "default"); }
    @Override public String[] listRemoteFiles() { return IpcBridge.listRemoteFiles(modulePackage); }
    @Override public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException { return IpcBridge.openRemoteFile(modulePackage, name); }
}
