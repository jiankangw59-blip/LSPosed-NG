package org.lsposed.ng.core;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified ART Hook Bridge backed by LSPlant (`liblspd_bridge.so`).
 * Shared by both Modern Xposed API 100-102 and Legacy Xposed API 82 layers.
 */
public final class HookBridge {
    private static final ConcurrentHashMap<Executable, HookSlot> SLOTS = new ConcurrentHashMap<>();
    private static final AtomicLong NEXT_HANDLE_ID = new AtomicLong(1);
    private static volatile boolean sHookDebug = false;

    public interface Interceptor {
        Object intercept(InvocationChain chain) throws Throwable;
    }

    public enum ExceptionPolicy {
        DEFAULT,
        PROTECTIVE,
        PASSTHROUGH
    }

    public static final class HookEntry {
        public final long internalId;
        public final String id;
        public final int priority;
        public final ExceptionPolicy exceptionPolicy;
        public final Executable executable;
        public final String modulePackage;
        public volatile Interceptor interceptor;
        public volatile boolean active = true;

        HookEntry(long internalId,
                  String id,
                  int priority,
                  ExceptionPolicy policy,
                  Executable executable,
                  String modulePackage,
                  Interceptor interceptor) {
            this.internalId = internalId;
            this.id = id != null ? id : ("hook-" + internalId);
            this.priority = priority;
            this.exceptionPolicy = policy != null ? policy : ExceptionPolicy.DEFAULT;
            this.executable = executable;
            this.modulePackage = modulePackage != null ? modulePackage : "";
            this.interceptor = interceptor;
        }
    }

    public static final class InvocationChain {
        private final HookSlot slot;
        private final HookEntry[] entries;
        private final int index;
        private final Object thisObject;
        private final Object[] args;
        boolean proceeded = false;
        Object proceedResult = null;
        Throwable proceedThrowable = null;

        InvocationChain(HookSlot slot, HookEntry[] entries, int index, Object thisObject, Object[] args) {
            this.slot = slot;
            this.entries = entries;
            this.index = index;
            this.thisObject = thisObject;
            this.args = args;
        }

        public Executable getExecutable() {
            return slot.target;
        }

        public Object getThisObject() {
            return thisObject;
        }

        public Object[] getArgsArray() {
            return args;
        }

        public Object proceed() throws Throwable {
            return proceedWith(thisObject, args);
        }

        public Object proceed(Object[] newArgs) throws Throwable {
            return proceedWith(thisObject, newArgs != null ? newArgs : new Object[0]);
        }

        public Object proceedWith(Object newThis) throws Throwable {
            return proceedWith(newThis, args);
        }

        public Object proceedWith(Object newThis, Object[] newArgs) throws Throwable {
            Object[] effectiveArgs = newArgs != null ? newArgs : new Object[0];
            this.proceeded = true;
            try {
                Object result = dispatchNext(newThis, effectiveArgs);
                this.proceedResult = result;
                this.proceedThrowable = null;
                return result;
            } catch (Throwable t) {
                this.proceedThrowable = t;
                throw t;
            }
        }

        private Object dispatchNext(Object newThis, Object[] effectiveArgs) throws Throwable {
            for (int i = index; i < entries.length; i++) {
                HookEntry entry = entries[i];
                if (!entry.active) continue;
                Interceptor fn = entry.interceptor;
                if (fn == null) continue;
                InvocationChain next = new InvocationChain(slot, entries, i + 1, newThis, effectiveArgs);
                if (entry.exceptionPolicy == ExceptionPolicy.PROTECTIVE) {
                    try {
                        return fn.intercept(next);
                    } catch (Throwable t) {
                        // CRITICAL: In libxposed API 102 ExceptionMode.PROTECTIVE,
                        // NEVER re-invoke next.proceed() if proceed() ALREADY ran!
                        if (next.proceeded) {
                            if (next.proceedThrowable != null && t == next.proceedThrowable) {
                                throw t;
                            }
                            IpcBridge.sendLog(5, "LSPosed-NG",
                                    "Protective hook caught post-proceed exception in " + entry.id + ": " + t);
                            if (next.proceedThrowable != null) {
                                throw next.proceedThrowable;
                            }
                            return next.proceedResult;
                        }
                        IpcBridge.sendLog(5, "LSPosed-NG",
                                "Protective hook caught pre-proceed exception in " + entry.id + ": " + t);
                        return next.proceed();
                    }
                }
                return fn.intercept(next);
            }
            return slot.invokeBackup(newThis, effectiveArgs);
        }
    }

