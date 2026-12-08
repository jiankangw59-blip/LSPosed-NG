package org.lsposed.ng.api102;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.error.HookFailedError;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.lsposed.ng.core.HookBridge;
import org.lsposed.ng.core.IpcBridge;
import org.lsposed.ng.core.RemotePreferences;

/**
 * Full runtime implementation of Modern Xposed API 102 backed by `HookBridge` (LSPlant)
 * and `IpcBridge` (Rust `lspd`).
 */
public final class ModernXposedImpl implements XposedInterface {
    private final String modulePackage;
    private final ApplicationInfo moduleAppInfo;
    private final boolean defaultProtective;
    private final CopyOnWriteArrayList<HookHandle> activeHandles = new CopyOnWriteArrayList<>();

    public ModernXposedImpl(String modulePackage, String apkPath) {
        this(modulePackage, apkPath, false);
    }

    public ModernXposedImpl(String modulePackage, String apkPath, boolean defaultProtective) {
        this.modulePackage = modulePackage;
        this.defaultProtective = defaultProtective;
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
        this.moduleAppInfo = ai;
    }

    public List<HookHandle> getActiveHandles() {
        return Collections.unmodifiableList(activeHandles);
    }

    public void unhookAll() {
        for (HookHandle h : activeHandles) {
            try {
                h.unhook();
            } catch (Throwable ignored) {
            }
        }
        activeHandles.clear();
    }

    @Override
    public int getApiVersion() {
        return API_102;
    }

    @Override
    public String getFrameworkName() {
        return "LSPosed";
    }

    @Override
    public String getFrameworkVersion() {
        return "2.2.2-ng";
    }

    @Override
    public long getFrameworkVersionCode() {
        return 8000L;
    }

    @Override
    public long getFrameworkProperties() {
        return PROP_CAP_SYSTEM | PROP_CAP_REMOTE | PROP_RT_API_PROTECTION;
    }

    @Override
    public HookBuilder hook(Executable target) {
        if (target == null) {
            throw new IllegalArgumentException("target executable must not be null");
        }
        return new HookBuilderImpl(target);
    }

    @Override
    public HookBuilder hookClassInitializer(Class<?> origin) {
        if (origin == null) {
            throw new IllegalArgumentException("origin class must not be null");
        }
        Method clinit = HookBridge.findClassInitializer(origin);
        if (clinit == null) {
            throw new HookFailedError("Class has no static initializer (<clinit>): " + origin.getName());
        }
        return new HookBuilderImpl(clinit);
    }

    @Override
    public boolean deoptimize(Executable target) {
        return target != null && HookBridge.deoptimizeMethod(target);
    }

    @Override
    public Invoker<?, Method> getInvoker(Method method) {
        if (method == null) throw new IllegalArgumentException("method is null");
        return new MethodInvokerImpl(method);
    }

    @Override
    public <T> CtorInvoker<T> getInvoker(Constructor<T> constructor) {
        if (constructor == null) throw new IllegalArgumentException("constructor is null");
        return new CtorInvokerImpl<>(constructor);
    }

    @Override
    public ApplicationInfo getModuleApplicationInfo() {
        return moduleAppInfo;
    }

    @Override
    public SharedPreferences getRemotePreferences(String group) {
        return new RemotePreferences(modulePackage, group != null ? group : "default");
    }

    @Override
    public String[] listRemoteFiles() {
        return IpcBridge.listRemoteFiles(modulePackage);
    }

