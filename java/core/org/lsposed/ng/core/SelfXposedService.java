package org.lsposed.ng.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-process `io.github.libxposed.service.IXposedService` Binder + legacy `MODE_WORLD_READABLE`
 * compatibility bridge injected ONLY into an enabled Xposed module's OWN app process.
 *
 * 100% wire-compatible with LSPosed IT v2.2.2-7962 (`libxposed:service` API 100-102):
 *   - Module UI apps immediately connect (`XposedServiceHelper.onBinderReceived`) and show "已激活/已连接"
 *   - `requestRemotePreferences` serves all preloaded `module_configs` + XML prefs
 *   - `updateRemotePreferences` updates memory + persists to `__lspn_rp_<group>.xml` in the module's
 *     own writable `shared_prefs` directory, which Rust `lspd` automatically overlays for target apps!
 */
public final class SelfXposedService extends Binder {
    private static final String DESCRIPTOR = "io.github.libxposed.service.IXposedService";

    private static final int TRANSACTION_getApiVersion = 2;
    private static final int TRANSACTION_getFrameworkName = 3;
    private static final int TRANSACTION_getFrameworkVersion = 4;
    private static final int TRANSACTION_getFrameworkVersionCode = 5;
    private static final int TRANSACTION_getFrameworkProperties = 6;
    private static final int TRANSACTION_getScope = 11;
    private static final int TRANSACTION_requestScope = 12;
    private static final int TRANSACTION_removeScope = 13;
    private static final int TRANSACTION_getRunningTargets = 14;
    private static final int TRANSACTION_hotReloadModule = 15;
    private static final int TRANSACTION_requestRemotePreferences = 21;
    private static final int TRANSACTION_updateRemotePreferences = 22;
    private static final int TRANSACTION_deleteRemotePreferences = 23;
    private static final int TRANSACTION_listRemoteFiles = 31;
    private static final int TRANSACTION_openRemoteFile = 32;
    private static final int TRANSACTION_deleteRemoteFile = 33;

    private static final long FRAMEWORK_PROPS = 1L | 2L | 4L; // CAP_SYSTEM | CAP_REMOTE | RT_API_PROTECTION

    private static volatile boolean sModeHookInstalled = false;
    private static volatile boolean sDelivered = false;

    private final String modulePkg;
    private final List<String> scopeList;
    private final ConcurrentHashMap<String, HashMap<String, Object>> livePrefs = new ConcurrentHashMap<>();

    private SelfXposedService(String modulePkg, List<String> scopeList) {
        this.modulePkg = modulePkg;
        this.scopeList = new ArrayList<>(scopeList);
    }

