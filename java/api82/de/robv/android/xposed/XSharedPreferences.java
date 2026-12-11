package de.robv.android.xposed;

import android.content.SharedPreferences;
import java.io.File;
import java.util.Map;
import java.util.Set;
import org.lsposed.ng.core.RemotePreferences;

public class XSharedPreferences implements SharedPreferences {
    private final File file;
    private final String packageName;
    private final String prefName;
    private final RemotePreferences delegate;
    private volatile long lastVersion;

    public XSharedPreferences(String packageName) {
        this(packageName, packageName + "_preferences");
    }

    public XSharedPreferences(String packageName, String prefFileName) {
        this.packageName = packageName != null ? packageName : "";
        this.prefName = prefFileName != null ? prefFileName.replace(".xml", "") : "default";
        this.file = new File("/data/user/0/" + this.packageName + "/shared_prefs/" + this.prefName + ".xml");
        this.delegate = RemotePreferences.get(this.packageName, this.prefName);
        this.lastVersion = this.delegate.getVersion();
    }

    public XSharedPreferences(File prefFile) {
        this.file = prefFile;
        this.packageName = extractPackageName(prefFile);
        this.prefName = prefFile != null ? prefFile.getName().replace(".xml", "") : "default";
        this.delegate = RemotePreferences.get(this.packageName, this.prefName);
        this.lastVersion = this.delegate.getVersion();
    }

    private static String extractPackageName(File prefFile) {
        if (prefFile == null) return "";
        File parent = prefFile.getParentFile();
        if (parent == null) return "";
        String parentName = parent.getName();
        if ("shared_prefs".equals(parentName)) {
            File grand = parent.getParentFile();
            return grand != null ? grand.getName() : "";
        }
        return parentName;
    }

    public File getFile() {
        return file;
    }

    public boolean hasFileChanged() {
        if (delegate.getVersion() != lastVersion) {
            return true;
        }
        delegate.refreshIfStale(500L);
        return delegate.getVersion() != lastVersion;
    }

    public void reload() {
        delegate.reload();
        lastVersion = delegate.getVersion();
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
    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {
        delegate.registerOnSharedPreferenceChangeListener(l);
    }
    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {
        delegate.unregisterOnSharedPreferenceChangeListener(l);
    }
}