    @Override
    public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
        return IpcBridge.openRemoteFile(modulePackage, name);
    }

    @Override
    public void log(int priority, String tag, String msg) {
        String effectiveTag = tag != null ? tag : modulePackage;
        String body = "[" + effectiveTag + "] " + (msg != null ? msg : "");
        IpcBridge.sendLog(priority, "LSPosed-Bridge", body);
    }

    @Override
    public void log(int priority, String tag, String msg, Throwable tr) {
        String full = (msg != null ? msg : "") + "\n" + Log.getStackTraceString(tr);
        log(priority, tag, full);
    }

    private HookBridge.ExceptionPolicy mapPolicy(ExceptionMode mode) {
        if (mode == ExceptionMode.PROTECTIVE) return HookBridge.ExceptionPolicy.PROTECTIVE;
        if (mode == ExceptionMode.PASSTHROUGH) return HookBridge.ExceptionPolicy.PASSTHROUGH;
        return defaultProtective ? HookBridge.ExceptionPolicy.PROTECTIVE : HookBridge.ExceptionPolicy.DEFAULT;
    }

    private static final class ChainAdapter implements Chain {
        private final HookBridge.InvocationChain inner;

        ChainAdapter(HookBridge.InvocationChain inner) {
            this.inner = inner;
        }

        @Override
        public Object getArg(int index) {
            return inner.getArgsArray()[index];
        }

        @Override
        public List<Object> getArgs() {
            return Collections.unmodifiableList(Arrays.asList(inner.getArgsArray()));
        }

        @Override
        public Executable getExecutable() {
            return inner.getExecutable();
        }

        @Override
        public Object getThisObject() {
            return inner.getThisObject();
        }

        @Override
        public Object proceed() throws Throwable {
            return inner.proceed();
        }

        @Override
        public Object proceed(Object[] args) throws Throwable {
            return inner.proceed(args);
        }

        @Override
        public Object proceedWith(Object thisObject) throws Throwable {
            return inner.proceedWith(thisObject);
        }

        @Override
        public Object proceedWith(Object thisObject, Object[] args) throws Throwable {
            return inner.proceedWith(thisObject, args);
        }
    }

    private final class HookHandleImpl implements HookHandle {
        private final HookBridge.HookEntry entry;

        HookHandleImpl(HookBridge.HookEntry entry) {
            this.entry = entry;
        }

        @Override
        public Executable getExecutable() {
            return entry.executable;
        }

        @Override
        public String getId() {
            return entry.id;
        }

        @Override
        public HookHandle replaceHook(Hooker hooker) {
            if (hooker == null) throw new IllegalArgumentException("hooker must not be null");
            entry.interceptor = c -> hooker.intercept(new ChainAdapter(c));
            return this;
        }

        @Override
        public void unhook() {
            HookBridge.unregisterHook(entry);
            activeHandles.remove(this);
        }
    }

    private final class HookBuilderImpl implements HookBuilder {
        private final Executable target;
        private int priority = PRIORITY_DEFAULT;
        private ExceptionMode exceptionMode = ExceptionMode.DEFAULT;
        private String id = null;

        HookBuilderImpl(Executable target) {
            this.target = target;
        }

        @Override
        public HookBuilder setPriority(int priority) {
            this.priority = priority;
            return this;
        }

        @Override
        public HookBuilder setExceptionMode(ExceptionMode mode) {
            this.exceptionMode = mode != null ? mode : ExceptionMode.DEFAULT;
            return this;
        }

        @Override
        public HookBuilder setId(String id) {
            this.id = id;
            return this;
        }

        @Override
        public HookHandle intercept(Hooker hooker) {
            if (hooker == null) throw new IllegalArgumentException("hooker must not be null");
            try {
                HookBridge.HookEntry entry = HookBridge.registerHook(
                        target,
                        id,
                        priority,
                        mapPolicy(exceptionMode),
                        modulePackage,
                        c -> hooker.intercept(new ChainAdapter(c)));
                HookHandle handle = new HookHandleImpl(entry);
                activeHandles.add(handle);
                return handle;
            } catch (Throwable t) {
                throw new HookFailedError("Failed to hook " + target, t);
            }
        }
    }

    private static final class MethodInvokerImpl implements Invoker<MethodInvokerImpl, Method> {
        private final Method method;
        private Type type = Type.ORIGIN;

        MethodInvokerImpl(Method method) {
            this.method = method;
        }

        @Override
        public MethodInvokerImpl setType(Type type) {
            this.type = type != null ? type : Type.ORIGIN;
            return this;
        }

        @Override
        public Object invoke(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            try {
                if (type instanceof Type.Chain) {
                    return HookBridge.invokeChain(method, ((Type.Chain) type).maxPriority(), thisObject, args);
                }
                return HookBridge.invokeOriginal(method, thisObject, args);
            } catch (Throwable t) {
                throw new InvocationTargetException(t);
            }
        }

        @Override
        public Object invokeSpecial(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            return invoke(thisObject, args);
        }
    }

    private static final class CtorInvokerImpl<T> implements CtorInvoker<T> {
        private final Constructor<T> ctor;
        private Type type = Type.ORIGIN;

        CtorInvokerImpl(Constructor<T> ctor) {
            this.ctor = ctor;
        }

        @Override
        public CtorInvoker<T> setType(Type type) {
            this.type = type != null ? type : Type.ORIGIN;
            return this;
        }

        @Override
        public Object invoke(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            try {
                if (type instanceof Type.Chain) {
                    return HookBridge.invokeChain(ctor, ((Type.Chain) type).maxPriority(), thisObject, args);
                }
                return HookBridge.invokeOriginal(ctor, thisObject, args);
            } catch (Throwable t) {
                throw new InvocationTargetException(t);
            }
        }

        @Override
        public Object invokeSpecial(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            return invoke(thisObject, args);
        }

        @SuppressWarnings("unchecked")
        @Override
        public T newInstance(Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException {
            T instance = (T) HookBridge.allocateObject(ctor.getDeclaringClass());
            invoke(instance, args);
            return instance;
        }

        @SuppressWarnings("unchecked")
        @Override
        public <U> U newInstanceSpecial(Class<U> subClass, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException {
            U instance = (U) HookBridge.allocateObject(subClass);
            invokeSpecial(instance, args);
            return instance;
        }
    }
}
