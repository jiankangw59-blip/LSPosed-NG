package org.lsposed.ng.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * `system_server`-side host for the official Parasitic Manager (`manager.apk`).
 *
 * Full official LSPosed (`ParasiticManagerSystemHooker`) parity:
 *   1. Publishes `LspManagerService` (`org.lsposed.lspd.ILSPManagerService`) to `BridgeHub`
 *   2. Hooks `ActivityTaskSupervisor.resolveActivity` to redirect `CATEGORY_LAUNCH_MANAGER`
 *      intents into a dedicated `org.lsposed.manager` process (UID 2000) with standard theme
 *      and clean Recents flags — leaving stock `com.android.shell` 100% untouched
 *   3. Suppresses Android 12+ `StartingSurfaceController` / legacy `ActivityRecord` splash
 *      screens for `org.lsposed.manager`
 *   4. Intercepts dialer secret code `*#*#5776733#*#*` and KernelSU/Magisk `action.sh`
 *      broadcasts and manages the persistent LSPosed Status Notification
 */
public final class ParasiticManagerHost {
    public static final String PARASITIC_MANAGER_PROCESS = "org.lsposed.manager";
    public static final String CATEGORY_LAUNCH_MANAGER = "org.lsposed.manager.LAUNCH_MANAGER";
    public static final String EXTRA_PARASITIC = "lspd_ng_parasitic";
    public static final String ACTION_OPEN_MANAGER = "org.lsposed.ng.ACTION_OPEN_MANAGER";
    public static final String PARASITIC_HOST_PKG = "com.android.shell";
    public static final String PARASITIC_HOST_ACTIVITY = "com.android.shell.BugreportWarningActivity";
    public static final String STAGED_MANAGER_APK = "/data/misc/lspd_ng/manager.apk";

    private static final String CHANNEL_ID = "lsposed_ng_status";
    private static final String LEGACY_CHANNEL_ID = "lsposed_status";
    private static final int NOTIFICATION_ID = 5776733;

    private static volatile boolean sInstalled = false;
    private static volatile boolean sBootReady = false;
    private static volatile Context sSystemContext = null;
    private static volatile LspManagerService sManagerService = null;
    private static volatile long sLastLaunchMs = 0L;

    public static void install(ClassLoader sysCl) {
        if (sInstalled) return;
        sInstalled = true;
        sManagerService = new LspManagerService();
        BridgeHub.setManagerServiceBinder(sManagerService);
        BridgeHub.setManagerApkPath(STAGED_MANAGER_APK);

        hookActivityResolution(sysCl);
        hookSplashScreenSuppression(sysCl);

        try {
            Class<?> amsCls = sysCl.loadClass("com.android.server.am.ActivityManagerService");
            for (Method m : amsCls.getDeclaredMethods()) {
                if ("finishBooting".equals(m.getName())) {
                    HookBridge.registerHook(m, "lspd-ng:ams-boot", Integer.MIN_VALUE / 2,
                            HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                Object res = chain.proceed();
                                onSystemReady();
                                return res;
                            });
                    IpcBridge.sendLog(4, "LSPosed-NG", "ParasiticManagerHost armed on AMS.finishBooting");
                    return;
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "ParasiticManagerHost install warning: " + t);
        }
    }

