package de.robv.android.xposed;

import android.content.SharedPreferences;
import java.io.File;
import java.util.Map;
import java.util.Set;
import org.lsposed.ng.core.RemotePreferences;

public class XSharedPreferences implements SharedPreferences {
    private final String packageName;
    private final String prefName;
    private volatile RemotePreferences delegate;

    public XSharedPreferences(String packageName) {
        this(packageName, packageName + "_preferences");
    }

    public XSharedPreferences(String packageName, String prefFileName) {
        this.packageName = packageName;
        this.prefName = prefFileName;
        reload();
    }

    public XSharedPreferences(File prefFile) {
        this.packageName = prefFile != null ? prefFile.getParent() : "";
        this.prefName = prefFile != null ? prefFile.getName().replace(".xml", "") : "default";
        reload();
    }

    public void reload() {
        this.delegate = new RemotePreferences(packageName, prefName);
    }

    public boolean makeWorldReadable() { return true; }

    @Override public Map<String, ?> getAll() { return delegate.getAll(); }
    @Override public String getString(String key, String defValue) { return delegate.getString(key, defValue); }
    @Override public Set<String> getStringSet(String key, Set<String> defValues) { return delegate.getStringSet(key, defValues); }
    @Override public int getInt(String key, int defValue) { return delegate.getInt(key, defValue); }
    @Override public long getLong(String key, long defValue) { return delegate.getLong(key, defValue); }
    @Override public float getFloat(String key, float defValue) { return delegate.getFloat(key, defValue); }
    @Override public boolean getBoolean(String key, boolean defValue) { return delegate.getBoolean(key, defValue); }
    @Override public boolean contains(String key) { return delegate.contains(key); }
    @Override public Editor edit() { return delegate.edit(); }
    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
}