    public static final class HookSlot {
        public final Executable target;
        public final boolean isStatic;
        public final Method backup;
        private volatile HookEntry[] entries = new HookEntry[0];

        HookSlot(Executable target, Method backup) {
            this.target = target;
            this.isStatic = Modifier.isStatic(target.getModifiers());
            this.backup = backup;
            if (this.backup != null) {
                this.backup.setAccessible(true);
            }
        }

        /**
         * Callback invoked directly by LSPlant generated trampoline.
         * Signature MUST be `public Object callback(Object[] args)`.
         */
        public Object callback(Object[] rawArgs) throws Throwable {
            Object thisObj;
            Object[] callArgs;
            if (isStatic) {
                thisObj = null;
                callArgs = rawArgs != null ? rawArgs : new Object[0];
            } else {
                thisObj = (rawArgs != null && rawArgs.length > 0) ? rawArgs[0] : null;
                if (rawArgs != null && rawArgs.length > 1) {
                    callArgs = new Object[rawArgs.length - 1];
                    System.arraycopy(rawArgs, 1, callArgs, 0, callArgs.length);
                } else {
                    callArgs = new Object[0];
                }
            }
            HookEntry[] snapshot = entries;
            InvocationChain root = new InvocationChain(this, snapshot, 0, thisObj, callArgs);
            return root.proceed();
        }

