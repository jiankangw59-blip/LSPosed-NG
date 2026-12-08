package de.robv.android.xposed;

import android.content.res.Resources;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.WeakHashMap;

/**
 * Full-compatibility Legacy Xposed API 82 reflection helpers.
 */
public final class XposedHelpers {
    private static final WeakHashMap<Object, HashMap<String, Object>> ADDITIONAL_FIELDS = new WeakHashMap<>();

    private XposedHelpers() {}

    public static final class ClassNotFoundError extends Error {
        public ClassNotFoundError(Throwable cause) { super(cause); }
        public ClassNotFoundError(String message, Throwable cause) { super(message, cause); }
    }

    public static final class InvocationTargetError extends Error {
        public InvocationTargetError(Throwable cause) { super(cause); }
    }

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        if ("boolean".equals(className)) return boolean.class;
        if ("byte".equals(className)) return byte.class;
        if ("short".equals(className)) return short.class;
        if ("char".equals(className)) return char.class;
        if ("int".equals(className)) return int.class;
        if ("long".equals(className)) return long.class;
        if ("float".equals(className)) return float.class;
        if ("double".equals(className)) return double.class;
        if ("void".equals(className)) return void.class;
        ClassLoader cl = classLoader != null ? classLoader : XposedBridge.BOOTCLASSLOADER;
        try {
            return Class.forName(className, false, cl);
        } catch (ClassNotFoundException e) {
            throw new ClassNotFoundError(e);
        }
    }

    public static Class<?> findClassIfExists(String className, ClassLoader classLoader) {
        try {
            return findClass(className, classLoader);
        } catch (ClassNotFoundError e) {
            return null;
        }
    }

    public static Field findField(Class<?> clazz, String fieldName) {
        Field f = findFieldIfExists(clazz, fieldName);
        if (f == null) throw new NoSuchFieldError(clazz.getName() + "#" + fieldName);
        return f;
    }

    public static Field findFieldIfExists(Class<?> clazz, String fieldName) {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    public static Field findFirstFieldByExactType(Class<?> clazz, Class<?> type) {
        Class<?> cur = clazz;
        while (cur != null) {
            for (Field f : cur.getDeclaredFields()) {
                if (f.getType() == type) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        throw new NoSuchFieldError("Field of type " + type.getName() + " in " + clazz.getName());
    }

    public static Object getObjectField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).get(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setObjectField(Object obj, String fieldName, Object value) {
        try { findField(obj.getClass(), fieldName).set(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static boolean getBooleanField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getBoolean(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setBooleanField(Object obj, String fieldName, boolean value) {
        try { findField(obj.getClass(), fieldName).setBoolean(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static byte getByteField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getByte(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setByteField(Object obj, String fieldName, byte value) {
        try { findField(obj.getClass(), fieldName).setByte(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static char getCharField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getChar(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setCharField(Object obj, String fieldName, char value) {
        try { findField(obj.getClass(), fieldName).setChar(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static short getShortField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getShort(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setShortField(Object obj, String fieldName, short value) {
        try { findField(obj.getClass(), fieldName).setShort(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static int getIntField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getInt(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setIntField(Object obj, String fieldName, int value) {
        try { findField(obj.getClass(), fieldName).setInt(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static long getLongField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getLong(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setLongField(Object obj, String fieldName, long value) {
        try { findField(obj.getClass(), fieldName).setLong(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static float getFloatField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getFloat(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setFloatField(Object obj, String fieldName, float value) {
        try { findField(obj.getClass(), fieldName).setFloat(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static double getDoubleField(Object obj, String fieldName) {
        try { return findField(obj.getClass(), fieldName).getDouble(obj); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setDoubleField(Object obj, String fieldName, double value) {
        try { findField(obj.getClass(), fieldName).setDouble(obj, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }

    public static Object getStaticObjectField(Class<?> clazz, String fieldName) {
        try { return findField(clazz, fieldName).get(null); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setStaticObjectField(Class<?> clazz, String fieldName, Object value) {
        try { findField(clazz, fieldName).set(null, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static boolean getStaticBooleanField(Class<?> clazz, String fieldName) {
        try { return findField(clazz, fieldName).getBoolean(null); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setStaticBooleanField(Class<?> clazz, String fieldName, boolean value) {
        try { findField(clazz, fieldName).setBoolean(null, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static int getStaticIntField(Class<?> clazz, String fieldName) {
        try { return findField(clazz, fieldName).getInt(null); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setStaticIntField(Class<?> clazz, String fieldName, int value) {
        try { findField(clazz, fieldName).setInt(null, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static long getStaticLongField(Class<?> clazz, String fieldName) {
        try { return findField(clazz, fieldName).getLong(null); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setStaticLongField(Class<?> clazz, String fieldName, long value) {
        try { findField(clazz, fieldName).setLong(null, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static float getStaticFloatField(Class<?> clazz, String fieldName) {
        try { return findField(clazz, fieldName).getFloat(null); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setStaticFloatField(Class<?> clazz, String fieldName, float value) {
        try { findField(clazz, fieldName).setFloat(null, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static double getStaticDoubleField(Class<?> clazz, String fieldName) {
        try { return findField(clazz, fieldName).getDouble(null); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }
    public static void setStaticDoubleField(Class<?> clazz, String fieldName, double value) {
        try { findField(clazz, fieldName).setDouble(null, value); }
        catch (IllegalAccessException e) { throw new IllegalAccessError(e.getMessage()); }
    }

    public static Method findMethodExact(Class<?> clazz, String methodName, Object... parameterTypes) {
        Class<?>[] types = getParameterClasses(clazz.getClassLoader(), parameterTypes);
        return findMethodExact(clazz, methodName, types);
    }

    public static Method findMethodExact(String className, ClassLoader cl, String methodName, Object... parameterTypes) {
        return findMethodExact(findClass(className, cl), methodName, parameterTypes);
    }

    public static Method findMethodExact(Class<?> clazz, String methodName, Class<?>... parameterTypes) {
        Method m = findMethodExactIfExists(clazz, methodName, parameterTypes);
        if (m == null) throw new NoSuchMethodError(clazz.getName() + "#" + methodName);
        return m;
    }

    public static Method findMethodExactIfExists(Class<?> clazz, String methodName, Object... parameterTypes) {
        Class<?>[] types = getParameterClasses(clazz.getClassLoader(), parameterTypes);
        return findMethodExactIfExists(clazz, methodName, types);
    }

    public static Method findMethodExactIfExists(String className, ClassLoader cl, String methodName, Object... parameterTypes) {
        Class<?> c = findClassIfExists(className, cl);
        return c != null ? findMethodExactIfExists(c, methodName, parameterTypes) : null;
    }

    public static Method findMethodExactIfExists(Class<?> clazz, String methodName, Class<?>... parameterTypes) {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(methodName, parameterTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    public static Method findMethodBestMatch(Class<?> clazz, String methodName, Class<?>... parameterTypes) {
        Method exact = findMethodExactIfExists(clazz, methodName, parameterTypes);
        if (exact != null) return exact;
        Class<?> cur = clazz;
        while (cur != null) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                if (isAssignable(parameterTypes, m.getParameterTypes())) {
                    m.setAccessible(true);
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        throw new NoSuchMethodError(clazz.getName() + "#" + methodName);
    }

    public static Method findMethodBestMatch(Class<?> clazz, String methodName, Object... args) {
        return findMethodBestMatch(clazz, methodName, getParameterTypes(args));
    }

    public static Constructor<?> findConstructorExact(Class<?> clazz, Object... parameterTypes) {
        Class<?>[] types = getParameterClasses(clazz.getClassLoader(), parameterTypes);
        try {
            Constructor<?> c = clazz.getDeclaredConstructor(types);
            c.setAccessible(true);
            return c;
        } catch (NoSuchMethodException e) {
            throw new NoSuchMethodError(clazz.getName() + "#<init>");
        }
    }

    public static Constructor<?> findConstructorBestMatch(Class<?> clazz, Class<?>... parameterTypes) {
        try {
            Constructor<?> exact = clazz.getDeclaredConstructor(parameterTypes);
            exact.setAccessible(true);
            return exact;
        } catch (NoSuchMethodException ignored) {}
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            if (isAssignable(parameterTypes, c.getParameterTypes())) {
                c.setAccessible(true);
                return c;
            }
        }
        throw new NoSuchMethodError(clazz.getName() + "#<init>");
    }

    public static Constructor<?> findConstructorBestMatch(Class<?> clazz, Object... args) {
        return findConstructorBestMatch(clazz, getParameterTypes(args));
    }

    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
        if (parameterTypesAndCallback.length == 0 ||
                !(parameterTypesAndCallback[parameterTypesAndCallback.length - 1] instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("no callback defined");
        }
        XC_MethodHook cb = (XC_MethodHook) parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        Object[] paramTypes = new Object[parameterTypesAndCallback.length - 1];
        System.arraycopy(parameterTypesAndCallback, 0, paramTypes, 0, paramTypes.length);
        Method m = findMethodExact(clazz, methodName, paramTypes);
        return XposedBridge.hookMethod(m, cb);
    }

    public static XC_MethodHook.Unhook findAndHookMethod(String className, ClassLoader classLoader, String methodName, Object... parameterTypesAndCallback) {
        return findAndHookMethod(findClass(className, classLoader), methodName, parameterTypesAndCallback);
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(Class<?> clazz, Object... parameterTypesAndCallback) {
        if (parameterTypesAndCallback.length == 0 ||
                !(parameterTypesAndCallback[parameterTypesAndCallback.length - 1] instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("no callback defined");
        }
        XC_MethodHook cb = (XC_MethodHook) parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        Object[] paramTypes = new Object[parameterTypesAndCallback.length - 1];
        System.arraycopy(parameterTypesAndCallback, 0, paramTypes, 0, paramTypes.length);
        Constructor<?> c = findConstructorExact(clazz, paramTypes);
        return XposedBridge.hookMethod(c, cb);
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(String className, ClassLoader classLoader, Object... parameterTypesAndCallback) {
        return findAndHookConstructor(findClass(className, classLoader), parameterTypesAndCallback);
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        try {
            return findMethodBestMatch(obj.getClass(), methodName, args).invoke(obj, args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object callMethod(Object obj, String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            return findMethodBestMatch(obj.getClass(), methodName, parameterTypes).invoke(obj, args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        try {
            return findMethodBestMatch(clazz, methodName, args).invoke(null, args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            return findMethodBestMatch(clazz, methodName, parameterTypes).invoke(null, args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object newInstance(Class<?> clazz, Object... args) {
        try {
            return findConstructorBestMatch(clazz, args).newInstance(args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InstantiationException e) {
            throw new InstantiationError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object newInstance(Class<?> clazz, Class<?>[] parameterTypes, Object... args) {
        try {
            return findConstructorBestMatch(clazz, parameterTypes).newInstance(args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InstantiationException e) {
            throw new InstantiationError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object setAdditionalInstanceField(Object obj, String key, Object value) {
        if (obj == null || key == null) throw new NullPointerException();
        HashMap<String, Object> fields;
        synchronized (ADDITIONAL_FIELDS) {
            fields = ADDITIONAL_FIELDS.computeIfAbsent(obj, k -> new HashMap<>());
        }
        synchronized (fields) {
            return fields.put(key, value);
        }
    }

    public static Object getAdditionalInstanceField(Object obj, String key) {
        if (obj == null || key == null) throw new NullPointerException();
        HashMap<String, Object> fields;
        synchronized (ADDITIONAL_FIELDS) {
            fields = ADDITIONAL_FIELDS.get(obj);
        }
        if (fields == null) return null;
        synchronized (fields) {
            return fields.get(key);
        }
    }

    public static Object removeAdditionalInstanceField(Object obj, String key) {
        if (obj == null || key == null) throw new NullPointerException();
        HashMap<String, Object> fields;
        synchronized (ADDITIONAL_FIELDS) {
            fields = ADDITIONAL_FIELDS.get(obj);
        }
        if (fields == null) return null;
        synchronized (fields) {
            return fields.remove(key);
        }
    }

    public static Object setAdditionalStaticField(Class<?> clazz, String key, Object value) {
        return setAdditionalInstanceField(clazz, key, value);
    }

    public static Object getAdditionalStaticField(Class<?> clazz, String key) {
        return getAdditionalInstanceField(clazz, key);
    }

    public static Class<?>[] getParameterTypes(Object... args) {
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] != null ? args[i].getClass() : null;
        }
        return types;
    }

    public static Class<?>[] getClassesAsArray(Class<?>... clazzes) {
        return clazzes;
    }

    public static byte[] assetAsByteArray(Resources res, String path) throws IOException {
        try (InputStream is = res.getAssets().open(path)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    public static String getMD5Sum(String file) throws IOException {
        try (InputStream is = new java.io.FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static Class<?>[] getParameterClasses(ClassLoader cl, Object[] raw) {
        Class<?>[] out = new Class<?>[raw.length];
        for (int i = 0; i < raw.length; i++) {
            Object item = raw[i];
            if (item instanceof Class<?>) {
                out[i] = (Class<?>) item;
            } else if (item instanceof String) {
                out[i] = findClass((String) item, cl);
            } else {
                throw new IllegalArgumentException("parameter type must be Class or String: " + item);
            }
        }
        return out;
    }

    private static boolean isAssignable(Class<?>[] actual, Class<?>[] formal) {
        if (actual.length != formal.length) return false;
        for (int i = 0; i < actual.length; i++) {
            Class<?> a = actual[i];
            Class<?> f = formal[i];
            if (a == null) {
                if (f.isPrimitive()) return false;
                continue;
            }
            if (f.isAssignableFrom(a)) continue;
            if (f.isPrimitive() && wrap(f) == a) continue;
            if (a.isPrimitive() && wrap(a) == f) continue;
            return false;
        }
        return true;
    }

    private static Class<?> wrap(Class<?> p) {
        if (p == boolean.class) return Boolean.class;
        if (p == byte.class) return Byte.class;
        if (p == char.class) return Character.class;
        if (p == short.class) return Short.class;
        if (p == int.class) return Integer.class;
        if (p == long.class) return Long.class;
        if (p == float.class) return Float.class;
        if (p == double.class) return Double.class;
        return p;
    }
}