    /**
     * Allow `Context.MODE_WORLD_READABLE` in legacy API 82 module apps without throwing SecurityException.
     */
    public static void installContextModeHook() {
        if (sModeHookInstalled) return;
        sModeHookInstalled = true;
        try {
            Class<?> ctxImpl = Class.forName("android.app.ContextImpl");
            for (Method m : ctxImpl.getDeclaredMethods()) {
                if ("checkMode".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:check-mode", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> null);
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Deliver our `IXposedService` Binder to the module's own process once its ClassLoader is ready.
     *
     * Matches official LSPosed v2.2.2's canonical `libxposed:service` delivery:
     *   1. Primary: `io.github.libxposed.service.XposedProvider.call("SendBinder", null, { "binder": service })`
     *      (works on ALL API 101/102 modules, including R8-obfuscated apps like OShin where
     *      `XposedServiceHelper` is renamed/shrunk, and caches the binder for late `registerListener`!)
     *   2. Fallback: `io.github.libxposed.service.XposedServiceHelper.onBinderReceived(IBinder)`
     *      (for legacy API 100 modules without `XposedProvider`).
     */
    public static void deliverIfPresent(ClassLoader appCl, String modulePkg) {
        if (sDelivered || appCl == null || modulePkg == null || modulePkg.isEmpty()) return;

        IBinder service = BridgeHub.clientGetSelfService(modulePkg);
        boolean viaHub = (service != null);
        if (service == null) {
            List<String> scope = RemotePreferences.getPreloadedSelfScope(modulePkg);
            service = new SelfXposedService(modulePkg, scope);
        }

        // Path 1: Canonical libxposed:service 101/102 XposedProvider.call("SendBinder", ...)
        try {
            Class<?> provCls = appCl.loadClass("io.github.libxposed.service.XposedProvider");
            java.lang.reflect.Constructor<?> ctor = provCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object prov = ctor.newInstance();
            Method callMethod = provCls.getMethod("call", String.class, String.class, Bundle.class);
            Bundle extras = new Bundle();
            extras.putBinder("binder", service);
            sDelivered = true;
            callMethod.invoke(prov, "SendBinder", null, extras);
            IpcBridge.sendLog(4, "LSPosed-NG",
                    "Delivered IXposedService via XposedProvider to self-module " + modulePkg + " (viaHub=" + viaHub + ")");
            return;
        } catch (ClassNotFoundException ignored) {
            // Try legacy XposedServiceHelper below
        } catch (Throwable t) {
            sDelivered = false;
            IpcBridge.sendLog(5, "LSPosed-NG",
                    "XposedProvider delivery fallback for " + modulePkg + ": " + t);
        }

        // Path 2: Legacy libxposed:service 100 XposedServiceHelper.onBinderReceived(IBinder)
        try {
            Class<?> helperCls = appCl.loadClass("io.github.libxposed.service.XposedServiceHelper");
            Method onBinder = helperCls.getDeclaredMethod("onBinderReceived", IBinder.class);
            onBinder.setAccessible(true);
            sDelivered = true;
            onBinder.invoke(null, service);
            IpcBridge.sendLog(4, "LSPosed-NG",
                    "Delivered IXposedService via XposedServiceHelper to self-module " + modulePkg + " (viaHub=" + viaHub + ")");
        } catch (ClassNotFoundException ignored) {
            // Legacy API 82 module without libxposed:service — MODE_WORLD_READABLE hook suffices.
        } catch (Throwable t) {
            sDelivered = false;
            IpcBridge.sendLog(5, "LSPosed-NG",
                    "SelfXposedService delivery skipped for " + modulePkg + ": " + t);
        }
    }

    private HashMap<String, Object> getOrLoadGroup(String group) {
        String g = group != null ? group : "default";
        return livePrefs.computeIfAbsent(g, key -> {
            RemotePreferences rp = new RemotePreferences(modulePkg, key);
            return new HashMap<>(rp.getAll());
        });
    }

    private void persistGroupToLocalSp(String group, Map<String, Object> map) {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method curApp = atCls.getDeclaredMethod("currentApplication");
            Context ctx = (Context) curApp.invoke(null);
            if (ctx == null) return;
            String spName = "__lspn_rp_" + group.replace("/", "__SLASH__").replace("\\", "__BSLASH__");
            SharedPreferences sp = ctx.getSharedPreferences(spName, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            ed.clear();
            for (Map.Entry<String, Object> e : map.entrySet()) {
                String k = e.getKey();
                Object v = e.getValue();
                if (v instanceof Boolean) ed.putBoolean(k, (Boolean) v);
                else if (v instanceof Integer) ed.putInt(k, (Integer) v);
                else if (v instanceof Long) ed.putLong(k, (Long) v);
                else if (v instanceof Float) ed.putFloat(k, (Float) v);
                else if (v instanceof String) ed.putString(k, (String) v);
                else if (v instanceof Set<?>) {
                    Set<String> ss = new HashSet<>();
                    for (Object o : (Set<?>) v) if (o != null) ss.add(String.valueOf(o));
                    ed.putStringSet(k, ss);
                }
            }
            ed.apply();
        } catch (Throwable ignored) {
        }
    }

    private File getRemoteFilesDir() {
        File dir = new File("/data/user/0/" + modulePkg + "/files/lspn_remote");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @SuppressWarnings("unchecked")
    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            reply.writeString(DESCRIPTOR);
            return true;
        }
        try {
            switch (code) {
                case TRANSACTION_getApiVersion:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    reply.writeInt(102);
                    return true;

                case TRANSACTION_getFrameworkName:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    reply.writeString("LSPosed");
                    return true;

                case TRANSACTION_getFrameworkVersion:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    reply.writeString("2.2.2-ng");
                    return true;

                case TRANSACTION_getFrameworkVersionCode:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    reply.writeLong(8000L);
                    return true;

                case TRANSACTION_getFrameworkProperties:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    reply.writeLong(FRAMEWORK_PROPS);
                    return true;

                case TRANSACTION_getScope:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    synchronized (scopeList) {
                        reply.writeStringList(scopeList);
                    }
                    return true;

                case TRANSACTION_requestScope: {
                    data.enforceInterface(DESCRIPTOR);
                    List<String> req = data.createStringArrayList();
                    IBinder cb = data.readStrongBinder();
                    reply.writeNoException();
                    if (cb != null) {
                        Parcel p = Parcel.obtain();
                        try {
                            p.writeInterfaceToken("io.github.libxposed.service.IXposedScopeCallback");
                            p.writeStringList(req != null ? req : Collections.emptyList());
                            cb.transact(1, p, null, IBinder.FLAG_ONEWAY);
                        } catch (Throwable ignored) {
                        } finally {
                            p.recycle();
                        }
                    }
                    return true;
                }

                case TRANSACTION_removeScope: {
                    data.enforceInterface(DESCRIPTOR);
                    List<String> rem = data.createStringArrayList();
                    if (rem != null) {
                        synchronized (scopeList) {
                            scopeList.removeAll(rem);
                        }
                    }
                    reply.writeNoException();
                    return true;
                }

                case TRANSACTION_getRunningTargets:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    reply.writeInt(0);
                    return true;

                case TRANSACTION_hotReloadModule:
                    data.enforceInterface(DESCRIPTOR);
                    reply.writeNoException();
                    return true;

                case TRANSACTION_requestRemotePreferences: {
                    data.enforceInterface(DESCRIPTOR);
                    String group = data.readString();
                    HashMap<String, Object> map = new HashMap<>(getOrLoadGroup(group));
                    Bundle b = new Bundle();
                    b.putSerializable("map", map);
                    reply.writeNoException();
                    reply.writeInt(1);
                    b.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    return true;
                }

                case TRANSACTION_updateRemotePreferences: {
                    data.enforceInterface(DESCRIPTOR);
                    String group = data.readString();
                    Bundle diff = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                    if (group != null && diff != null) {
                        HashMap<String, Object> map = getOrLoadGroup(group);
                        synchronized (map) {
                            if (diff.getBoolean("clear", false)) {
                                map.clear();
                            }
                            Object delObj = diff.get("delete");
                            if (delObj instanceof Iterable<?>) {
                                for (Object k : (Iterable<?>) delObj) {
                                    if (k != null) map.remove(String.valueOf(k));
                                }
                            } else if (delObj instanceof String[]) {
                                for (String k : (String[]) delObj) map.remove(k);
                            }
                            Object putObj = diff.get("put");
                            if (putObj instanceof Map<?, ?>) {
                                for (Map.Entry<?, ?> e : ((Map<?, ?>) putObj).entrySet()) {
                                    if (e.getKey() != null) {
                                        if (e.getValue() == null) map.remove(String.valueOf(e.getKey()));
                                        else map.put(String.valueOf(e.getKey()), e.getValue());
                                    }
                                }
                            } else if (putObj instanceof Bundle) {
                                Bundle pb = (Bundle) putObj;
                                for (String k : pb.keySet()) {
                                    Object v = pb.get(k);
                                    if (v == null) map.remove(k);
                                    else map.put(k, v);
                                }
                            }
                            persistGroupToLocalSp(group, map);
                        }
                    }
                    reply.writeNoException();
                    return true;
                }

                case TRANSACTION_deleteRemotePreferences: {
                    data.enforceInterface(DESCRIPTOR);
                    String group = data.readString();
                    if (group != null) {
                        livePrefs.remove(group);
                        persistGroupToLocalSp(group, Collections.emptyMap());
                    }
                    reply.writeNoException();
                    return true;
                }

                case TRANSACTION_listRemoteFiles: {
                    data.enforceInterface(DESCRIPTOR);
                    File dir = getRemoteFilesDir();
                    String[] names = dir.list();
                    reply.writeNoException();
                    reply.writeStringArray(names != null ? names : new String[0]);
                    return true;
                }

                case TRANSACTION_openRemoteFile: {
                    data.enforceInterface(DESCRIPTOR);
                    String name = data.readString();
                    ParcelFileDescriptor pfd = null;
                    if (name != null && !name.isEmpty() && !name.contains("/") && !name.contains("..")) {
                        File f = new File(getRemoteFilesDir(), name);
                        try {
                            if (!f.exists()) f.createNewFile();
                            pfd = ParcelFileDescriptor.open(f,
                                    ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE);
                        } catch (Throwable ignored) {
                        }
                    }
                    reply.writeNoException();
                    if (pfd != null) {
                        reply.writeInt(1);
                        pfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    } else {
                        reply.writeInt(0);
                    }
                    return true;
                }

                case TRANSACTION_deleteRemoteFile: {
                    data.enforceInterface(DESCRIPTOR);
                    String name = data.readString();
                    boolean deleted = false;
                    if (name != null && !name.isEmpty() && !name.contains("/") && !name.contains("..")) {
                        deleted = new File(getRemoteFilesDir(), name).delete();
                    }
                    reply.writeNoException();
                    reply.writeInt(deleted ? 1 : 0);
                    return true;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "SelfXposedService onTransact(" + code + ") error: " + t);
        }
        return super.onTransact(code, data, reply, flags);
    }
}