    /**
     * Exact official LSPosed parity (`ParasiticManagerSystemHooker.hookActivityResolution`):
     * Intercepts `ActivityTaskSupervisor.resolveActivity` for `CATEGORY_LAUNCH_MANAGER` and
     * returns a cloned `ActivityInfo` with `processName = "org.lsposed.manager"`, standard
     * `Theme_DeviceDefault_Settings`, and cleared `FLAG_EXCLUDE_FROM_RECENTS |
     * FLAG_FINISH_ON_CLOSE_SYSTEM_DIALOGS` flags.
     */
    private static void hookActivityResolution(ClassLoader sysCl) {
        try {
            Class<?> supervisorCls = null;
            String[] candidates = {
                "com.android.server.wm.ActivityTaskSupervisor",
                "com.android.server.wm.ActivityStackSupervisor",
                "com.android.server.am.ActivityStackSupervisor"
            };
            for (String name : candidates) {
                try {
                    supervisorCls = Class.forName(name, false, sysCl);
                    break;
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (supervisorCls == null) {
                IpcBridge.sendLog(5, "LSPosed-NG", "ActivityTaskSupervisor not found for parasitic redirection");
                return;
            }
            int hooked = 0;
            for (Method m : supervisorCls.getDeclaredMethods()) {
                if (!"resolveActivity".equals(m.getName())) continue;
                HookBridge.registerHook(m, "lspd-ng:parasitic-resolve", Integer.MAX_VALUE,
                        HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                            Object result = chain.proceed();
                            Object[] args = chain.getArgsArray();
                            if (args.length == 0 || !(args[0] instanceof Intent)) {
                                return result;
                            }
                            Intent intent = (Intent) args[0];
                            if (!intent.hasCategory(CATEGORY_LAUNCH_MANAGER)) {
                                return result;
                            }
                            if (!(result instanceof ActivityInfo)) {
                                return result;
                            }
                            ActivityInfo orig = (ActivityInfo) result;
                            if (!PARASITIC_HOST_PKG.equals(orig.packageName)) {
                                return result;
                            }
                            ActivityInfo redirected = new ActivityInfo(orig);
                            redirected.processName = PARASITIC_MANAGER_PROCESS;
                            redirected.theme = android.R.style.Theme_DeviceDefault_Settings;
                            redirected.flags &= ~(ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS
                                    | ActivityInfo.FLAG_FINISH_ON_CLOSE_SYSTEM_DIALOGS);
                            return redirected;
                        });
                hooked++;
            }
            IpcBridge.sendLog(4, "LSPosed-NG",
                    "ParasiticManagerHost hooked " + supervisorCls.getSimpleName() + ".resolveActivity (" + hooked + ")");
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "hookActivityResolution error: " + t);
        }
    }

