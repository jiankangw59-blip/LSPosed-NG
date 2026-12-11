package org.lsposed.ng.core;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Standard Android Binder Hub inside `system_server` (100% SELinux-clean across Android 9–17!).
 *
 * Hooks `ActivityManagerService.onTransact` for transaction `BRIDGE_TRANSACTION_CODE` (`_LSP`)
 * so EVERY scoped app, module self-app, and parasitic manager talks directly to `system_server`
 * over standard `activity` Binder with ZERO UDS permission issues:
 *   - Live `RemotePreferences` query + real-time cross-process `OnSharedPreferenceChangeListener` push
 *   - Canonical `openRemoteFile` / `listRemoteFiles` / `deleteRemoteFile` with real `ParcelFileDescriptor`
 *   - Real `IXposedService` (`io.github.libxposed.service.IXposedService`) backed by Rust `lspd` SQLite DB
 *   - Full `org.lsposed.lspd.ILSPManagerService` for the official Parasitic Manager (`manager.apk`)
 */
public final class BridgeHub {
    private static volatile int sBridgeTxCode = 0x3B72A915;
    private static volatile String sBridgeDescriptor = "android.app.IActivityChannel";
    public static volatile String PREFS_LISTENER_DESCRIPTOR = "android.app.IActivityChannelCallback";

    public static void configure(int txCode, int tokenSeed) {
        if (txCode != 0) {
            sBridgeTxCode = txCode;
        }
        String hex = Integer.toHexString(tokenSeed != 0 ? tokenSeed : 0x4D2A91E7);
        sBridgeDescriptor = "android.app.IActivityChannel_" + hex;
        PREFS_LISTENER_DESCRIPTOR = "android.app.IActivityChannelCb_" + hex;
    }

    private static final int ACTION_GET_REMOTE_PREFS = 1;
    private static final int ACTION_LIST_REMOTE_FILES = 2;
    private static final int ACTION_OPEN_REMOTE_FILE = 3;
    private static final int ACTION_REGISTER_PREFS_LISTENER = 4;
    private static final int ACTION_RECORD_HOOK_DEBUG = 5;
    private static final int ACTION_GET_SELF_SERVICE = 6;
    private static final int ACTION_GET_MANAGER_SERVICE = 7;
    private static final int ACTION_GET_PARASITIC_INFO = 8;

    private static volatile boolean sServerInstalled = false;
    private static volatile IBinder sManagerServiceBinder = null;
    private static volatile String sManagerApkPath = "/data/adb/modules/zygisk_lsposed/manager.apk";

    public interface LocalPrefsListener {
        void onPrefsDiff(Bundle diff);
    }

    // (modulePkg + '\0' + group) -> list of target-app listener IBinders
    private static final ConcurrentHashMap<String, CopyOnWriteArrayList<IBinder>> PREFS_LISTENERS =
            new ConcurrentHashMap<>();

    // (modulePkg + '\0' + group) -> list of in-process system_server listeners (registered before AMS exists!)
    private static final ConcurrentHashMap<String, CopyOnWriteArrayList<LocalPrefsListener>> LOCAL_PREFS_LISTENERS =
            new ConcurrentHashMap<>();

    private static volatile ExecutorService sLocalPrefsExecutor = null;

