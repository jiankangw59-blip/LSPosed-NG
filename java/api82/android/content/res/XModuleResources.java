package android.content.res;

import java.lang.reflect.Method;

@SuppressWarnings("deprecation")
public class XModuleResources extends Resources {
    private XModuleResources(AssetManager assets, android.util.DisplayMetrics metrics, Configuration config) {
        super(assets, metrics, config);
    }

    public static XModuleResources createInstance(String path, XResources origRes) {
        if (path == null) {
            throw new IllegalArgumentException("path must not be null");
        }
        try {
            AssetManager am = AssetManager.class.getDeclaredConstructor().newInstance();
            Method addAssetPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
            addAssetPath.setAccessible(true);
            addAssetPath.invoke(am, path);
            if (origRes != null) {
                return new XModuleResources(am, origRes.getDisplayMetrics(), origRes.getConfiguration());
            }
            return new XModuleResources(am, null, null);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    public XResForwarder fwd(int id) {
        return new XResForwarder(this, id);
    }
}
