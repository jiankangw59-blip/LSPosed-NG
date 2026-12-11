package org.lsposed.ng.core;

import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Xml;
import java.io.ByteArrayInputStream;
import java.io.ObjectInputStream;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/**
 * Live-updating, read-only SharedPreferences backed by:
 *   1. Preloaded snapshot from Rust `lspd` (instant zero-latency boot availability)
 *   2. Live query + real-time cross-process change broadcast via `BridgeHub` Binder!
 *
 * Full parity with official LSPosed:
 *   - Supports `registerOnSharedPreferenceChangeListener` / `unregisterOnSharedPreferenceChangeListener`
 *   - Immediately receives `updateRemotePreferences` diffs pushed from the module's UI app
 *   - Supports `reload()` & `getVersion()` for `XSharedPreferences.hasFileChanged()`
 */
public final class RemotePreferences implements SharedPreferences {
    // modulePkg -> (groupName -> ordered list of raw XML / JSON / __lspn_jser__ blobs)
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, CopyOnWriteArrayList<String>>> PRELOADED =
            new ConcurrentHashMap<>();

    // Cached instances per (modulePkg + '\0' + group) so listeners & updates stay unified
    private static final ConcurrentHashMap<String, RemotePreferences> CACHE = new ConcurrentHashMap<>();

    private final String modulePkg;
    private final String group;
    private final ConcurrentHashMap<String, Object> values = new ConcurrentHashMap<>();
    private final CopyOnWriteArraySet<OnSharedPreferenceChangeListener> listeners = new CopyOnWriteArraySet<>();
    private final AtomicLong version = new AtomicLong(1);
    private volatile boolean subscribed = false;
    private final AtomicBoolean localRegistered = new AtomicBoolean(false);
    private final AtomicBoolean retryScheduled = new AtomicBoolean(false);
    private volatile long lastPollMs = 0L;
    private volatile long lastSubAttemptMs = 0L;
    private final BridgeHub.LocalPrefsListener localCallback = this::applyDiffAndNotify;

    private static volatile ScheduledExecutorService sRetryScheduler = null;

