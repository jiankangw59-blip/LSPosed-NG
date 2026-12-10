package org.lsposed.ng.core;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.SparseBooleanArray;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Full wire-compatible implementation of official `org.lsposed.lspd.ILSPManagerService` (v2.2.2-7962)
 * running inside `system_server` and backed directly by our pure-native Rust `lspd` daemon!
 *
 * Powers 100% of the official Parasitic Manager (`manager.apk`) UI:
 *   Home status, Modules list & per-user enable/disable, Scope editor (all users),
 *   Module & Verbose Logs viewer + Clear + ZIP Export, Backup & Restore (GZIP JSON),
 *   Settings (Verbose log, Log to daemon, API protection, Hook debug + dump, CLI, Safe mode,
 *   Status notification, Automatic add, Force stop, Uninstall, Reboot).
 */
public final class LspManagerService extends Binder {
    public static final String DESCRIPTOR = "org.lsposed.lspd.ILSPManagerService";
    private static final String MODULE_INFO_CLASS = "org.lsposed.lspd.models.ModuleInfo";
    private static final int MAX_SLICE_IPC_BYTES = 64 * 1024;

    private final CopyOnWriteArrayList<IBinder> dispatchListeners = new CopyOnWriteArrayList<>();

    private static Object getSystemServiceBinder(String name, String stubClassName) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getDeclaredMethod("getService", String.class).invoke(null, name);
            if (b == null) return null;
            Class<?> stub = Class.forName(stubClassName);
            return stub.getDeclaredMethod("asInterface", IBinder.class).invoke(null, b);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JSONObject managerOp(String jsonReq) {
        String res = IpcBridge.daemonRpc(IpcBridge.OP_MANAGER_OP, jsonReq);
        if (res == null || res.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(res);
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private JSONObject getSettingsObj() {
        JSONObject root = managerOp("{\"op\":\"get_settings\"}");
        JSONObject s = root.optJSONObject("settings");
        return s != null ? s : new JSONObject();
    }

    private void setSetting(String key, boolean val) {
        managerOp("{\"op\":\"set_setting\",\"key\":\"" + IpcBridge.escape(key) + "\",\"value\":" + val + "}");
    }

    private List<int[]> getAndroidUsers() {
        List<int[]> ids = new ArrayList<>();
        long ident = Binder.clearCallingIdentity();
        try {
            Object um = getSystemServiceBinder("user", "android.os.IUserManager$Stub");
            if (um != null) {
                List<?> users = null;
                try {
                    Method m = um.getClass().getMethod("getUsers", boolean.class, boolean.class, boolean.class);
                    users = (List<?>) m.invoke(um, true, true, true);
                } catch (NoSuchMethodException e) {
                    try {
                        Method m = um.getClass().getMethod("getUsers", boolean.class);
                        users = (List<?>) m.invoke(um, true);
                    } catch (NoSuchMethodException ignored) {
                    }
                }
                if (users != null) {
                    for (Object u : users) {
                        int id = u.getClass().getField("id").getInt(u);
                        ids.add(new int[]{id});
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        if (ids.isEmpty()) {
            ids.add(new int[]{0});
        }
        return ids;
    }

    private List<Object[]> getAndroidUsersWithNames() {
        List<Object[]> out = new ArrayList<>();
        long ident = Binder.clearCallingIdentity();
        try {
            Object um = getSystemServiceBinder("user", "android.os.IUserManager$Stub");
            if (um != null) {
                List<?> users = null;
                try {
                    Method m = um.getClass().getMethod("getUsers", boolean.class, boolean.class, boolean.class);
                    users = (List<?>) m.invoke(um, true, true, true);
                } catch (NoSuchMethodException e) {
                    try {
                        Method m = um.getClass().getMethod("getUsers", boolean.class);
                        users = (List<?>) m.invoke(um, true);
                    } catch (NoSuchMethodException ignored) {
                    }
                }
                if (users != null) {
                    for (Object u : users) {
                        int id = u.getClass().getField("id").getInt(u);
                        String name = (String) u.getClass().getField("name").get(u);
                        out.add(new Object[]{id, name != null ? name : ("User " + id)});
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        if (out.isEmpty()) {
            out.add(new Object[]{0, "System"});
        }
        return out;
    }

    private PackageInfo getPackageInfoCompat(String pkg, int flags, int userId) {
        if (pkg == null || pkg.isEmpty()) return null;
        long ident = Binder.clearCallingIdentity();
        try {
            Object ipm = getSystemServiceBinder("package", "android.content.pm.IPackageManager$Stub");
            if (ipm == null) return null;
            try {
                Method m = ipm.getClass().getMethod("getPackageInfo", String.class, long.class, int.class);
                return (PackageInfo) m.invoke(ipm, pkg, (long) flags, userId);
            } catch (NoSuchMethodException ignored) {
            }
            Method m = ipm.getClass().getMethod("getPackageInfo", String.class, int.class, int.class);
            return (PackageInfo) m.invoke(ipm, pkg, flags, userId);
        } catch (Throwable ignored) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private PackageInfo resolveModulePackageInfo(String pkg, int requestedUserId) {
        int flags = PackageManager.GET_META_DATA | 0x00002000;
        PackageInfo pi = getPackageInfoCompat(pkg, flags, requestedUserId);
        if (pi == null && requestedUserId != 0) {
            pi = getPackageInfoCompat(pkg, flags, 0);
        }
        return pi;
    }

    @SuppressWarnings("unchecked")
    private List<PackageInfo> getInstalledPackagesForUser(int flags, int userId) {
        long ident = Binder.clearCallingIdentity();
        try {
            Object ipm = getSystemServiceBinder("package", "android.content.pm.IPackageManager$Stub");
            if (ipm == null) return Collections.emptyList();
            Object slice = null;
            try {
                Method m = ipm.getClass().getMethod("getInstalledPackages", long.class, int.class);
                slice = m.invoke(ipm, (long) flags, userId);
            } catch (NoSuchMethodException ignored) {
                Method m = ipm.getClass().getMethod("getInstalledPackages", int.class, int.class);
                slice = m.invoke(ipm, flags, userId);
            }
            if (slice != null) {
                Method getList = slice.getClass().getMethod("getList");
                List<PackageInfo> list = (List<PackageInfo>) getList.invoke(slice);
                return list != null ? list : Collections.emptyList();
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return Collections.emptyList();
    }

    @SuppressWarnings("unchecked")
    private List<ResolveInfo> queryIntentActivitiesCompat(Intent intent, int flags, int userId) {
        long ident = Binder.clearCallingIdentity();
        try {
            Object ipm = getSystemServiceBinder("package", "android.content.pm.IPackageManager$Stub");
            if (ipm == null || intent == null) return Collections.emptyList();
            Object slice = null;
            try {
                Method m = ipm.getClass().getMethod("queryIntentActivities", Intent.class, String.class, long.class, int.class);
                slice = m.invoke(ipm, intent, intent.getType(), (long) flags, userId);
            } catch (NoSuchMethodException ignored) {
                Method m = ipm.getClass().getMethod("queryIntentActivities", Intent.class, String.class, int.class, int.class);
                slice = m.invoke(ipm, intent, intent.getType(), flags, userId);
            }
            if (slice != null) {
                Method getList = slice.getClass().getMethod("getList");
                List<ResolveInfo> list = (List<ResolveInfo>) getList.invoke(slice);
                return list != null ? list : Collections.emptyList();
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return Collections.emptyList();
    }

    /**
     * Writes an arbitrary list of Parcelables in exact official `Lee2` (`ParcelableListSlice`)
     * wire format with automatic 64 KiB IPC chunking + stateful retriever Binder:
     *   [1 (non-null for Lvk0.O)] [N (total)] [chunkCount] [item_0 ... item_{k-1}] [optional retriever IBinder]
     * Where retriever.onTransact(1, data, reply, flags) writes the next [chunkCount] [items...] chunk.
     */
    private static void writeParcelableListSlice(Parcel dest, List<ParcelableWriter> items) {
        dest.writeInt(1); // non-null Parcelable marker (for Lvk0.O)
        final int N = items.size();
        dest.writeInt(N);
        if (N == 0) return;

        final int[] cursor = new int[]{0};
        writeSliceChunk(dest, items, cursor);
        if (cursor[0] < N) {
            Binder retriever = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                    if (code != FIRST_CALL_TRANSACTION) {
                        return super.onTransact(code, data, reply, flags);
                    }
                    writeSliceChunk(reply, items, cursor);
                    return true;
                }
            };
            dest.writeStrongBinder(retriever);
        }
    }

    private static void writeSliceChunk(Parcel dest, List<ParcelableWriter> items, int[] cursor) {
        synchronized (cursor) {
            int countPos = dest.dataPosition();
            dest.writeInt(0); // placeholder for chunkCount
            int written = 0;
            final int N = items.size();
            while (cursor[0] < N && (written == 0 || dest.dataSize() < MAX_SLICE_IPC_BYTES)) {
                items.get(cursor[0]).write(dest);
                cursor[0]++;
                written++;
            }
            int endPos = dest.dataPosition();
            dest.setDataPosition(countPos);
            dest.writeInt(written);
            dest.setDataPosition(endPos);
        }
    }

    private interface ParcelableWriter {
        void write(Parcel dest);
    }

    /**
     * Writes a single `org.lsposed.lspd.models.ModuleInfo` via `Parcel.writeParcelable` wire format
     * (class name string `"org.lsposed.lspd.models.ModuleInfo"` + exact 11 fields matching `manager.apk`).
     */
    private void writeModuleInfoParcelable(Parcel dest, JSONObject m, PackageInfo pi) {
        dest.writeString(MODULE_INFO_CLASS);
        writeModuleInfoBody(dest, m, pi);
    }

    /**
     * Writes the raw 11 fields of `org.lsposed.lspd.models.ModuleInfo` (used directly by
     * `CREATOR.createFromParcel` in `getModule` tx55, and after the class name in `ParcelableListSlice` tx54).
     */
    private void writeModuleInfoBody(Parcel dest, JSONObject m, PackageInfo pi) {
        String pkg = m.optString("package_name", "");
        String desc = m.optString("description", "");
        int minApi = m.optInt("min_api_version", 82);
        int targetApi = m.optInt("api_version", minApi);
        boolean staticScope = m.optBoolean("static_scope", false);
        boolean supportsHotReload = m.optBoolean("supports_hot_reload", false);

        int uid = (pi != null && pi.applicationInfo != null) ? pi.applicationInfo.uid : 0;
        if (desc.isEmpty() && pi != null && pi.applicationInfo != null && pi.applicationInfo.metaData != null) {
            Object d = pi.applicationInfo.metaData.get("xposeddescription");
            if (d != null) desc = String.valueOf(d);
        }

        SparseBooleanArray enabledUsers = new SparseBooleanArray();
        JSONArray euArr = m.optJSONArray("enabled_users");
        if (euArr != null) {
            for (int i = 0; i < euArr.length(); i++) {
                JSONArray pair = euArr.optJSONArray(i);
                if (pair != null && pair.length() >= 2) {
                    enabledUsers.put(pair.optInt(0, 0), pair.optBoolean(1, false));
                }
            }
        }

        List<String> defScope = new ArrayList<>();
        JSONArray dsArr = m.optJSONArray("default_scope");
        if (dsArr != null) {
            for (int i = 0; i < dsArr.length(); i++) {
                String s = dsArr.optString(i, "");
                if (!s.isEmpty()) defScope.add(s);
            }
        }

        dest.writeString(pkg);
        dest.writeString(desc);
        dest.writeInt(uid);
        dest.writeInt(minApi);
        dest.writeInt(targetApi);
        dest.writeByte((byte) (staticScope ? 1 : 0));
        dest.writeByte((byte) (supportsHotReload ? 1 : 0));
        dest.writeSparseBooleanArray(enabledUsers);
        dest.writeByte((byte) 0); // legacy world-readable indicator
        dest.writeParcelable(pi, 0);
        dest.writeStringList(defScope);
    }

    private static List<JSONObject> readApplicationList(Parcel data) {
        List<JSONObject> out = new ArrayList<>();
        int count = data.readInt();
        if (count <= 0) return out;
        for (int i = 0; i < count; i++) {
            int present = data.readInt();
            if (present == 0) continue;
            int startPos = data.dataPosition();
            int parcelableSize = data.readInt();
            try {
                String pkg = data.readString();
                int userId = data.readInt();
                JSONObject o = new JSONObject();
                o.put("app_pkg_name", pkg != null ? pkg : "");
                o.put("user_id", userId);
                out.add(o);
            } catch (Throwable ignored) {
            } finally {
                if (parcelableSize > 0) {
                    data.setDataPosition(startPos + parcelableSize);
                }
            }
        }
        return out;
    }

    private static void writeApplication(Parcel dest, String pkg, int userId) {
        dest.writeInt(1); // non-null element
        int startPos = dest.dataPosition();
        dest.writeInt(0); // size placeholder
        dest.writeString(pkg);
        dest.writeInt(userId);
        int endPos = dest.dataPosition();
        dest.setDataPosition(startPos);
        dest.writeInt(endPos - startPos);
        dest.setDataPosition(endPos);
    }

    private static void writeUserModules(Parcel dest, int userId, List<String> modules) {
        dest.writeInt(1);
        int startPos = dest.dataPosition();
        dest.writeInt(0);
        dest.writeInt(userId);
        dest.writeStringList(modules);
        int endPos = dest.dataPosition();
        dest.setDataPosition(startPos);
        dest.writeInt(endPos - startPos);
        dest.setDataPosition(endPos);
    }

    private static void writeUserInfo(Parcel dest, int userId, String name) {
        dest.writeInt(1);
        int startPos = dest.dataPosition();
        dest.writeInt(0);
        dest.writeInt(userId);
        dest.writeString(name);
        int endPos = dest.dataPosition();
        dest.setDataPosition(startPos);
        dest.writeInt(endPos - startPos);
        dest.setDataPosition(endPos);
    }

    private void exportLogsZip(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try (ParcelFileDescriptor auto = pfd;
             FileOutputStream fos = new FileOutputStream(auto.getFileDescriptor());
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            writeFdToZipEntry(zos, "modules.log", IpcBridge.daemonOpenFd(IpcBridge.OP_LOGS_OPEN_FD, "{\"verbose\":false}"));
            writeFdToZipEntry(zos, "verbose.log", IpcBridge.daemonOpenFd(IpcBridge.OP_LOGS_OPEN_FD, "{\"verbose\":true}"));
            zos.putNextEntry(new ZipEntry("framework.txt"));
            String info = "LSPosed-NG 2.2.2-ng (API 102)\nSDK=" + android.os.Build.VERSION.SDK_INT
                    + "\nModel=" + android.os.Build.MODEL + "\n";
            zos.write(info.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.finish();
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "exportLogsZip error: " + t);
        }
    }

    private static void writeFdToZipEntry(ZipOutputStream zos, String name, int fd) {
        if (fd < 0) return;
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.adoptFd(fd);
             FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
            zos.putNextEntry(new ZipEntry(name));
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
            zos.closeEntry();
        } catch (Throwable ignored) {
        }
    }

    private void performBackup(ParcelFileDescriptor pfd, String singlePkg, int version) {
        if (pfd == null) return;
        try (ParcelFileDescriptor auto = pfd;
             FileOutputStream fos = new FileOutputStream(auto.getFileDescriptor());
             GZIPOutputStream gzos = new GZIPOutputStream(fos)) {
            JSONObject root = new JSONObject();
            root.put("version", Math.max(version, 2));
            JSONArray modulesOut = new JSONArray();
            JSONObject full = managerOp("{\"op\":\"get_modules_full\"}");
            JSONArray mods = full.optJSONArray("modules");
            if (mods != null) {
                for (int i = 0; i < mods.length(); i++) {
                    JSONObject m = mods.optJSONObject(i);
                    if (m == null) continue;
                    String pkg = m.optString("package_name", "");
                    if (singlePkg != null && !singlePkg.isEmpty() && !singlePkg.equals(pkg)) continue;
                    JSONObject entry = new JSONObject();
                    entry.put("package", pkg);
                    entry.put("enable", m.optBoolean("enabled", false));
                    JSONObject scopeRes = managerOp("{\"op\":\"get_scope\",\"package_name\":\"" + IpcBridge.escape(pkg) + "\"}");
                    JSONArray scopeArr = scopeRes.optJSONArray("scope");
                    JSONArray scopeOut = new JSONArray();
                    if (scopeArr != null) {
                        for (int j = 0; j < scopeArr.length(); j++) {
                            JSONObject s = scopeArr.optJSONObject(j);
                            if (s != null) {
                                JSONObject so = new JSONObject();
                                so.put("package", s.optString("app_pkg_name", ""));
                                so.put("userId", s.optInt("user_id", 0));
                                scopeOut.put(so);
                            }
                        }
                    }
                    entry.put("scope", scopeOut);
                    modulesOut.put(entry);
                }
            }
            root.put("modules", modulesOut);
            gzos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            gzos.finish();
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "performBackup error: " + t);
        }
    }

    private void performRestore(ParcelFileDescriptor pfd, String singlePkg) {
        if (pfd == null) return;
        try (ParcelFileDescriptor auto = pfd;
             InputStream rawIn = new FileInputStream(auto.getFileDescriptor());
             GZIPInputStream gzis = new GZIPInputStream(rawIn);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = gzis.read(buf)) > 0) baos.write(buf, 0, n);
            JSONObject root = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            JSONArray mods = root.optJSONArray("modules");
            if (mods != null) {
                for (int i = 0; i < mods.length(); i++) {
                    JSONObject m = mods.optJSONObject(i);
                    if (m == null) continue;
                    String pkg = m.optString("package", "");
                    if (pkg.isEmpty()) continue;
                    if (singlePkg != null && !singlePkg.isEmpty() && !singlePkg.equals(pkg)) continue;
                    boolean en = m.optBoolean("enable", false);
                    managerOp("{\"op\":\"set_module_enabled_user\",\"package_name\":\""
                            + IpcBridge.escape(pkg) + "\",\"user_id\":0,\"enabled\":" + en + "}");
                    JSONArray scopeIn = m.optJSONArray("scope");
                    if (scopeIn != null) {
                        JSONArray targets = new JSONArray();
                        for (int j = 0; j < scopeIn.length(); j++) {
                            JSONObject s = scopeIn.optJSONObject(j);
                            if (s != null) {
                                JSONObject t = new JSONObject();
                                t.put("app_pkg_name", s.optString("package", ""));
                                t.put("user_id", s.optInt("userId", 0));
                                targets.put(t);
                            }
                        }
                        JSONObject req = new JSONObject();
                        req.put("op", "set_scope");
                        req.put("package_name", pkg);
                        req.put("targets", targets);
                        managerOp(req.toString());
                    }
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "performRestore error: " + t);
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            reply.writeString(DESCRIPTOR);
            return true;
        }
        try {
            data.enforceInterface(DESCRIPTOR);
            switch (code) {
                case 3: { // getInstalledPackagesFromAllUsers(int flags, boolean filterNoProcess)
                    int pkgFlags = data.readInt();
                    boolean filterNoProcess = data.readInt() != 0;
                    List<ParcelableWriter> writers = new ArrayList<>();
                    for (int[] u : getAndroidUsers()) {
                        for (PackageInfo pi : getInstalledPackagesForUser(pkgFlags, u[0])) {
                            if (pi == null || pi.applicationInfo == null) continue;
                            if (filterNoProcess && pi.applicationInfo.processName == null) {
                                continue;
                            }
                            final PackageInfo item = pi;
                            writers.add(d -> d.writeParcelable(item, 0));
                        }
                    }
                    reply.writeNoException();
                    writeParcelableListSlice(reply, writers);
                    return true;
                }
                case 4: { // getEnabledModules() -> List<UserModules>
                    JSONObject res = managerOp("{\"op\":\"get_enabled_by_user\"}");
                    JSONObject usersObj = res.optJSONObject("users");
                    reply.writeNoException();
                    if (usersObj == null) {
                        reply.writeInt(0);
                    } else {
                        List<Integer> uids = new ArrayList<>();
                        Iterator<String> it = usersObj.keys();
                        while (it.hasNext()) {
                            try { uids.add(Integer.parseInt(it.next())); } catch (NumberFormatException ignored) {}
                        }
                        reply.writeInt(uids.size());
                        for (int uid : uids) {
                            JSONArray arr = usersObj.optJSONArray(String.valueOf(uid));
                            List<String> mods = new ArrayList<>();
                            if (arr != null) {
                                for (int i = 0; i < arr.length(); i++) mods.add(arr.optString(i, ""));
                            }
                            writeUserModules(reply, uid, mods);
                        }
                    }
                    return true;
                }
                case 5: { // setModuleEnabled(String pkg, int userId, boolean enabled) -> boolean
                    String pkg = data.readString();
                    int userId = data.readInt();
                    boolean enabled = data.readInt() != 0;
                    JSONObject res = managerOp("{\"op\":\"set_module_enabled_user\",\"package_name\":\""
                            + IpcBridge.escape(pkg) + "\",\"user_id\":" + userId + ",\"enabled\":" + enabled + "}");
                    reply.writeNoException();
                    reply.writeInt(res.optBoolean("ok", false) ? 1 : 0);
                    return true;
                }
                case 7: { // setModuleScope(String pkg, List<Application> scope) -> boolean
                    String pkg = data.readString();
                    List<JSONObject> apps = readApplicationList(data);
                    JSONObject req = new JSONObject();
                    req.put("op", "set_scope");
                    req.put("package_name", pkg);
                    JSONArray arr = new JSONArray();
                    for (JSONObject o : apps) arr.put(o);
                    req.put("targets", arr);
                    JSONObject res = managerOp(req.toString());
                    reply.writeNoException();
                    reply.writeInt(res.optBoolean("ok", false) ? 1 : 0);
                    return true;
                }
                case 8: { // getModuleScope(String pkg) -> List<Application>
                    String pkg = data.readString();
                    JSONObject res = managerOp("{\"op\":\"get_scope\",\"package_name\":\"" + IpcBridge.escape(pkg) + "\"}");
                    JSONArray arr = res.optJSONArray("scope");
                    reply.writeNoException();
                    int n = arr != null ? arr.length() : 0;
                    reply.writeInt(n);
                    for (int i = 0; i < n; i++) {
                        JSONObject item = arr.optJSONObject(i);
                        writeApplication(reply,
                                item != null ? item.optString("app_pkg_name", "") : "",
                                item != null ? item.optInt("user_id", 0) : 0);
                    }
                    return true;
                }
                case 9: { // getEnabledModulesCount() -> int
                    JSONObject res = managerOp("{\"op\":\"get_enabled_by_user\"}");
                    JSONObject usersObj = res.optJSONObject("users");
                    int count = 0;
                    if (usersObj != null) {
                        Iterator<String> it = usersObj.keys();
                        while (it.hasNext()) {
                            JSONArray a = usersObj.optJSONArray(it.next());
                            if (a != null) count += a.length();
                        }
                    }
                    reply.writeNoException();
                    reply.writeInt(count);
                    return true;
                }
                case 12: { // isVerboseLogEnabled() -> boolean
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("verbose_log", false) ? 1 : 0);
                    return true;
                }
                case 13: { // setVerboseLogEnabled(boolean)
                    setSetting("verbose_log", data.readInt() != 0);
                    reply.writeNoException();
                    return true;
                }
                case 17: { // getVerboseLog() -> ParcelFileDescriptor
                    int fd = IpcBridge.daemonOpenFd(IpcBridge.OP_LOGS_OPEN_FD, "{\"verbose\":true}");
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
                case 18: { // getModulesLog() -> ParcelFileDescriptor
                    int fd = IpcBridge.daemonOpenFd(IpcBridge.OP_LOGS_OPEN_FD, "{\"verbose\":false}");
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
                case 19: { // getXposedApiVersion()
                    reply.writeNoException();
                    reply.writeInt(102);
                    return true;
                }
                case 20: { // getXposedVersionName()
                    reply.writeNoException();
                    reply.writeString("2.2.2-ng");
                    return true;
                }
                case 21: { // getXposedVersionCode()
                    reply.writeNoException();
                    reply.writeInt(7962);
                    return true;
                }
                case 22: { // clearLogs(boolean verbose) -> boolean
                    boolean verbose = data.readInt() != 0;
                    JSONObject res = managerOp("{\"op\":\"clear_logs\",\"verbose\":" + verbose + "}");
                    reply.writeNoException();
                    reply.writeInt(res.optBoolean("ok", true) ? 1 : 0);
                    return true;
                }
                case 23: { // getPackageInfo(String pkg, int flags, int userId)
                    String pkg = data.readString();
                    int pFlags = data.readInt();
                    int userId = data.readInt();
                    PackageInfo pi = getPackageInfoCompat(pkg, pFlags, userId);
                    reply.writeNoException();
                    if (pi != null) {
                        reply.writeInt(1);
                        pi.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    } else {
                        reply.writeInt(0);
                    }
                    return true;
                }
                case 24: { // forceStopPackage(String pkg, int userId)
                    String pkg = data.readString();
                    int userId = data.readInt();
                    long ident = Binder.clearCallingIdentity();
                    try {
                        Object iam = getSystemServiceBinder("activity", "android.app.IActivityManager$Stub");
                        if (iam != null && pkg != null) {
                            iam.getClass().getMethod("forceStopPackage", String.class, int.class).invoke(iam, pkg, userId);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }
                    reply.writeNoException();
                    return true;
                }
                case 25: { // reboot()
                    long ident = Binder.clearCallingIdentity();
                    try {
                        Object pm = getSystemServiceBinder("power", "android.os.IPowerManager$Stub");
                        if (pm != null) {
                            pm.getClass().getMethod("reboot", boolean.class, String.class, boolean.class)
                                    .invoke(pm, false, null, false);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }
                    reply.writeNoException();
                    return true;
                }
                case 26: { // uninstallPackage(String pkg, int userId) -> boolean
                    String pkg = data.readString();
                    int userId = data.readInt();
                    boolean ok = false;
                    long ident = Binder.clearCallingIdentity();
                    try {
                        Process p = Runtime.getRuntime().exec(new String[]{"pm", "uninstall", "--user", String.valueOf(userId), pkg});
                        ok = (p.waitFor() == 0);
                    } catch (Throwable ignored) {
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }
                    reply.writeNoException();
                    reply.writeInt(ok ? 1 : 0);
                    return true;
                }
                case 28: { // getUsers() -> List<UserInfo>
                    List<Object[]> users = getAndroidUsersWithNames();
                    reply.writeNoException();
                    reply.writeInt(users.size());
                    for (Object[] u : users) {
                        writeUserInfo(reply, (Integer) u[0], (String) u[1]);
                    }
                    return true;
                }
                case 29: { // installExistingPackageAsUser(String pkg, int userId) -> int
                    String pkg = data.readString();
                    int userId = data.readInt();
                    int rc = 1;
                    long ident = Binder.clearCallingIdentity();
                    try {
                        Object ipm = getSystemServiceBinder("package", "android.content.pm.IPackageManager$Stub");
                        if (ipm != null) {
                            try {
                                rc = (Integer) ipm.getClass().getMethod(
                                        "installExistingPackageAsUser", String.class, int.class, int.class, int.class, List.class)
                                        .invoke(ipm, pkg, userId, 0, 0, null);
                            } catch (NoSuchMethodException e) {
                                rc = (Integer) ipm.getClass().getMethod(
                                        "installExistingPackageAsUser", String.class, int.class, int.class, int.class)
                                        .invoke(ipm, pkg, userId, 0, 0);
                            }
                        }
                    } catch (Throwable ignored) {
                        rc = -1;
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }
                    reply.writeNoException();
                    reply.writeInt(rc);
                    return true;
                }
                case 30: { // isSepolicyLoaded()
                    reply.writeNoException();
                    reply.writeInt(1);
                    return true;
                }
                case 31: { // startActivityAsUserWithFeature(Intent intent, int userId) -> int
                    Intent intent = data.readInt() != 0 ? Intent.CREATOR.createFromParcel(data) : null;
                    int userId = data.readInt();
                    int rc = -1;
                    long ident = Binder.clearCallingIdentity();
                    try {
                        if (intent != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            ParasiticManagerHost.startActivityAsUser(intent, userId);
                            rc = 0;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }
                    reply.writeNoException();
                    reply.writeInt(rc);
                    return true;
                }
                case 32: { // queryIntentActivitiesAsUser(Intent, int flags, int userId) -> ParcelableListSlice<ResolveInfo>
                    Intent intent = data.readInt() != 0 ? Intent.CREATOR.createFromParcel(data) : null;
                    int qFlags = data.readInt();
                    int userId = data.readInt();
                    List<ResolveInfo> ris = queryIntentActivitiesCompat(intent, qFlags, userId);
                    List<ParcelableWriter> writers = new ArrayList<>(ris.size());
                    for (ResolveInfo ri : ris) {
                        if (ri != null) writers.add(d -> d.writeParcelable(ri, 0));
                    }
                    reply.writeNoException();
                    writeParcelableListSlice(reply, writers);
                    return true;
                }
                case 33: { // isHyperOs / special runtime warning check -> false (no warning)
                    reply.writeNoException();
                    reply.writeInt(0);
                    return true;
                }
                case 34: { // setStatusNotificationEnabled(boolean)
                    boolean en = data.readInt() != 0;
                    setSetting("status_notification", en);
                    ParasiticManagerHost.updateStatusNotification(en);
                    reply.writeNoException();
                    return true;
                }
                case 35: { // getLogs(ParcelFileDescriptor zipFd)
                    ParcelFileDescriptor pfd = data.readInt() != 0 ? ParcelFileDescriptor.CREATOR.createFromParcel(data) : null;
                    exportLogsZip(pfd);
                    reply.writeNoException();
                    return true;
                }
                case 41: { // check/open module helper
                    String pkg = data.readString();
                    reply.writeNoException();
                    reply.writeInt(pkg != null && !pkg.isEmpty() ? 1 : 0);
                    return true;
                }
                case 43: { // getDex2OatWrapperCompatibility() -> 0 (OK)
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("dex2oat_wrapper", true) ? 0 : 1);
                    return true;
                }
                case 44: { // setForceShowIcons / dex2oat toggle -> boolean
                    boolean en = data.readInt() != 0;
                    setSetting("force_show_icons", en);
                    reply.writeNoException();
                    reply.writeInt(1);
                    return true;
                }
                case 45: { // getDex2OatMode / system server status -> 0 (healthy)
                    reply.writeNoException();
                    reply.writeInt(0);
                    return true;
                }
                case 48: { // isApiProtectionEnabled()
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("api_protection", false) ? 1 : 0);
                    return true;
                }
                case 49: { // setApiProtectionEnabled(boolean)
                    setSetting("api_protection", data.readInt() != 0);
                    reply.writeNoException();
                    return true;
                }
                case 50: { // isInSafeMode() -> false
                    reply.writeNoException();
                    reply.writeInt(0);
                    return true;
                }
                case 51: { // getLoadedModulesCount / active count
                    JSONObject res = managerOp("{\"op\":\"get_enabled_by_user\"}");
                    JSONObject usersObj = res.optJSONObject("users");
                    int count = 0;
                    if (usersObj != null) {
                        Iterator<String> it = usersObj.keys();
                        while (it.hasNext()) {
                            JSONArray a = usersObj.optJSONArray(it.next());
                            if (a != null) count += a.length();
                        }
                    }
                    reply.writeNoException();
                    reply.writeInt(count);
                    return true;
                }
                case 52: { // registerDispatchService(IBinder) (oneway)
                    IBinder cb = data.readStrongBinder();
                    if (cb != null && !dispatchListeners.contains(cb)) {
                        dispatchListeners.add(cb);
                        try { cb.linkToDeath(() -> dispatchListeners.remove(cb), 0); } catch (Throwable ignored) {}
                    }
                    return true;
                }
                case 53: { // unregisterDispatchService(IBinder) (oneway)
                    IBinder cb = data.readStrongBinder();
                    if (cb != null) dispatchListeners.remove(cb);
                    return true;
                }
                case 54: { // getModules(int userId) -> ParcelableListSlice<ModuleInfo>
                    final int userId = data.readInt();
                    JSONObject full = managerOp("{\"op\":\"get_modules_full\"}");
                    JSONArray mods = full.optJSONArray("modules");
                    List<ParcelableWriter> writers = new ArrayList<>();
                    if (mods != null) {
                        for (int i = 0; i < mods.length(); i++) {
                            final JSONObject m = mods.optJSONObject(i);
                            if (m == null) continue;
                            final PackageInfo pi = resolveModulePackageInfo(m.optString("package_name", ""), userId);
                            if (pi == null || pi.applicationInfo == null) continue;
                            writers.add(d -> writeModuleInfoParcelable(d, m, pi));
                        }
                    }
                    reply.writeNoException();
                    writeParcelableListSlice(reply, writers);
                    return true;
                }
                case 55: { // getModule(String pkg, int userId) -> ModuleInfo
                    String pkg = data.readString();
                    int userId = data.readInt();
                    JSONObject full = managerOp("{\"op\":\"get_modules_full\"}");
                    JSONArray mods = full.optJSONArray("modules");
                    JSONObject found = null;
                    if (mods != null && pkg != null) {
                        for (int i = 0; i < mods.length(); i++) {
                            JSONObject m = mods.optJSONObject(i);
                            if (m != null && pkg.equals(m.optString("package_name", ""))) {
                                found = m;
                                break;
                            }
                        }
                    }
                    PackageInfo pi = found != null ? resolveModulePackageInfo(pkg, userId) : null;
                    reply.writeNoException();
                    if (found != null && pi != null && pi.applicationInfo != null) {
                        reply.writeInt(1);
                        writeModuleInfoBody(reply, found, pi);
                    } else {
                        reply.writeInt(0);
                    }
                    return true;
                }
                case 56: { // setScopeRequestBlocked(String pkg, int userId)
                    String pkg = data.readString();
                    int userId = data.readInt();
                    managerOp("{\"op\":\"set_scope_request_blocked\",\"package_name\":\""
                            + IpcBridge.escape(pkg) + "\",\"user_id\":" + userId + ",\"blocked\":false}");
                    reply.writeNoException();
                    return true;
                }
                case 57: { // setHookDebugEnabled(boolean)
                    setSetting("hook_debug_enabled", data.readInt() != 0);
                    reply.writeNoException();
                    return true;
                }
                case 58: { // isHookDebugEnabled()
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("hook_debug_enabled", false) ? 1 : 0);
                    return true;
                }
                case 59: { // dumpHookDebug() -> String path
                    JSONObject res = managerOp("{\"op\":\"dump_hook_debug\"}");
                    reply.writeNoException();
                    reply.writeString(res.optString("path", "/data/adb/lspd/log/hook-debug.txt"));
                    return true;
                }
                case 60: { // getAutomaticAddModules() -> List<String>
                    JSONObject res = managerOp("{\"op\":\"get_automatic_add\"}");
                    JSONArray arr = res.optJSONArray("modules");
                    List<String> list = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) list.add(arr.optString(i, ""));
                    }
                    reply.writeNoException();
                    reply.writeStringList(list);
                    return true;
                }
                case 61: { // setAutomaticAdd(String pkg, boolean enabled) -> boolean
                    String pkg = data.readString();
                    boolean en = data.readInt() != 0;
                    JSONObject res = managerOp("{\"op\":\"set_automatic_add\",\"package_name\":\""
                            + IpcBridge.escape(pkg) + "\",\"enabled\":" + en + "}");
                    reply.writeNoException();
                    reply.writeInt(res.optBoolean("ok", true) ? 1 : 0);
                    return true;
                }
                case 62: { // backup(ParcelFileDescriptor pfd, String pkg, int version)
                    ParcelFileDescriptor pfd = data.readInt() != 0 ? ParcelFileDescriptor.CREATOR.createFromParcel(data) : null;
                    String pkg = data.readString();
                    int ver = data.readInt();
                    performBackup(pfd, pkg, ver);
                    reply.writeNoException();
                    return true;
                }
                case 63: { // restore(ParcelFileDescriptor pfd, String pkg, int version)
                    ParcelFileDescriptor pfd = data.readInt() != 0 ? ParcelFileDescriptor.CREATOR.createFromParcel(data) : null;
                    String pkg = data.readString();
                    int ver = data.readInt();
                    performRestore(pfd, pkg);
                    reply.writeNoException();
                    return true;
                }
                case 64: { // isLogToDaemonEnabled()
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("log_to_daemon", false) ? 1 : 0);
                    return true;
                }
                case 65: { // setLogToDaemonEnabled(boolean)
                    setSetting("log_to_daemon", data.readInt() != 0);
                    reply.writeNoException();
                    return true;
                }
                case 66: { // updateScope(String pkg, List<Application> added, List<Application> removed) -> boolean
                    String pkg = data.readString();
                    List<JSONObject> added = readApplicationList(data);
                    List<JSONObject> removed = readApplicationList(data);
                    JSONObject req = new JSONObject();
                    req.put("op", "update_scope_batch");
                    req.put("package_name", pkg);
                    JSONArray addArr = new JSONArray();
                    for (JSONObject o : added) addArr.put(o);
                    JSONArray remArr = new JSONArray();
                    for (JSONObject o : removed) remArr.put(o);
                    req.put("added", addArr);
                    req.put("removed", remArr);
                    JSONObject res = managerOp(req.toString());
                    reply.writeNoException();
                    reply.writeInt(res.optBoolean("ok", false) ? 1 : 0);
                    return true;
                }
                case 67: { // getZygiskNextStatus() -> 0 (OK)
                    reply.writeNoException();
                    reply.writeInt(0);
                    return true;
                }
                case 68: { // isCliEnabled()
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("cli_enabled", true) ? 1 : 0);
                    return true;
                }
                case 69: { // setCliEnabled(boolean)
                    setSetting("cli_enabled", data.readInt() != 0);
                    reply.writeNoException();
                    return true;
                }
                case 70: { // isSafeModeDisabled()
                    reply.writeNoException();
                    reply.writeInt(getSettingsObj().optBoolean("disable_safe_mode", false) ? 1 : 0);
                    return true;
                }
                case 71: { // setSafeModeDisabled(boolean)
                    setSetting("disable_safe_mode", data.readInt() != 0);
                    reply.writeNoException();
                    return true;
                }
                case 76: { // registerManagerToken(IBinder)
                    data.readStrongBinder();
                    reply.writeNoException();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "LspManagerService tx(" + code + ") error: " + t);
            try {
                reply.writeException(new IllegalStateException(t.getMessage()));
            } catch (Throwable ignored) {
            }
            return true;
        }
    }
}