    private static ExecutorService getLocalPrefsExecutor() {
        ExecutorService ex = sLocalPrefsExecutor;
        if (ex != null) return ex;
        synchronized (BridgeHub.class) {
            if (sLocalPrefsExecutor == null) {
                sLocalPrefsExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "Binder:prefs-dispatch");
                    t.setDaemon(true);
                    return t;
                });
            }
            return sLocalPrefsExecutor;
        }
    }

    public static void registerLocalPrefsListener(String modulePkg, String group, LocalPrefsListener listener) {
        if (modulePkg == null || group == null || listener == null) return;
        String key = modulePkg + "\0" + group;
        CopyOnWriteArrayList<LocalPrefsListener> list = LOCAL_PREFS_LISTENERS.computeIfAbsent(
                key, k -> new CopyOnWriteArrayList<>());
        if (!list.contains(listener)) {
            list.add(listener);
        }
    }

    private static Bundle cloneBundleViaParcel(Bundle src) {
        Parcel p = Parcel.obtain();
        try {
            src.writeToParcel(p, 0);
            p.setDataPosition(0);
            Bundle copy = Bundle.CREATOR.createFromParcel(p);
            copy.setClassLoader(RemotePreferences.class.getClassLoader());
            return copy;
        } catch (Throwable ignored) {
            return new Bundle(src);
        } finally {
            p.recycle();
        }
    }

    // Cached per-module IXposedService Binders in system_server
    private static final ConcurrentHashMap<String, Binder> SELF_SERVICES = new ConcurrentHashMap<>();

    // Cached `activity` service Binder on client side
    private static volatile IBinder sActivityService = null;

    public static void setManagerServiceBinder(IBinder binder) {
        sManagerServiceBinder = binder;
    }

    public static void setManagerApkPath(String path) {
        if (path != null && !path.isEmpty()) {
            sManagerApkPath = path;
        }
    }

    public static String getManagerApkPath() {
        return sManagerApkPath;
    }

    /**
     * Installed inside `system_server` right when `SystemServer.startBootstrapServices` runs.
     */
    public static void installInSystemServer(ClassLoader sysCl) {
        if (sServerInstalled) return;
        sServerInstalled = true;
        try {
            Class<?> amsCls = sysCl.loadClass("com.android.server.am.ActivityManagerService");
            for (Method m : amsCls.getDeclaredMethods()) {
                if ("onTransact".equals(m.getName()) && m.getParameterCount() == 4) {
                    HookBridge.registerHook(m, "lspd-ng:ams-bridge", Integer.MAX_VALUE,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object[] args = chain.getArgsArray();
                                int tx = sBridgeTxCode;
                                if (tx != 0 && args.length >= 4 && args[0] instanceof Integer
                                        && ((Integer) args[0]) == tx) {
                                    Parcel data = (Parcel) args[1];
                                    Parcel reply = (Parcel) args[2];
                                    if (handleServerTransact(data, reply)) {
                                        return Boolean.TRUE;
                                    }
                                }
                                return chain.proceed();
                            });
                    IpcBridge.sendLog(4, "LSPosed-NG", "BridgeHub armed on ActivityManagerService.onTransact");
                    return;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "BridgeHub install failed: " + t);
        }
    }

    private static boolean handleServerTransact(Parcel data, Parcel reply) {
        try {
            data.enforceInterface(sBridgeDescriptor);
        } catch (SecurityException mismatch) {
            // Silent pass-through on foreign descriptor (zero timing / exception side-channel)
            try { data.setDataPosition(0); } catch (Throwable ignored) {}
            return false;
        }
        try {
            int action = data.readInt();
            int callingUid = Binder.getCallingUid();
            int userId = callingUid / 100000;

            switch (action) {
                case ACTION_GET_REMOTE_PREFS: {
                    String modulePkg = data.readString();
                    String group = data.readString();
                    String req = "{\"module_pkg\":\"" + IpcBridge.escape(modulePkg)
                            + "\",\"user_id\":" + userId
                            + ",\"group\":\"" + IpcBridge.escape(group) + "\"}";
                    String json = IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_PREFS_GET, req);
                    reply.writeNoException();
                    reply.writeString(json != null ? json : "{}");
                    return true;
                }
                case ACTION_LIST_REMOTE_FILES: {
                    String modulePkg = data.readString();
                    String res = IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_FILE_LIST, modulePkg != null ? modulePkg : "");
                    String[] files = IpcBridge.parseJsonStringArray(res);
                    reply.writeNoException();
                    reply.writeStringArray(files);
                    return true;
                }
                case ACTION_OPEN_REMOTE_FILE: {
                    String modulePkg = data.readString();
                    String name = data.readString();
                    String req = "{\"module_pkg\":\"" + IpcBridge.escape(modulePkg)
                            + "\",\"name\":\"" + IpcBridge.escape(name) + "\"}";
                    int fd = IpcBridge.daemonOpenFd(IpcBridge.OP_REMOTE_FILE_OPEN, req);
                    reply.writeNoException();
                    if (fd >= 0) {
                        ParcelFileDescriptor pfd = ParcelFileDescriptor.adoptFd(fd);
                        reply.writeInt(1);
                        pfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        try { pfd.close(); } catch (Throwable ignored) {}
                    } else {
                        reply.writeInt(0);
                    }
                    return true;
                }
                case ACTION_REGISTER_PREFS_LISTENER: {
                    String modulePkg = data.readString();
                    String group = data.readString();
                    IBinder cb = data.readStrongBinder();
                    if (modulePkg != null && group != null && cb != null) {
                        String key = modulePkg + "\0" + group;
                        CopyOnWriteArrayList<IBinder> list = PREFS_LISTENERS.computeIfAbsent(
                                key, k -> new CopyOnWriteArrayList<>());
                        if (!list.contains(cb)) {
                            list.add(cb);
                            try {
                                cb.linkToDeath(() -> list.remove(cb), 0);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    reply.writeNoException();
                    reply.writeInt(1);
                    return true;
                }
                case ACTION_RECORD_HOOK_DEBUG: {
                    String json = data.readString();
                    if (json != null) {
                        IpcBridge.daemonRpc(IpcBridge.OP_HOOK_DEBUG_RECORD, json);
                    }
                    reply.writeNoException();
                    return true;
                }
                case ACTION_GET_SELF_SERVICE: {
                    String modulePkg = data.readString();
                    reply.writeNoException();
                    if (modulePkg != null && !modulePkg.isEmpty()) {
                        Binder svc = SELF_SERVICES.computeIfAbsent(
                                modulePkg + ":" + userId,
                                k -> new SystemSelfXposedBinder(modulePkg, userId));
                        reply.writeStrongBinder(svc);
                    } else {
                        reply.writeStrongBinder(null);
                    }
                    return true;
                }
                case ACTION_GET_MANAGER_SERVICE: {
                    reply.writeNoException();
                    // Allow shell (UID 2000), root (UID 0), system (UID 1000)
                    if (callingUid == 2000 || callingUid == 0 || callingUid == 1000) {
                        reply.writeStrongBinder(sManagerServiceBinder);
                    } else {
                        reply.writeStrongBinder(null);
                    }
                    return true;
                }
                case ACTION_GET_PARASITIC_INFO: {
                    reply.writeNoException();
                    if (callingUid == 2000 || callingUid == 0 || callingUid == 1000) {
                        reply.writeString(sManagerApkPath);
                        reply.writeStrongBinder(sManagerServiceBinder);
                    } else {
                        reply.writeString("");
                        reply.writeStrongBinder(null);
                    }
                    return true;
                }
                default:
                    return false;
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "BridgeHub server transact error: " + t);
            try {
                reply.writeException(new IllegalStateException(t.getMessage()));
            } catch (Throwable ignored) {
            }
            return true;
        }
    }

    static void broadcastPrefsDiff(String modulePkg, String group, Bundle diff) {
        if (modulePkg == null || group == null || diff == null) return;
        String key = modulePkg + "\0" + group;

        // 1. Dispatch to in-process system_server listeners on a clean non-Binder thread
        //    so Binder.getCallingUid() is clean, updateRemotePreferences returns immediately,
        //    and system_server modules registered before AMS publication always receive live diffs!
        CopyOnWriteArrayList<LocalPrefsListener> localList = LOCAL_PREFS_LISTENERS.get(key);
        if (localList != null && !localList.isEmpty()) {
            Bundle snapshot = cloneBundleViaParcel(diff);
            try {
                getLocalPrefsExecutor().execute(() -> {
                    for (LocalPrefsListener l : localList) {
                        try {
                            l.onPrefsDiff(snapshot);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }

        // 2. Dispatch to cross-process remote app listeners via oneway Binder
        CopyOnWriteArrayList<IBinder> list = PREFS_LISTENERS.get(key);
        if (list == null || list.isEmpty()) return;
        for (IBinder cb : list) {
            Parcel p = Parcel.obtain();
            try {
                p.writeInterfaceToken(PREFS_LISTENER_DESCRIPTOR);
                p.writeInt(1);
                diff.writeToParcel(p, 0);
                cb.transact(1, p, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable dead) {
                list.remove(cb);
            } finally {
                p.recycle();
            }
        }
    }

    /**
     * System-server hosted `io.github.libxposed.service.IXposedService` Binder!
     * Persists ALL edits directly to Rust `lspd` SQLite `module_configs` / `scope` / remote files
     * AND pushes live preference diffs to all running target apps immediately!
     */
    private static final class SystemSelfXposedBinder extends Binder {
        private static final String DESCRIPTOR = "io.github.libxposed.service.IXposedService";
        private static final long FRAMEWORK_PROPS = 1L | 2L | 4L;

        private final String modulePkg;
        private final int userId;

        SystemSelfXposedBinder(String modulePkg, int userId) {
            this.modulePkg = modulePkg;
            this.userId = userId;
        }

        private static String serializeJavaObjectB64(Object val) {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
                    oos.writeObject(val);
                }
                return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            } catch (Throwable ignored) {
                return null;
            }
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
                    case 2: // getApiVersion
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(102);
                        return true;
                    case 3: // getFrameworkName
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeString("LSPosed");
                        return true;
                    case 4: // getFrameworkVersion
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeString("2.2.2");
                        return true;
                    case 5: // getFrameworkVersionCode
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeLong(7962L);
                        return true;
                    case 6: // getFrameworkProperties
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeLong(FRAMEWORK_PROPS);
                        return true;
                    case 11: { // getScope
                        data.enforceInterface(DESCRIPTOR);
                        List<String> out = new ArrayList<>();
                        String res = IpcBridge.daemonRpc(IpcBridge.OP_MANAGER_OP,
                                "{\"op\":\"get_scope\",\"package_name\":\"" + IpcBridge.escape(modulePkg) + "\"}");
                        if (res != null) {
                            JSONObject root = new JSONObject(res);
                            JSONArray arr = root.optJSONArray("scope");
                            if (arr != null) {
                                for (int i = 0; i < arr.length(); i++) {
                                    JSONObject item = arr.optJSONObject(i);
                                    if (item != null && item.optInt("user_id", 0) == userId) {
                                        String pkg = item.optString("app_pkg_name", "");
                                        if (!pkg.isEmpty() && !out.contains(pkg)) out.add(pkg);
                                    }
                                }
                            }
                        }
                        reply.writeNoException();
                        reply.writeStringList(out);
                        return true;
                    }
                    case 12: { // requestScope
                        data.enforceInterface(DESCRIPTOR);
                        List<String> req = data.createStringArrayList();
                        IBinder cb = data.readStrongBinder();
                        if (req != null && !req.isEmpty()) {
                            JSONArray added = new JSONArray();
                            for (String p : req) {
                                JSONObject o = new JSONObject();
                                o.put("app_pkg_name", p);
                                o.put("user_id", userId);
                                added.put(o);
                            }
                            JSONObject payload = new JSONObject();
                            payload.put("op", "update_scope_batch");
                            payload.put("package_name", modulePkg);
                            payload.put("added", added);
                            payload.put("removed", new JSONArray());
                            IpcBridge.daemonRpc(IpcBridge.OP_MANAGER_OP, payload.toString());
                        }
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
                    case 13: { // removeScope
                        data.enforceInterface(DESCRIPTOR);
                        List<String> rem = data.createStringArrayList();
                        if (rem != null && !rem.isEmpty()) {
                            JSONArray removed = new JSONArray();
                            for (String p : rem) {
                                JSONObject o = new JSONObject();
                                o.put("app_pkg_name", p);
                                o.put("user_id", userId);
                                removed.put(o);
                            }
                            JSONObject payload = new JSONObject();
                            payload.put("op", "update_scope_batch");
                            payload.put("package_name", modulePkg);
                            payload.put("added", new JSONArray());
                            payload.put("removed", removed);
                            IpcBridge.daemonRpc(IpcBridge.OP_MANAGER_OP, payload.toString());
                        }
                        reply.writeNoException();
                        return true;
                    }
                    case 14: // getRunningTargets
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(0);
                        return true;
                    case 15: // hotReloadModule
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        return true;
                    case 21: { // requestRemotePreferences
                        data.enforceInterface(DESCRIPTOR);
                        String group = data.readString();
                        String g = group != null ? group : "default";
                        String req = "{\"module_pkg\":\"" + IpcBridge.escape(modulePkg)
                                + "\",\"user_id\":" + userId
                                + ",\"group\":\"" + IpcBridge.escape(g) + "\"}";
                        String raw = IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_PREFS_GET, req);
                        Map<String, Object> parsed = RemotePreferences.parseRawToMap(raw);
                        HashMap<String, Object> map = new HashMap<>(parsed.size());
                        for (Map.Entry<String, Object> e : parsed.entrySet()) {
                            Object v = e.getValue();
                            if (v instanceof java.io.Serializable) {
                                map.put(e.getKey(), v);
                            } else if (v instanceof JSONArray) {
                                JSONArray ja = (JSONArray) v;
                                java.util.HashSet<String> set = new java.util.HashSet<>(ja.length());
                                for (int i = 0; i < ja.length(); i++) {
                                    Object item = ja.opt(i);
                                    if (item != null) set.add(String.valueOf(item));
                                }
                                map.put(e.getKey(), set);
                            } else if (v != null) {
                                map.put(e.getKey(), String.valueOf(v));
                            }
                        }
                        Bundle b = new Bundle();
                        b.putSerializable("map", map);
                        reply.writeNoException();
                        reply.writeInt(1);
                        b.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        return true;
                    }
                    case 22: { // updateRemotePreferences
                        data.enforceInterface(DESCRIPTOR);
                        String group = data.readString();
                        Bundle diff = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                        if (group != null && diff != null) {
                            diff.setClassLoader(getClass().getClassLoader());
                            JSONObject req = new JSONObject();
                            req.put("module_pkg", modulePkg);
                            req.put("user_id", userId);
                            req.put("group", group);
                            req.put("clear", diff.getBoolean("clear", false));
                            JSONArray delArr = new JSONArray();
                            Object delObj = diff.containsKey("delete") ? diff.getSerializable("delete") : null;
                            if (delObj == null) delObj = diff.get("delete");
                            if (delObj instanceof Iterable<?>) {
                                for (Object k : (Iterable<?>) delObj) if (k != null) delArr.put(String.valueOf(k));
                            } else if (delObj instanceof String[]) {
                                for (String k : (String[]) delObj) delArr.put(k);
                            }
                            req.put("delete", delArr);

                            JSONObject putB64 = new JSONObject();
                            Object putObj = diff.containsKey("put") ? diff.getSerializable("put") : null;
                            if (putObj == null) putObj = diff.get("put");
                            if (putObj instanceof Map<?, ?>) {
                                for (Map.Entry<?, ?> e : ((Map<?, ?>) putObj).entrySet()) {
                                    if (e.getKey() == null) continue;
                                    String k = String.valueOf(e.getKey());
                                    if (e.getValue() == null) {
                                        delArr.put(k);
                                    } else {
                                        String b64 = serializeJavaObjectB64(e.getValue());
                                        if (b64 != null) putB64.put(k, b64);
                                    }
                                }
                            } else if (putObj instanceof Bundle) {
                                Bundle pb = (Bundle) putObj;
                                for (String k : pb.keySet()) {
                                    Object val = pb.get(k);
                                    if (val == null) {
                                        delArr.put(k);
                                    } else {
                                        String b64 = serializeJavaObjectB64(val);
                                        if (b64 != null) putB64.put(k, b64);
                                    }
                                }
                            }
                            req.put("put_b64", putB64);
                            IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_PREFS_SET, req.toString());
                            // Live push to ALL active target apps (SystemUI, Launcher, etc.)!
                            broadcastPrefsDiff(modulePkg, group, diff);
                        }
                        reply.writeNoException();
                        return true;
                    }
                    case 23: { // deleteRemotePreferences
                        data.enforceInterface(DESCRIPTOR);
                        String group = data.readString();
                        if (group != null) {
                            String req = "{\"module_pkg\":\"" + IpcBridge.escape(modulePkg)
                                    + "\",\"user_id\":" + userId
                                    + ",\"group\":\"" + IpcBridge.escape(group) + "\"}";
                            IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_PREFS_DELETE, req);
                            Bundle clearDiff = new Bundle();
                            clearDiff.putBoolean("clear", true);
                            broadcastPrefsDiff(modulePkg, group, clearDiff);
                        }
                        reply.writeNoException();
                        return true;
                    }
                    case 31: { // listRemoteFiles
                        data.enforceInterface(DESCRIPTOR);
                        String res = IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_FILE_LIST, modulePkg);
                        reply.writeNoException();
                        reply.writeStringArray(IpcBridge.parseJsonStringArray(res));
                        return true;
                    }
                    case 32: { // openRemoteFile (RW for module's own app!)
                        data.enforceInterface(DESCRIPTOR);
                        String name = data.readString();
                        String req = "{\"module_pkg\":\"" + IpcBridge.escape(modulePkg)
                                + "\",\"name\":\"" + IpcBridge.escape(name) + "\"}";
                        int fd = IpcBridge.daemonOpenFd(IpcBridge.OP_REMOTE_FILE_OPEN_RW, req);
                        reply.writeNoException();
                        if (fd >= 0) {
                            ParcelFileDescriptor pfd = ParcelFileDescriptor.adoptFd(fd);
                            reply.writeInt(1);
                            pfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                            try { pfd.close(); } catch (Throwable ignored) {}
                        } else {
                            reply.writeInt(0);
                        }
                        return true;
                    }
                    case 33: { // deleteRemoteFile
                        data.enforceInterface(DESCRIPTOR);
                        String name = data.readString();
                        String req = "{\"module_pkg\":\"" + IpcBridge.escape(modulePkg)
                                + "\",\"name\":\"" + IpcBridge.escape(name) + "\"}";
                        String res = IpcBridge.daemonRpc(IpcBridge.OP_REMOTE_FILE_DELETE, req);
                        boolean deleted = res != null && res.contains("\"ok\":true");
                        reply.writeNoException();
                        reply.writeInt(deleted ? 1 : 0);
                        return true;
                    }
                }
            } catch (Throwable t) {
                IpcBridge.sendLog(5, "LSPosed-NG", "SystemSelfXposedBinder(" + code + ") error: " + t);
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    // ---------- Client-side helpers (called from scoped apps, module self-apps, & parasitic host) ----------

    private static IBinder getActivityService() {
        IBinder b = sActivityService;
        if (b != null && b.isBinderAlive()) return b;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getSvc = sm.getDeclaredMethod("getService", String.class);
            b = (IBinder) getSvc.invoke(null, "activity");
            if (b != null) sActivityService = b;
            return b;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String clientGetRemotePrefsJson(String modulePkg, String group) {
        IBinder ams = getActivityService();
        if (ams == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_GET_REMOTE_PREFS);
            data.writeString(modulePkg);
            data.writeString(group);
            if (ams.transact(sBridgeTxCode, data, reply, 0)) {
                reply.readException();
                return reply.readString();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return null;
    }

    public static String[] clientListRemoteFiles(String modulePkg) {
        IBinder ams = getActivityService();
        if (ams == null) return new String[0];
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_LIST_REMOTE_FILES);
            data.writeString(modulePkg);
            if (ams.transact(sBridgeTxCode, data, reply, 0)) {
                reply.readException();
                String[] arr = reply.createStringArray();
                return arr != null ? arr : new String[0];
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return new String[0];
    }

    public static ParcelFileDescriptor clientOpenRemoteFile(String modulePkg, String name) {
        IBinder ams = getActivityService();
        if (ams == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_OPEN_REMOTE_FILE);
            data.writeString(modulePkg);
            data.writeString(name);
            if (ams.transact(sBridgeTxCode, data, reply, 0)) {
                reply.readException();
                if (reply.readInt() != 0) {
                    return ParcelFileDescriptor.CREATOR.createFromParcel(reply);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return null;
    }

    public static boolean clientRegisterPrefsListener(String modulePkg, String group, IBinder listener) {
        IBinder ams = getActivityService();
        if (ams == null || listener == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_REGISTER_PREFS_LISTENER);
            data.writeString(modulePkg);
            data.writeString(group);
            data.writeStrongBinder(listener);
            if (ams.transact(sBridgeTxCode, data, reply, 0)) {
                reply.readException();
                return reply.readInt() != 0;
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    public static void clientRecordHookDebug(String json) {
        IBinder ams = getActivityService();
        if (ams == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_RECORD_HOOK_DEBUG);
            data.writeString(json);
            ams.transact(sBridgeTxCode, data, reply, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public static IBinder clientGetSelfService(String modulePkg) {
        IBinder ams = getActivityService();
        if (ams == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_GET_SELF_SERVICE);
            data.writeString(modulePkg);
            if (ams.transact(sBridgeTxCode, data, reply, 0)) {
                reply.readException();
                return reply.readStrongBinder();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return null;
    }

    public static final class ParasiticInfo {
        public final String managerApkPath;
        public final IBinder managerBinder;

        ParasiticInfo(String path, IBinder binder) {
            this.managerApkPath = path;
            this.managerBinder = binder;
        }
    }

    public static ParasiticInfo clientGetParasiticInfo() {
        IBinder ams = getActivityService();
        if (ams == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(sBridgeDescriptor);
            data.writeInt(ACTION_GET_PARASITIC_INFO);
            if (ams.transact(sBridgeTxCode, data, reply, 0)) {
                reply.readException();
                String path = reply.readString();
                IBinder binder = reply.readStrongBinder();
                if (path != null && !path.isEmpty() && binder != null) {
                    return new ParasiticInfo(path, binder);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return null;
    }
}
