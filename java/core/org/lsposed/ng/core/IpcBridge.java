package org.lsposed.ng.core;

import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight JNI UDS bridge from scoped processes to pure-native Rust `lspd`.
 */
public final class IpcBridge {
    private static final int OP_REMOTE_PREFS_GET = 0x0006;
    private static final int OP_REMOTE_FILE_LIST = 0x0007;
    private static final int OP_HOOK_DEBUG_RECORD = 0x0009;

    private static volatile String sProcessName = "";

    public static void setProcessName(String procName) {
        sProcessName = procName != null ? procName : "";
    }

    public static void sendLog(int level, String tag, String message) {
        String t = tag != null ? tag : "LSPosed-NG";
        String m = message != null ? message : "";
        try {
            android.util.Log.println(level >= 2 && level <= 7 ? level : 4, t, m);
        } catch (Throwable ignored) {
        }
        try {
            nativeSendLog(level, t, m);
        } catch (Throwable ignored) {
        }
    }

    public static void recordHookDebug(String modulePkg, String method, String hookId, int priority, int apiVer) {
        try {
            String json = "{\"pid\":" + android.os.Process.myPid()
                    + ",\"process_name\":\"" + escape(sProcessName)
                    + "\",\"module_pkg\":\"" + escape(modulePkg)
                    + "\",\"target_method\":\"" + escape(method)
                    + "\",\"hook_id\":\"" + escape(hookId)
                    + "\",\"priority\":" + priority
                    + ",\"api_version\":" + apiVer + "}";
            nativeJsonQuery(OP_HOOK_DEBUG_RECORD, json);
        } catch (Throwable ignored) {
        }
    }

    public static String queryRemotePrefsJson(String modulePkg, String group) {
        String req = "{\"module_pkg\":\"" + escape(modulePkg)
                + "\",\"group\":\"" + escape(group) + "\"}";
        String res = nativeJsonQuery(OP_REMOTE_PREFS_GET, req);
        return res != null ? res : "{}";
    }

    public static String[] listRemoteFiles(String modulePkg) {
        String res = nativeJsonQuery(OP_REMOTE_FILE_LIST, modulePkg != null ? modulePkg : "");
        if (res == null || res.length() < 2) return new String[0];
        // Minimal JSON string-array parser (avoids org.json overhead in early boot)
        List<String> items = new ArrayList<>();
        int i = 0;
        int n = res.length();
        while (i < n) {
            int q1 = res.indexOf('"', i);
            if (q1 < 0) break;
            int q2 = res.indexOf('"', q1 + 1);
            if (q2 < 0) break;
            items.add(res.substring(q1 + 1, q2));
            i = q2 + 1;
        }
        return items.toArray(new String[0]);
    }

    public static ParcelFileDescriptor openRemoteFile(String modulePkg, String name) throws FileNotFoundException {
        String req = "{\"module_pkg\":\"" + escape(modulePkg)
                + "\",\"name\":\"" + escape(name) + "\"}";
        int fd = nativeOpenRemoteFileFd(req);
        if (fd < 0) {
            throw new FileNotFoundException("Remote file not found: " + name);
        }
        return ParcelFileDescriptor.adoptFd(fd);
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static native void nativeSendLog(int level, String tag, String msg);
    private static native String nativeJsonQuery(int opcode, String jsonPayload);
    private static native int nativeOpenRemoteFileFd(String jsonPayload);
}
