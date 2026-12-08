package org.lsposed.ng.core;

import android.content.SharedPreferences;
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
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/**
 * Read-only SharedPreferences implementation backed by preloaded module preferences
 * delivered inline from Rust `lspd`:
 *   1. Android `shared_prefs/*.xml` (including LSPosed v2.x `<misc_path>/prefs/<pkg>/*.xml`)
 *   2. SQLite `module_configs` Java-serialized BLOBs (`{"__lspn_jser__": {"k": "<base64>"}}`)
 *   3. Plain JSON fallback / live UDS fallback in privileged processes.
 */
public final class RemotePreferences implements SharedPreferences {
    // modulePkg -> (groupName -> ordered list of raw XML / JSON / __lspn_jser__ blobs)
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, CopyOnWriteArrayList<String>>> PRELOADED =
            new ConcurrentHashMap<>();

    private final Map<String, Object> values = new HashMap<>();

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
        String effectiveGroup = group != null ? group : "default";
        List<String> blobs = findPreloaded(modulePkg, effectiveGroup);
        if (blobs != null && !blobs.isEmpty()) {
            for (String raw : blobs) {
                parseRaw(raw);
            }
        } else {
            String live = IpcBridge.queryRemotePrefsJson(modulePkg, effectiveGroup);
            parseRaw(live);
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

    private void parseRaw(String raw) {
        if (raw == null) return;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return;
        if (trimmed.startsWith("<")) {
            parseAndroidPrefsXml(trimmed);
        } else if (trimmed.startsWith("{")) {
            parseJson(trimmed);
        }
    }

    private void parseJson(String json) {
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
                        values.put(k, decoded);
                    }
                }
                return;
            }
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                values.put(k, obj.opt(k));
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object decodeJavaSerialized(String b64) {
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

    private void parseAndroidPrefsXml(String xml) {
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
                        values.put(name, Boolean.parseBoolean(val));
                    } else if ("int".equals(tag) && name != null && val != null) {
                        values.put(name, Integer.parseInt(val));
                    } else if ("long".equals(tag) && name != null && val != null) {
                        values.put(name, Long.parseLong(val));
                    } else if ("float".equals(tag) && name != null && val != null) {
                        values.put(name, Float.parseFloat(val));
                    } else if ("string".equals(tag)) {
                        String text = parser.nextText();
                        if (currentSet != null) {
                            currentSet.add(text);
                        } else if (name != null) {
                            values.put(name, text);
                        }
                    } else if ("set".equals(tag) && name != null) {
                        currentSetName = name;
                        currentSet = new HashSet<>();
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    if ("set".equals(parser.getName()) && currentSetName != null && currentSet != null) {
                        values.put(currentSetName, currentSet);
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
        return Collections.unmodifiableMap(values);
    }

    @Override
    public String getString(String key, String defValue) {
        Object v = values.get(key);
        return v != null ? String.valueOf(v) : defValue;
    }

    @SuppressWarnings("unchecked")
    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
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
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
}