    private static ScheduledExecutorService getRetryScheduler() {
        ScheduledExecutorService ex = sRetryScheduler;
        if (ex != null) return ex;
        synchronized (RemotePreferences.class) {
            if (sRetryScheduler == null) {
                sRetryScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "Binder:prefs-sync");
                    t.setDaemon(true);
                    return t;
                });
            }
            return sRetryScheduler;
        }
    }

    private final Binder changeCallback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == 1) {
                data.enforceInterface(BridgeHub.PREFS_LISTENER_DESCRIPTOR);
                Bundle diff = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                if (diff != null) {
                    applyDiffAndNotify(diff);
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    public static RemotePreferences get(String modulePkg, String group) {
        String pkg = modulePkg != null ? modulePkg : "";
        String g = group != null ? group : "default";
        return CACHE.computeIfAbsent(pkg + "\0" + g, k -> new RemotePreferences(pkg, g));
    }

    public static void registerPreloaded(String modulePkg, String[] groups, String[] contents) {
        if (modulePkg == null || groups == null || contents == null) return;
        ConcurrentHashMap<String, CopyOnWriteArrayList<String>> map =
                PRELOADED.computeIfAbsent(modulePkg, k -> new ConcurrentHashMap<>());
        int n = Math.min(groups.length, contents.length);
        for (int i = 0; i < n; i++) {
            if (groups[i] != null && contents[i] != null) {
                map.computeIfAbsent(groups[i], k -> new CopyOnWriteArrayList<>()).add(contents[i]);
            }
        }
    }

    public static List<String> getPreloadedSelfScope(String modulePkg) {
        List<String> blobs = findPreloaded(modulePkg, "__lspn_self_scope__");
        if (blobs == null || blobs.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String b : blobs) {
            if (b == null) continue;
            for (String line : b.split("\n")) {
                String t = line.trim();
                if (!t.isEmpty() && !out.contains(t)) out.add(t);
            }
        }
        return out;
    }

    public RemotePreferences(String modulePkg, String group) {
        this.modulePkg = modulePkg != null ? modulePkg : "";
        this.group = group != null ? group : "default";
        loadInitial();
    }

    private void loadInitial() {
        String live = IpcBridge.queryRemotePrefsJson(modulePkg, group);
        if (live != null) {
            parseRawInto(live, values);
            lastPollMs = SystemClock.uptimeMillis();
        } else {
            List<String> blobs = findPreloaded(modulePkg, group);
            if (blobs != null && !blobs.isEmpty()) {
                for (String raw : blobs) {
                    parseRawInto(raw, values);
                }
            }
        }
        ensureSubscribed();
    }

    public void reload() {
        syncLiveAndNotify(false);
        ensureSubscribed();
    }

    public void refreshIfStale(long minIntervalMs) {
        long now = SystemClock.uptimeMillis();
        if (now - lastPollMs >= minIntervalMs) {
            syncLiveAndNotify(false);
            ensureSubscribed();
        }
    }

    private void syncLiveAndNotify(boolean notifyListeners) {
        String live = IpcBridge.queryRemotePrefsJson(modulePkg, group);
        lastPollMs = SystemClock.uptimeMillis();
        ConcurrentHashMap<String, Object> fresh = new ConcurrentHashMap<>();
        if (live != null) {
            parseRawInto(live, fresh);
        } else {
            List<String> blobs = findPreloaded(modulePkg, group);
            if (blobs != null) {
                for (String raw : blobs) {
                    parseRawInto(raw, fresh);
                }
            }
        }
        if (!fresh.equals(values)) {
            List<String> changedKeys = new ArrayList<>();
            if (notifyListeners && !listeners.isEmpty()) {
                for (Map.Entry<String, Object> e : values.entrySet()) {
                    String k = e.getKey();
                    Object oldV = e.getValue();
                    Object newV = fresh.get(k);
                    if (newV == null || !newV.equals(oldV)) {
                        changedKeys.add(k);
                    }
                }
                for (String k : fresh.keySet()) {
                    if (!values.containsKey(k)) {
                        changedKeys.add(k);
                    }
                }
            }
            values.clear();
            values.putAll(fresh);
            version.incrementAndGet();
            if (notifyListeners && !changedKeys.isEmpty()) {
                for (String key : changedKeys) {
                    for (OnSharedPreferenceChangeListener l : listeners) {
                        try {
                            l.onSharedPreferenceChanged(this, key);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }
    }

    public long getVersion() {
        return version.get();
    }

    private void ensureSubscribed() {
        if (subscribed || modulePkg.isEmpty()) return;
        if (IpcBridge.isSystemServer()) {
            if (localRegistered.compareAndSet(false, true)) {
                BridgeHub.registerLocalPrefsListener(modulePkg, group, localCallback);
            }
            subscribed = true;
            return;
        }
        lastSubAttemptMs = SystemClock.uptimeMillis();
        if (BridgeHub.clientRegisterPrefsListener(modulePkg, group, changeCallback)) {
            subscribed = true;
        } else {
            scheduleSubscribeRetry(0);
        }
    }

    private void maybeLazySubscribe() {
        if (subscribed || modulePkg.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastSubAttemptMs >= 1000L) {
            ensureSubscribed();
        }
    }

    private void scheduleSubscribeRetry(int attempt) {
        if (subscribed || attempt >= 15 || !retryScheduled.compareAndSet(false, true)) return;
        long delayMs = Math.min(500L << Math.min(attempt, 3), 4000L);
        try {
            getRetryScheduler().schedule(() -> {
                retryScheduled.set(false);
                if (subscribed) return;
                if (BridgeHub.clientRegisterPrefsListener(modulePkg, group, changeCallback)) {
                    subscribed = true;
                    // Catch up any changes that occurred before `activity` service was ready
                    syncLiveAndNotify(true);
                } else {
                    scheduleSubscribeRetry(attempt + 1);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            retryScheduled.set(false);
        }
    }

    @SuppressWarnings("unchecked")
    private void applyDiffAndNotify(Bundle diff) {
        diff.setClassLoader(RemotePreferences.class.getClassLoader());
        List<String> changedKeys = new ArrayList<>();
        if (diff.getBoolean("clear", false)) {
            changedKeys.addAll(values.keySet());
            values.clear();
        }
        Object delObj = diff.get("delete");
        if (delObj instanceof Iterable<?>) {
            for (Object k : (Iterable<?>) delObj) {
                if (k != null) {
                    String ks = String.valueOf(k);
                    values.remove(ks);
                    if (!changedKeys.contains(ks)) changedKeys.add(ks);
                }
            }
        } else if (delObj instanceof String[]) {
            for (String k : (String[]) delObj) {
                values.remove(k);
                if (!changedKeys.contains(k)) changedKeys.add(k);
            }
        }
        Object putObj = diff.get("put");
        if (putObj instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) putObj).entrySet()) {
                if (e.getKey() != null) {
                    String ks = String.valueOf(e.getKey());
                    if (e.getValue() == null) values.remove(ks);
                    else values.put(ks, e.getValue());
                    if (!changedKeys.contains(ks)) changedKeys.add(ks);
                }
            }
        } else if (putObj instanceof Bundle) {
            Bundle pb = (Bundle) putObj;
            pb.setClassLoader(RemotePreferences.class.getClassLoader());
            for (String k : pb.keySet()) {
                Object v = pb.get(k);
                if (v == null) values.remove(k);
                else values.put(k, v);
                if (!changedKeys.contains(k)) changedKeys.add(k);
            }
        }
        version.incrementAndGet();
        for (String key : changedKeys) {
            for (OnSharedPreferenceChangeListener l : listeners) {
                try {
                    l.onSharedPreferenceChanged(this, key);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static List<String> findPreloaded(String modulePkg, String group) {
        if (modulePkg == null) return null;
        ConcurrentHashMap<String, CopyOnWriteArrayList<String>> modMap = PRELOADED.get(modulePkg);
        if (modMap == null) return null;
        List<String> exact = modMap.get(group);
        if (exact != null && !exact.isEmpty()) return exact;
        if (group.endsWith(".xml")) {
            exact = modMap.get(group.substring(0, group.length() - 4));
            if (exact != null && !exact.isEmpty()) return exact;
        }
        return null;
    }

    public static Map<String, Object> parseRawToMap(String raw) {
        Map<String, Object> out = new HashMap<>();
        parseRawInto(raw, out);
        return out;
    }

    private static void parseRawInto(String raw, Map<String, Object> target) {
        if (raw == null) return;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return;
        if (trimmed.startsWith("<")) {
            parseAndroidPrefsXml(trimmed, target);
        } else if (trimmed.startsWith("{")) {
            parseJson(trimmed, target);
        }
    }

    private static void parseJson(String json, Map<String, Object> target) {
        try {
            JSONObject obj = new JSONObject(json);
            JSONObject jser = obj.optJSONObject("__lspn_jser__");
            if (jser != null) {
                java.util.Iterator<String> it = jser.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String b64 = jser.optString(k, null);
                    if (b64 == null) continue;
                    Object decoded = decodeJavaSerialized(b64);
                    if (decoded != null) {
                        target.put(k, decoded);
                    }
                }
                return;
            }
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = obj.opt(k);
                if (v != null && v != JSONObject.NULL) {
                    target.put(k, v);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static Object decodeJavaSerialized(String b64) {
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            if (raw == null || raw.length == 0) return null;
            if (raw.length >= 4 && raw[0] == (byte) 0xAC && raw[1] == (byte) 0xED
                    && raw[2] == 0x00 && raw[3] == 0x05) {
                try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(raw))) {
                    return ois.readObject();
                }
            }
            return new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void parseAndroidPrefsXml(String xml, Map<String, Object> target) {
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new StringReader(xml));
            int event = parser.getEventType();
            String currentSetName = null;
            Set<String> currentSet = null;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    String name = parser.getAttributeValue(null, "name");
                    String val = parser.getAttributeValue(null, "value");
                    if ("boolean".equals(tag) && name != null && val != null) {
                        target.put(name, Boolean.parseBoolean(val));
                    } else if ("int".equals(tag) && name != null && val != null) {
                        target.put(name, Integer.parseInt(val));
                    } else if ("long".equals(tag) && name != null && val != null) {
                        target.put(name, Long.parseLong(val));
                    } else if ("float".equals(tag) && name != null && val != null) {
                        target.put(name, Float.parseFloat(val));
                    } else if ("string".equals(tag)) {
                        String text = parser.nextText();
                        if (currentSet != null) {
                            currentSet.add(text);
                        } else if (name != null) {
                            target.put(name, text);
                        }
                    } else if ("set".equals(tag) && name != null) {
                        currentSetName = name;
                        currentSet = new HashSet<>();
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    if ("set".equals(parser.getName()) && currentSetName != null && currentSet != null) {
                        target.put(currentSetName, currentSet);
                        currentSetName = null;
                        currentSet = null;
                    }
                }
                event = parser.next();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public Map<String, ?> getAll() {
        maybeLazySubscribe();
        return Collections.unmodifiableMap(new HashMap<>(values));
    }

    @Override
    public String getString(String key, String defValue) {
        maybeLazySubscribe();
        Object v = values.get(key);
        return v != null ? String.valueOf(v) : defValue;
    }

    @SuppressWarnings("unchecked")
    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
        maybeLazySubscribe();
        Object v = values.get(key);
        if (v instanceof Set<?>) {
            return (Set<String>) v;
        }
        if (v instanceof String) {
            Set<String> s = new HashSet<>();
            for (String part : ((String) v).split(",")) {
                if (!part.isEmpty()) s.add(part);
            }
            return s;
        }
        return defValues;
    }

    @Override
    public int getInt(String key, int defValue) {
        maybeLazySubscribe();
        Object v = values.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (NumberFormatException ignored) {}
        }
        return defValue;
    }

    @Override
    public long getLong(String key, long defValue) {
        maybeLazySubscribe();
        Object v = values.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong((String) v); } catch (NumberFormatException ignored) {}
        }
        return defValue;
    }

    @Override
    public float getFloat(String key, float defValue) {
        maybeLazySubscribe();
        Object v = values.get(key);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            try { return Float.parseFloat((String) v); } catch (NumberFormatException ignored) {}
        }
        return defValue;
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        maybeLazySubscribe();
        Object v = values.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return defValue;
    }

    @Override
    public boolean contains(String key) {
        maybeLazySubscribe();
        return values.containsKey(key);
    }

    @Override
    public Editor edit() {
        throw new UnsupportedOperationException("RemotePreferences is read-only inside target apps");
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        if (listener != null) {
            listeners.add(listener);
            ensureSubscribed();
        }
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }
}
