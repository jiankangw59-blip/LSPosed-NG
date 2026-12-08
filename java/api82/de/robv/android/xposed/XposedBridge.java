package de.robv.android.xposed;

import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.lsposed.ng.core.HookBridge;
import org.lsposed.ng.core.IpcBridge;

/**
 * Slim Legacy Xposed API 82 bridge backed directly by unified LSPlant `HookBridge`.
 * Loaded ON DEMAND only when an API 82 module targets this process.
 */
public final class XposedBridge {
    public static final ClassLoader BOOTCLASSLOADER = Object.class.getClassLoader();
    public static final int XPOSED_BRIDGE_VERSION = 93;

    private XposedBridge() {}

    public static int getXposedVersion() {
        return XPOSED_BRIDGE_VERSION;
    }

    public static void log(String text) {
        Log.i("LSPosed-Bridge", text != null ? text : "null");
        IpcBridge.sendLog(4, "LSPosed-Bridge", text != null ? text : "null");
    }

    public static void log(Throwable t) {
        String s = Log.getStackTraceString(t);
        Log.e("LSPosed-Bridge", s);
        IpcBridge.sendLog(6, "LSPosed-Bridge", s);
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        if (!(hookMethod instanceof Executable)) {
            throw new IllegalArgumentException("Only methods and constructors can be hooked: " + hookMethod);
        }
        if (callback == null) {
            throw new IllegalArgumentException("callback should not be null");
        }
        Executable exec = (Executable) hookMethod;
        HookBridge.HookEntry entry = HookBridge.registerHook(
                exec,
                "api82:" + exec.getName(),
                callback.priority,
                HookBridge.ExceptionPolicy.DEFAULT,
                "legacy-api82",
                chain -> {
                    XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
                    param.method = hookMethod;
                    param.thisObject = chain.getThisObject();
                    param.args = chain.getArgsArray();

                    try {
                        callback.beforeHookedMethod(param);
                    } catch (Throwable t) {
                        log(t);
                        param.setResult(null);
                        param.returnEarly = false;
                    }

                    if (!param.returnEarly) {
                        try {
                            Object origResult = chain.proceedWith(param.thisObject, param.args);
                            param.setResult(origResult);
                        } catch (Throwable t) {
                            param.setThrowable(t);
                        }
                    }

                    Object lastResult = param.getResult();
                    Throwable lastThrowable = param.getThrowable();
                    try {
                        callback.afterHookedMethod(param);
                    } catch (Throwable t) {
                        log(t);
                        if (lastThrowable != null) {
                            param.setThrowable(lastThrowable);
                        } else {
                            param.setResult(lastResult);
                        }
                    }

                    return param.getResultOrThrowable();
                });

        return callback.new Unhook(hookMethod, entry);
    }

    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> hookClass, String methodName, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> unhooks = new HashSet<>();
        for (Method m : hookClass.getDeclaredMethods()) {
            if (m.getName().equals(methodName)) {
                unhooks.add(hookMethod(m, callback));
            }
        }
        return unhooks;
    }

    public static Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> hookClass, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> unhooks = new HashSet<>();
        for (Constructor<?> c : hookClass.getDeclaredConstructors()) {
            unhooks.add(hookMethod(c, callback));
        }
        return unhooks;
    }

    public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args)
            throws IllegalAccessException, IllegalArgumentException, InvocationTargetException {
        if (!(method instanceof Executable)) {
            throw new IllegalArgumentException("Not an Executable: " + method);
        }
        try {
            return HookBridge.invokeOriginal((Executable) method, thisObject, args);
        } catch (Throwable t) {
            throw new InvocationTargetException(t);
        }
    }

    public static boolean deoptimizeMethod(Member method) {
        return (method instanceof Executable) && HookBridge.deoptimizeMethod((Executable) method);
    }
}