        public Object invokeBackup(Object thisObj, Object[] args) throws Throwable {
            try {
                return backup.invoke(thisObj, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }

        public Object invokeChainUpTo(int maxPriority, Object thisObj, Object[] args) throws Throwable {
            HookEntry[] cur = entries;
            List<HookEntry> filtered = new ArrayList<>(cur.length);
            for (HookEntry e : cur) {
                if (e.active && e.priority <= maxPriority) {
                    filtered.add(e);
                }
            }
            InvocationChain chain = new InvocationChain(
                    this, filtered.toArray(new HookEntry[0]), 0, thisObj, args != null ? args : new Object[0]);
            return chain.proceed();
        }

        synchronized void addEntry(HookEntry entry) {
            HookEntry[] cur = entries;
            List<HookEntry> copy = new ArrayList<>(cur.length + 1);
            Collections.addAll(copy, cur);
            copy.add(entry);
            // Higher priority runs first (descending order), matching Xposed/libxposed semantics.
            Collections.sort(copy, (a, b) -> Integer.compare(b.priority, a.priority));
            entries = copy.toArray(new HookEntry[0]);
        }

        synchronized void removeEntry(HookEntry entry) {
            entry.active = false;
            HookEntry[] cur = entries;
            List<HookEntry> copy = new ArrayList<>(cur.length);
            for (HookEntry e : cur) {
                if (e != entry && e.active) copy.add(e);
            }
            entries = copy.toArray(new HookEntry[0]);
        }
    }

    private static Method sCallbackMethod;

    static {
        try {
            sCallbackMethod = HookSlot.class.getDeclaredMethod("callback", Object[].class);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static void setHookDebug(boolean enabled) {
        sHookDebug = enabled;
    }

    public static HookEntry registerHook(Executable target,
                                         String id,
                                         int priority,
                                         ExceptionPolicy policy,
                                         String modulePackage,
                                         Interceptor interceptor) {
        if (target == null || interceptor == null) {
            throw new IllegalArgumentException("target and interceptor must be non-null");
        }
        HookSlot slot = SLOTS.computeIfAbsent(target, exec -> {
            // Two-phase: allocate holder first, pass to LSPlant, bind backup
            Holder holder = new Holder();
            Method backup = nativeHookMethod(exec, holder, Holder.CALLBACK);
            if (backup == null) {
                throw new IllegalStateException("LSPlant failed to hook: " + exec);
            }
            HookSlot created = new HookSlot(exec, backup);
            holder.slot = created;
            return created;
        });

        long hid = NEXT_HANDLE_ID.getAndIncrement();
        HookEntry entry = new HookEntry(hid, id, priority, policy, target, modulePackage, interceptor);
        slot.addEntry(entry);

        if (sHookDebug) {
            IpcBridge.recordHookDebug(modulePackage, target.toString(), entry.id, priority, 102);
        }
        return entry;
    }

    public static void unregisterHook(HookEntry entry) {
        if (entry == null) return;
        HookSlot slot = SLOTS.get(entry.executable);
        if (slot != null) {
            slot.removeEntry(entry);
        }
    }

    public static Object invokeOriginal(Executable target, Object thisObj, Object[] args) throws Throwable {
        HookSlot slot = SLOTS.get(target);
        if (slot != null) {
            return slot.invokeBackup(thisObj, args != null ? args : new Object[0]);
        }
        target.setAccessible(true);
        try {
            if (target instanceof Method) {
                return ((Method) target).invoke(thisObj, args);
            } else if (target instanceof Constructor<?>) {
                if (thisObj != null) {
                    return invokeConstructor((Constructor<?>) target, thisObj, args);
                }
                return ((Constructor<?>) target).newInstance(args);
            }
            throw new IllegalArgumentException("Unsupported executable: " + target);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    public static Object invokeSpecial(Method target, Object receiver, Object[] args) throws Throwable {
        if (target == null || receiver == null) {
            throw new IllegalArgumentException("invokeSpecial requires non-null method and receiver");
        }
        if (Modifier.isStatic(target.getModifiers())) {
            return invokeOriginal(target, null, args);
        }
        HookSlot slot = SLOTS.get(target);
        Method toCall = (slot != null && slot.backup != null) ? slot.backup : target;
        Class<?> decl = toCall.getDeclaringClass();
        String shorty = buildShorty(target.getReturnType(), target.getParameterTypes());
        return nativeInvokeNonVirtual(toCall, decl, receiver, shorty, args != null ? args : new Object[0]);
    }

    public static Object invokeConstructor(Constructor<?> ctor, Object instance, Object[] args) throws Throwable {
        if (ctor == null || instance == null) {
            throw new IllegalArgumentException("invokeConstructor requires non-null ctor and instance");
        }
        HookSlot slot = SLOTS.get(ctor);
        if (slot != null && slot.backup != null) {
            return slot.invokeBackup(instance, args != null ? args : new Object[0]);
        }
        String shorty = buildShorty(void.class, ctor.getParameterTypes());
        return nativeInvokeNonVirtual(ctor, ctor.getDeclaringClass(), instance, shorty, args != null ? args : new Object[0]);
    }

    private static String buildShorty(Class<?> retType, Class<?>[] paramTypes) {
        StringBuilder sb = new StringBuilder(1 + (paramTypes != null ? paramTypes.length : 0));
        sb.append(typeChar(retType));
        if (paramTypes != null) {
            for (Class<?> p : paramTypes) {
                sb.append(typeChar(p));
            }
        }
        return sb.toString();
    }

    private static char typeChar(Class<?> c) {
        if (c == void.class) return 'V';
        if (c == boolean.class) return 'Z';
        if (c == byte.class) return 'B';
        if (c == char.class) return 'C';
        if (c == short.class) return 'S';
        if (c == int.class) return 'I';
        if (c == long.class) return 'J';
        if (c == float.class) return 'F';
        if (c == double.class) return 'D';
        return 'L';
    }

    public static Object invokeChain(Executable target, int maxPriority, Object thisObj, Object[] args) throws Throwable {
        HookSlot slot = SLOTS.get(target);
        if (slot != null) {
            return slot.invokeChainUpTo(maxPriority, thisObj, args);
        }
        return invokeOriginal(target, thisObj, args);
    }

    public static final class Holder {
        public volatile HookSlot slot;
        static final Method CALLBACK;

        static {
            try {
                CALLBACK = Holder.class.getDeclaredMethod("callback", Object[].class);
            } catch (NoSuchMethodException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        public Object callback(Object[] args) throws Throwable {
            HookSlot s = this.slot;
            if (s == null) return null;
            return s.callback(args);
        }
    }

    // ---- JNI methods registered by `liblspd_bridge.so` ----
    public static native Method nativeHookMethod(Executable target, Object hookerObject, Method callbackMethod);
    public static native boolean nativeUnhookMethod(Executable target);
    public static native boolean nativeIsHooked(Executable target);
    public static native boolean deoptimizeMethod(Executable target);
    public static native Object allocateObject(Class<?> clazz);
    public static native boolean instanceOf(Object obj, Class<?> clazz);
    public static native boolean setTrusted(Object cookie);
    public static native void trustClassLoader(ClassLoader classLoader);
    public static native boolean makeInheritable(Class<?> clazz);
    public static native int gettid();
    public static native Method findClassInitializer(Class<?> clazz);
    public static native Object nativeInvokeNonVirtual(Executable target, Class<?> declaringClass, Object receiver, String shorty, Object[] args);
    public static native void nativeLoadNativeInit(String apkPath, String nativeLibs);
    public static native void nativeBeginCaptureNativeInit(String libName);
    public static native boolean nativeFinishCaptureNativeInit(String libName);
}
