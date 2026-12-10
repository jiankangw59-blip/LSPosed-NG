package android.content.res;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.callbacks.XC_LayoutInflated;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.lsposed.ng.core.HookBridge;
import org.lsposed.ng.core.IpcBridge;

/**
 * Working API 82 `XResources` implementation powered by LSPlant hooks on `Resources` and `LayoutInflater`
 * (works seamlessly across Android 9–17 without brittle native libandroidfw offsets).
 */
@SuppressWarnings("deprecation")
public class XResources extends Resources {
    private static final ConcurrentHashMap<Integer, Object> SYSTEM_REPLACEMENTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ConcurrentHashMap<Integer, Object>> PKG_REPLACEMENTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, CopyOnWriteArrayList<XC_LayoutInflated>> LAYOUT_HOOKS =
            new ConcurrentHashMap<>();
    private static volatile boolean sResourceHooksInstalled = false;

    private final String packageName;
    private final Resources targetResources;

    public XResources(AssetManager assets, DisplayMetrics metrics, Configuration config) {
        super(assets, metrics, config);
        this.packageName = "android";
        this.targetResources = this;
    }

    public XResources(String packageName, Resources targetResources) {
        super(targetResources.getAssets(), targetResources.getDisplayMetrics(), targetResources.getConfiguration());
        this.packageName = packageName != null ? packageName : "";
        this.targetResources = targetResources;
    }

    public String getPackageName() {
        return packageName;
    }

    public void setReplacement(int id, Object replacement) {
        ensureHooksInstalled();
        if (id == 0) return;
        ConcurrentHashMap<Integer, Object> map =
                PKG_REPLACEMENTS.computeIfAbsent(packageName, k -> new ConcurrentHashMap<>());
        if (replacement == null) map.remove(id);
        else map.put(id, replacement);
    }

    public void setReplacement(String fullName, Object replacement) {
        int id = resolveId(fullName);
        if (id != 0) setReplacement(id, replacement);
    }

    public void setReplacement(String pkg, String type, String name, Object replacement) {
        int id = targetResources.getIdentifier(name, type, pkg);
        if (id != 0) setReplacement(id, replacement);
    }

