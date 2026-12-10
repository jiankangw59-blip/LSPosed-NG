package org.lsposed.ng.core;

import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

/**
 * Dual-mode IPC bridge:
 *   - Inside `system_server`: talks directly to pure-native Rust `lspd` over the
 *     persistent root-authenticated UDS FD handed off by Zygisk companion.
 *   - Inside scoped apps & module self-apps: routes seamlessly over standard Android
 *     Binder (`BridgeHub` in `system_server`), guaranteeing ZERO SELinux denials!
 */
public final class IpcBridge {
    public static final int OP_REMOTE_PREFS_GET = 0x0006;
    public static final int OP_REMOTE_FILE_LIST = 0x0007;
    public static final int OP_REMOTE_FILE_OPEN = 0x0008;
    public static final int OP_HOOK_DEBUG_RECORD = 0x0009;
    public static final int OP_REMOTE_PREFS_SET = 0x000A;
    public static final int OP_REMOTE_PREFS_DELETE = 0x000B;
    public static final int OP_REMOTE_FILE_OPEN_RW = 0x000C;
    public static final int OP_REMOTE_FILE_DELETE = 0x000D;
    public static final int OP_LOGS_OPEN_FD = 0x000E;
    public static final int OP_MANAGER_OP = 0x000F;

    private static volatile String sProcessName = "";
    private static volatile boolean sIsSystemServer = false;

    public static void setProcessInfo(String procName, boolean isSystemServer) {
        sProcessName = procName != null ? procName : "";
        sIsSystemServer = isSystemServer;
    }

    public static void setProcessName(String procName) {
        sProcessName = procName != null ? procName : "";
    }

    public static boolean isSystemServer() {
        return sIsSystemServer;
    }

    public static boolean hasDaemonChannel() {
        try {
            return nativeHasDaemonChannel();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void sendLog(int level, String tag, String message) {
        String t = tag != null ? tag : "LSPosed-NG";
        String m = message != null ? message : "";
        try {
            android.util.Log.println(level >= 2 && level <= 7 ? level : 4, t, m);
        } catch (Throwable ignored) {
        }
        if (sIsSystemServer) {
            try {
                nativeSendLog(level, t, m);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void recordHookDebug(String modulePkg, String method, String hookId, int priority, int apiVer) {
        String json = "{\"pid\":" + android.os.Process.myPid()
                + ",\"process_name\":\"" + escape(sProcessName)
                + "\",\"module_pkg\":\"" + escape(modulePkg)
                + "\",\"target_method\":\"" + escape(method)
                + "\",\"hook_id\":\"" + escape(hookId)
                + "\",\"priority\":" + priority
                + ",\"api_version\":" + apiVer + "}";
        if (sIsSystemServer) {
            try {
                nativeJsonQuery(OP_HOOK_DEBUG_RECORD, json);
            } catch (Throwable ignored) {
            }
        } else {
            BridgeHub.clientRecordHookDebug(json);
        }
    }

    public static String daemonRpc(int opcode, String jsonPayload) {
        try {
            return nativeJsonQuery(opcode, jsonPayload != null ? jsonPayload : "");
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static int daemonOpenFd(int opcode, String jsonPayload) {
        try {
            return nativeOpenFdRpc(opcode, jsonPayload != null ? jsonPayload : "");
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static String queryRemotePrefsJson(String modulePkg, String group) {
        return queryRemotePrefsJson(modulePkg, android.os.Process.myUid() / 100000, group);
    }

    public static String queryRemotePrefsJson(String modulePkg, int userId, String group) {
        if (sIsSystemServer) {
            String req = "{\"module_pkg\":\"" + escape(modulePkg)
                    + "\",\"user_id\":" + userId
                    + ",\"group\":\"" + escape(group) + "\"}";
            String res = daemonRpc(OP_REMOTE_PREFS_GET, req);
            return res != null ? res : "{}";
        }
        String viaBinder = BridgeHub.clientGetRemotePrefsJson(modulePkg, group);
        return viaBinder != null ? viaBinder : "{}";
    }

    public static String[] listRemoteFiles(String modulePkg) {
        if (sIsSystemServer) {
            String res = daemonRpc(OP_REMOTE_FILE_LIST, modulePkg != null ? modulePkg : "");
            return parseJsonStringArray(res);
        }
        return BridgeHub.clientListRemoteFiles(modulePkg);
    }

    public static ParcelFileDescriptor openRemoteFile(String modulePkg, String name) throws FileNotFoundException {
        if (sIsSystemServer) {
            String req = "{\"module_pkg\":\"" + escape(modulePkg)
                    + "\",\"name\":\"" + escape(name) + "\"}";
            int fd = daemonOpenFd(OP_REMOTE_FILE_OPEN, req);
            if (fd < 0) {
                throw new FileNotFoundException("Remote file not found: " + name);
            }
            return ParcelFileDescriptor.adoptFd(fd);
        }
        ParcelFileDescriptor pfd = BridgeHub.clientOpenRemoteFile(modulePkg, name);
        if (pfd == null) {
            throw new FileNotFoundException("Remote file not found: " + name);
        }
        return pfd;
    }

    public static String[] parseJsonStringArray(String res) {
        if (res == null || res.length() < 2) return new String[0];
        List<String> items = new ArrayList<>();
        int i = 0;
        int n = res.length();
        while (i < n) {
            int q1 = res.indexOf('"', i);
            if (q1 < 0) break;
            StringBuilder sb = new StringBuilder();
            int j = q1 + 1;
            while (j < n) {
                char ch = res.charAt(j);
                if (ch == '\\' && j + 1 < n) {
                    sb.append(res.charAt(j + 1));
                    j += 2;
                    continue;
                }
                if (ch == '"') break;
                sb.append(ch);
                j++;
            }
            items.add(sb.toString());
            i = j + 1;
        }
        return items.toArray(new String[0]);
    }

    public static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c); break;
            }
        }
        return sb.toString();
    }

    private static native void nativeSendLog(int level, String tag, String msg);
    private static native String nativeJsonQuery(int opcode, String jsonPayload);
    private static native int nativeOpenFdRpc(int opcode, String jsonPayload);
    private static native boolean nativeHasDaemonChannel();
}
