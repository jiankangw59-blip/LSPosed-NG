package org.lsposed.ng.core;

import android.content.SharedPreferences;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/**
 * Read-only SharedPreferences implementation backed by Rust `lspd`'s SQLite `configs` table
 * for Modern Xposed API 102 `getRemotePreferences(group)`.
 */
public final class RemotePreferences implements SharedPreferences {
    private final Map<String, Object> values = new HashMap<>();

    public RemotePreferences(String modulePkg, String group) {
        String raw = IpcBridge.queryRemotePrefsJson(modulePkg, group);
        try {
            JSONObject obj = new JSONObject(raw);
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                values.put(k, obj.opt(k));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public Map<String, ?> getAll() {
        return Collections.unmodifiableMap(values);
    }

    @Override
    public String getString(String key, String defValue) {
        Object v = values.get(key);
        return v != null ? String.valueOf(v) : defValue;
    }

    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
        Object v = values.get(key);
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
        Object v = values.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (NumberFormatException ignored) {}
        }
        return defValue;
    }

    @Override
    public long getLong(String key, long defValue) {
        Object v = values.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong((String) v); } catch (NumberFormatException ignored) {}
        }
        return defValue;
    }

    @Override
    public float getFloat(String key, float defValue) {
        Object v = values.get(key);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            try { return Float.parseFloat((String) v); } catch (NumberFormatException ignored) {}
        }
        return defValue;
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        Object v = values.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return defValue;
    }

    @Override
    public boolean contains(String key) {
        return values.containsKey(key);
    }

    @Override
    public Editor edit() {
        throw new UnsupportedOperationException("RemotePreferences is read-only inside target apps");
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    }
}
