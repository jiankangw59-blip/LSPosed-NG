package android.content.res;

import android.graphics.drawable.Drawable;
import de.robv.android.xposed.callbacks.XC_LayoutInflated;

/**
 * Lightweight API 82 `XResources` compatibility layer so modules referencing `XResources`
 * or `IXposedHookInitPackageResources` load cleanly without `NoClassDefFoundError`.
 */
@SuppressWarnings("deprecation")
public class XResources extends Resources {
    public XResources(AssetManager assets, android.util.DisplayMetrics metrics, Configuration config) {
        super(assets, metrics, config);
    }

    public void setReplacement(int id, Object replacement) {}
    public void setReplacement(String fullName, Object replacement) {}
    public void setReplacement(String pkg, String type, String name, Object replacement) {}
    public XC_LayoutInflated.Unhook hookLayout(int id, XC_LayoutInflated callback) { return callback.new Unhook("", id); }
    public XC_LayoutInflated.Unhook hookLayout(String pkg, String type, String name, XC_LayoutInflated callback) { return callback.new Unhook(pkg, 0); }

    public static void setSystemWideReplacement(int id, Object replacement) {}
    public static void setSystemWideReplacement(String fullName, Object replacement) {}
    public static void setSystemWideReplacement(String pkg, String type, String name, Object replacement) {}

    public static abstract class DrawableLoader {
        public abstract Drawable newDrawable(XResources res, int id) throws Throwable;
        public Drawable newDrawableForDensity(XResources res, int id, int density) throws Throwable {
            return newDrawable(res, id);
        }
    }
}
