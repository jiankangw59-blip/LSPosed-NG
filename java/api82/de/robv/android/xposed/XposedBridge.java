package de.robv.android.xposed;

import android.util.Log;
import de.robv.android.xposed.callbacks.XC_InitPackageResources;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.lsposed.ng.core.HookBridge;
import org.lsposed.ng.core.IpcBridge;

/**
 * Full-compatibility Legacy Xposed API 82 bridge backed directly by unified LSPlant `HookBridge`.
 */
public final class XposedBridge {
    public static final ClassLoader BOOTCLASSLOADER = Object.class.getClassLoader();
    public static final int XPOSED_BRIDGE_VERSION = 93;
    public static volatile boolean disableHooks = false;

    static final CopyOnWriteSortedSet<XC_LoadPackage> sLoadedPackageCallbacks = new CopyOnWriteSortedSet<>();
    static final CopyOnWriteSortedSet<XC_InitPackageResources> sInitPackageResourcesCallbacks = new CopyOnWriteSortedSet<>();
    private static final Map<Member, Map<XC_MethodHook, HookBridge.HookEntry>> LEGACY_HANDLES = new ConcurrentHashMap<>();

    private XposedBridge() {}

    public static int getXposedVersion() {
        return XPOSED_BRIDGE_VERSION;
    }

    public static void log(String text) {
        IpcBridge.sendLog(4, "LSPosed-Bridge", text != null ? text : "null");
    }

    public static void log(Throwable t) {
        String s = Log.getStackTraceString(t);
        IpcBridge.sendLog(6, "LSPosed-Bridge", s);
    }

    public static void hookLoadPackage(XC_LoadPackage callback) {
        if (callback != null) {
            sLoadedPackageCallbacks.add(callback);
        }
    }

    public static void hookInitPackageResources(XC_InitPackageResources callback) {
        if (callback != null) {
            sInitPackageResourcesCallbacks.add(callback);
        }
    }

    public static Object[] getLoadedPackageCallbacksSnapshot() {
        return sLoadedPackageCallbacks.getSnapshot();
    }

    public static Object[] getInitPackageResourcesCallbacksSnapshot() {
        return sInitPackageResourcesCallbacks.getSnapshot();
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
                    if (disableHooks) {
                        return chain.proceed();
                    }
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

        LEGACY_HANDLES.computeIfAbsent(hookMethod, k -> new ConcurrentHashMap<>()).put(callback, entry);
        return callback.new Unhook(hookMethod, entry);
    }

    public static void unhookMethod(Member hookMethod, XC_MethodHook callback) {
        if (hookMethod == null || callback == null) return;
        Map<XC_MethodHook, HookBridge.HookEntry> map = LEGACY_HANDLES.get(hookMethod);
        if (map != null) {
            HookBridge.HookEntry entry = map.remove(callback);
            if (entry != null) {
                HookBridge.unregisterHook(entry);
            }
        }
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

    public static final class CopyOnWriteSortedSet<E> {
        private transient volatile Object[] elements = new Object[0];

        public synchronized boolean add(E e) {
            if (e == null) return false;
            int idx = indexOf(e);
            if (idx >= 0) return false;
            Object[] newElements = new Object[elements.length + 1];
            System.arraycopy(elements, 0, newElements, 0, elements.length);
            newElements[elements.length] = e;
            Arrays.sort(newElements);
            elements = newElements;
            return true;
        }

        public synchronized boolean remove(E e) {
            int idx = indexOf(e);
            if (idx < 0) return false;
            Object[] newElements = new Object[elements.length - 1];
            System.arraycopy(elements, 0, newElements, 0, idx);
            System.arraycopy(elements, idx + 1, newElements, idx, elements.length - idx - 1);
            elements = newElements;
            return true;
        }

        private int indexOf(Object o) {
            for (int i = 0; i < elements.length; i++) {
                if (o.equals(elements[i])) return i;
            }
            return -1;
        }

        public Object[] getSnapshot() {
            return elements;
        }
    }
}
