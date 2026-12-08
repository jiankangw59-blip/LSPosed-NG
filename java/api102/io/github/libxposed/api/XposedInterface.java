package io.github.libxposed.api;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Modern Xposed API 102 interface — exact binary parity with LSPosed v2.2.2-7962.
 */
public interface XposedInterface {
    int API_101 = 101;
    int API_102 = 102;
    int LIB_API = 102;

    int PRIORITY_DEFAULT = 50;
    int PRIORITY_HIGHEST = Integer.MAX_VALUE;
    int PRIORITY_LOWEST = Integer.MIN_VALUE;

    long PROP_CAP_SYSTEM = 1L;
    long PROP_CAP_REMOTE = 2L;
    long PROP_RT_API_PROTECTION = 4L;

    enum ExceptionMode {
        DEFAULT,
        PASSTHROUGH,
        PROTECTIVE
    }

    interface Chain {
        Object getArg(int index);
        List<Object> getArgs();
        Executable getExecutable();
        Object getThisObject();
        Object proceed() throws Throwable;
        Object proceed(Object[] args) throws Throwable;
        Object proceedWith(Object thisObject) throws Throwable;
        Object proceedWith(Object thisObject, Object[] args) throws Throwable;
    }

    @FunctionalInterface
    interface Hooker {
        Object intercept(Chain chain) throws Throwable;
    }

    interface HookHandle {
        Executable getExecutable();
        String getId();
        HookHandle replaceHook(Hooker hooker);
        void unhook();
    }

    interface HookBuilder {
        HookBuilder setPriority(int priority);
        HookBuilder setExceptionMode(ExceptionMode mode);
        HookBuilder setId(String id);
        HookHandle intercept(Hooker hooker);
    }

    interface Invoker<T extends Invoker<T, U>, U extends Executable> {
        interface Type {
            Origin ORIGIN = new Origin();

            final class Origin implements Type {
                public Origin() {}

                @Override
                public boolean equals(Object o) {
                    return o instanceof Origin;
                }

                @Override
                public int hashCode() {
                    return 0x4F524947;
                }

                @Override
                public String toString() {
                    return "Origin";
                }
            }

            final class Chain implements Type {
                public static final Chain FULL = new Chain(PRIORITY_HIGHEST);
                public final int maxPriority;

                public Chain(int maxPriority) {
                    this.maxPriority = maxPriority;
                }

                public int maxPriority() {
                    return maxPriority;
                }

                @Override
                public boolean equals(Object o) {
                    return (o instanceof Chain) && ((Chain) o).maxPriority == maxPriority;
                }

                @Override
                public int hashCode() {
                    return Integer.hashCode(maxPriority);
                }

                @Override
                public String toString() {
                    return "Chain(maxPriority=" + maxPriority + ")";
                }
            }
        }

        T setType(Type type);
        Object invoke(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException;
        Object invokeSpecial(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException;
    }

    interface CtorInvoker<T> extends Invoker<CtorInvoker<T>, Constructor<T>> {
        T newInstance(Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException;
        <U> U newInstanceSpecial(Class<U> subClass, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException;
    }

    int getApiVersion();
    String getFrameworkName();
    String getFrameworkVersion();
    long getFrameworkVersionCode();
    long getFrameworkProperties();

    HookBuilder hook(Executable target);
    HookBuilder hookClassInitializer(Class<?> origin);
    boolean deoptimize(Executable target);

    Invoker<?, Method> getInvoker(Method method);
    <T> CtorInvoker<T> getInvoker(Constructor<T> constructor);

    ApplicationInfo getModuleApplicationInfo();
    SharedPreferences getRemotePreferences(String group);
    String[] listRemoteFiles();
    ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException;

    void log(int priority, String tag, String msg);
    void log(int priority, String tag, String msg, Throwable tr);
}