    public XC_LayoutInflated.Unhook hookLayout(int id, XC_LayoutInflated callback) {
        ensureHooksInstalled();
        if (id != 0 && callback != null) {
            LAYOUT_HOOKS.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>()).add(callback);
        }
        return callback.new Unhook(packageName, id);
    }

    public XC_LayoutInflated.Unhook hookLayout(String fullName, XC_LayoutInflated callback) {
        return hookLayout(resolveId(fullName), callback);
    }

    public XC_LayoutInflated.Unhook hookLayout(String pkg, String type, String name, XC_LayoutInflated callback) {
        int id = targetResources.getIdentifier(name, type, pkg);
        return hookLayout(id, callback);
    }

    public static void setSystemWideReplacement(int id, Object replacement) {
        ensureHooksInstalled();
        if (id == 0) return;
        if (replacement == null) SYSTEM_REPLACEMENTS.remove(id);
        else SYSTEM_REPLACEMENTS.put(id, replacement);
    }

    public static void setSystemWideReplacement(String fullName, Object replacement) {
        Resources sys = Resources.getSystem();
        int id = sys != null ? sys.getIdentifier(fullName, null, null) : 0;
        if (id != 0) setSystemWideReplacement(id, replacement);
    }

    public static void setSystemWideReplacement(String pkg, String type, String name, Object replacement) {
        Resources sys = Resources.getSystem();
        int id = sys != null ? sys.getIdentifier(name, type, pkg) : 0;
        if (id != 0) setSystemWideReplacement(id, replacement);
    }

    private int resolveId(String fullName) {
        if (fullName == null || fullName.isEmpty()) return 0;
        int id = targetResources.getIdentifier(fullName, null, packageName);
        if (id == 0) id = targetResources.getIdentifier(fullName, null, null);
        return id;
    }

    private static Object lookupReplacement(Resources res, int id) {
        if (id == 0) return null;
        if (!PKG_REPLACEMENTS.isEmpty()) {
            for (ConcurrentHashMap<Integer, Object> map : PKG_REPLACEMENTS.values()) {
                Object v = map.get(id);
                if (v != null) return v;
            }
        }
        return SYSTEM_REPLACEMENTS.get(id);
    }

    private static synchronized void ensureHooksInstalled() {
        if (sResourceHooksInstalled) return;
        sResourceHooksInstalled = true;
        try {
            hookResourcesMethod("getText", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof CharSequence) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getText(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getString", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof CharSequence) return rep.toString();
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getString(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getBoolean", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof Boolean) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getBoolean(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getInteger", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof Integer) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getInteger(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getColor", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof Integer) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getColor(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getColor", new Class<?>[]{int.class, Resources.Theme.class}, (res, id, rep) -> {
                if (rep instanceof Integer) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getColor(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getDimension", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof DimensionReplacement) {
                    return ((DimensionReplacement) rep).getDimension(res.getDisplayMetrics());
                }
                if (rep instanceof Number) return ((Number) rep).floatValue();
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getDimension(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getDimensionPixelSize", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof DimensionReplacement) {
                    return ((DimensionReplacement) rep).getDimensionPixelSize(res.getDisplayMetrics());
                }
                if (rep instanceof Integer) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getDimensionPixelSize(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getDimensionPixelOffset", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof DimensionReplacement) {
                    return ((DimensionReplacement) rep).getDimensionPixelOffset(res.getDisplayMetrics());
                }
                if (rep instanceof Integer) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getDimensionPixelOffset(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getDrawable", new Class<?>[]{int.class, Resources.Theme.class}, (res, id, rep) -> {
                if (rep instanceof DrawableLoader) {
                    return ((DrawableLoader) rep).newDrawable(new XResources("", res), id);
                }
                if (rep instanceof Integer) {
                    return new ColorDrawable((Integer) rep);
                }
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getDrawable(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getStringArray", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof String[]) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getStringArray(f.getId());
                }
                return null;
            });
            hookResourcesMethod("getIntArray", new Class<?>[]{int.class}, (res, id, rep) -> {
                if (rep instanceof int[]) return rep;
                if (rep instanceof XResForwarder) {
                    XResForwarder f = (XResForwarder) rep;
                    return f.getResources().getIntArray(f.getId());
                }
                return null;
            });

            // Hook LayoutInflater.inflate(int, ViewGroup, boolean) for XC_LayoutInflated
            try {
                Method inflate = LayoutInflater.class.getDeclaredMethod("inflate", int.class, ViewGroup.class, boolean.class);
                HookBridge.registerHook(inflate, "lspd-ng:xres-inflate", Integer.MIN_VALUE / 2,
                        HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                            Object result = chain.proceed();
                            Object[] args = chain.getArgsArray();
                            if (result instanceof View && args.length >= 1 && args[0] instanceof Integer) {
                                int layoutId = (Integer) args[0];
                                CopyOnWriteArrayList<XC_LayoutInflated> cbs = LAYOUT_HOOKS.get(layoutId);
                                if (cbs != null && !cbs.isEmpty()) {
                                    View v = (View) result;
                                    Resources r = v.getResources();
                                    XC_LayoutInflated.LayoutInflatedParam lip = new XC_LayoutInflated.LayoutInflatedParam();
                                    lip.view = v;
                                    lip.res = r != null ? new XResources(v.getContext() != null ? v.getContext().getPackageName() : "", r) : null;
                                    lip.variant = "layout";
                                    for (XC_LayoutInflated cb : cbs) {
                                        try {
                                            cb.handleLayoutInflated(lip);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                }
                            }
                            return result;
                        });
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "XResources hook setup warning: " + t);
        }
    }

    private interface ReplacementConverter {
        Object convert(Resources res, int id, Object replacement) throws Throwable;
    }

    private static void hookResourcesMethod(String name, Class<?>[] params, ReplacementConverter conv) {
        try {
            Method m = Resources.class.getDeclaredMethod(name, params);
            HookBridge.registerHook(m, "lspd-ng:xres:" + name, Integer.MIN_VALUE / 2,
                    HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                        Object thisObj = chain.getThisObject();
                        Object[] args = chain.getArgsArray();
                        if (thisObj instanceof Resources && args.length >= 1 && args[0] instanceof Integer) {
                            int id = (Integer) args[0];
                            Object rep = lookupReplacement((Resources) thisObj, id);
                            if (rep != null) {
                                Object out = conv.convert((Resources) thisObj, id, rep);
                                if (out != null) return out;
                            }
                        }
                        return chain.proceed();
                    });
        } catch (Throwable ignored) {
        }
    }

    public static abstract class DrawableLoader {
        public abstract Drawable newDrawable(XResources res, int id) throws Throwable;
        public Drawable newDrawableForDensity(XResources res, int id, int density) throws Throwable {
            return newDrawable(res, id);
        }
    }

    public static class DimensionReplacement {
        private final float value;
        private final int unit;

        public DimensionReplacement(float value, int unit) {
            this.value = value;
            this.unit = unit;
        }

        public float getDimension(DisplayMetrics metrics) {
            return TypedValue.applyDimension(unit, value, metrics);
        }

        public int getDimensionPixelOffset(DisplayMetrics metrics) {
            return (int) TypedValue.applyDimension(unit, value, metrics);
        }

        public int getDimensionPixelSize(DisplayMetrics metrics) {
            final float f = TypedValue.applyDimension(unit, value, metrics);
            final int res = (int) (f >= 0 ? f + 0.5f : f - 0.5f);
            if (res != 0) return res;
            if (value == 0) return 0;
            return value > 0 ? 1 : -1;
        }
    }

    public static class ResourceNames {
        public final int id;
        public final String pkg;
        public final String name;
        public final String type;
        public final String fullName;

        public ResourceNames(int id, String pkg, String name, String type) {
            this.id = id;
            this.pkg = pkg;
            this.name = name;
            this.type = type;
            this.fullName = pkg + ":" + type + "/" + name;
        }

        public boolean equals(String pkg, String name, String type, int id) {
            return (pkg == null || pkg.equals(this.pkg))
                    && (name == null || name.equals(this.name))
                    && (type == null || type.equals(this.type))
                    && (id == 0 || id == this.id);
        }
    }
}