    /**
     * Exact official LSPosed parity (`ParasiticManagerSystemHooker.hookSplashScreenSuppression`):
     * Suppresses the stock Shell splash screen when launching `org.lsposed.manager`.
     */
    private static void hookSplashScreenSuppression(ClassLoader sysCl) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                Class<?> ctrlCls = Class.forName("com.android.server.wm.StartingSurfaceController", false, sysCl);
                Class<?> arCls = Class.forName("com.android.server.wm.ActivityRecord", false, sysCl);
                final Field infoField = arCls.getDeclaredField("info");
                infoField.setAccessible(true);
                for (Method m : ctrlCls.getDeclaredMethods()) {
                    if ("createSplashScreenStartingSurface".equals(m.getName())) {
                        HookBridge.registerHook(m, "lspd-ng:parasitic-splash", Integer.MAX_VALUE,
                                HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                    Object[] args = chain.getArgsArray();
                                    if (args.length >= 1 && args[0] != null) {
                                        try {
                                            Object ai = infoField.get(args[0]);
                                            if (ai instanceof ActivityInfo
                                                    && PARASITIC_MANAGER_PROCESS.equals(((ActivityInfo) ai).processName)) {
                                                return null;
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    return chain.proceed();
                                });
                    }
                }
            } else {
                String arName = Build.VERSION.SDK_INT >= 29
                        ? "com.android.server.wm.ActivityRecord"
                        : "com.android.server.am.ActivityRecord";
                Class<?> arCls = Class.forName(arName, false, sysCl);
                final Field infoField = arCls.getDeclaredField("info");
                infoField.setAccessible(true);
                for (Method m : arCls.getDeclaredMethods()) {
                    if ("showStartingWindow".equals(m.getName())) {
                        HookBridge.registerHook(m, "lspd-ng:parasitic-splash-legacy", Integer.MAX_VALUE,
                                HookBridge.ExceptionPolicy.PROTECTIVE, "lspd", chain -> {
                                    Object thiz = chain.getThisObject();
                                    if (thiz != null) {
                                        try {
                                            Object ai = infoField.get(thiz);
                                            if (ai instanceof ActivityInfo
                                                    && PARASITIC_MANAGER_PROCESS.equals(((ActivityInfo) ai).processName)) {
                                                return null;
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    return chain.proceed();
                                });
                    }
                }
            }
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "hookSplashScreenSuppression warning: " + t);
        }
    }

    private static void onSystemReady() {
        if (sBootReady) return;
        sBootReady = true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getDeclaredMethod("currentActivityThread").invoke(null);
            Context ctx = (Context) atCls.getDeclaredMethod("getSystemContext").invoke(at);
            sSystemContext = ctx;
            if (ctx == null) return;

            new Handler(Looper.getMainLooper()).post(() -> {
                registerReceivers(ctx);
                String res = IpcBridge.daemonRpc(IpcBridge.OP_MANAGER_OP, "{\"op\":\"get_settings\"}");
                boolean showNotif = res == null || !res.contains("\"status_notification\":false");
                updateStatusNotification(showNotif);
            });
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "ParasiticManagerHost onSystemReady error: " + t);
        }
    }

    private static void registerReceivers(Context ctx) {
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (ACTION_OPEN_MANAGER.equals(action)
                            || "android.telephony.action.SECRET_CODE".equals(action)
                            || "android.provider.Telephony.SECRET_CODE".equals(action)) {
                        launchParasiticManager();
                    }
                }
            };

            IntentFilter secretFilter = new IntentFilter();
            secretFilter.addAction("android.telephony.action.SECRET_CODE");
            secretFilter.addAction("android.provider.Telephony.SECRET_CODE");
            secretFilter.addDataScheme("android_secret_code");
            secretFilter.addDataAuthority("5776733", null);
            registerCompat(ctx, receiver, secretFilter);

            IntentFilter openFilter = new IntentFilter(ACTION_OPEN_MANAGER);
            registerCompat(ctx, receiver, openFilter);
            IpcBridge.sendLog(4, "LSPosed-NG", "ParasiticManagerHost receivers registered (*#*#5776733#*#*)");
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "registerReceivers error: " + t);
        }
    }

    private static void registerCompat(Context ctx, BroadcastReceiver r, IntentFilter f) {
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
        } else {
            ctx.registerReceiver(r, f);
        }
    }

    public static void updateStatusNotification(boolean show) {
        Context ctx = sSystemContext;
        if (ctx == null) return;
        long ident = Binder.clearCallingIdentity();
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (!show) {
                nm.cancel(NOTIFICATION_ID);
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    nm.deleteNotificationChannel(LEGACY_CHANNEL_ID);
                } catch (Throwable ignored) {
                }
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "LSPosed", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            Intent openIntent = new Intent(ACTION_OPEN_MANAGER);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, openIntent, piFlags);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            b.setContentTitle("LSPosed 已加载")
                    .setContentText("点按打开 LSPosed 寄生管理器")
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setContentIntent(pi);
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (Throwable t) {
            IpcBridge.sendLog(5, "LSPosed-NG", "updateStatusNotification error: " + t);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    public static void launchParasiticManager() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastLaunchMs < 800L) return;
        sLastLaunchMs = now;
        long ident = Binder.clearCallingIdentity();
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.setComponent(new ComponentName(PARASITIC_HOST_PKG, PARASITIC_HOST_ACTIVITY));
            intent.addCategory(CATEGORY_LAUNCH_MANAGER);
            intent.putExtra(EXTRA_PARASITIC, true);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            startActivityAsUser(intent, 0);
            IpcBridge.sendLog(4, "LSPosed-NG",
                    "Launched Parasitic Manager (" + PARASITIC_MANAGER_PROCESS + ") via " + PARASITIC_HOST_PKG);
        } catch (Throwable t) {
            IpcBridge.sendLog(6, "LSPosed-NG", "launchParasiticManager error: " + t);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    public static void startActivityAsUser(Intent intent, int userId) {
        Context ctx = sSystemContext;
        if (ctx == null || intent == null) return;
        try {
            Method m = Context.class.getMethod("startActivityAsUser", Intent.class, UserHandle.class);
            Method of = UserHandle.class.getMethod("of", int.class);
            UserHandle uh = (UserHandle) of.invoke(null, userId);
            m.invoke(ctx, intent, uh);
            return;
        } catch (Throwable ignored) {
        }
        try {
            ctx.startActivity(intent);
        } catch (Throwable ignored) {
        }
    }
}
