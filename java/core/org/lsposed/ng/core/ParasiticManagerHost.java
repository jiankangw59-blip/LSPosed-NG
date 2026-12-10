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
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import java.lang.reflect.Method;

/**
 * `system_server`-side host for the official Parasitic Manager (`manager.apk`).
 *
 * Responsibilities:
 *   1. Publishes `LspManagerService` (`org.lsposed.lspd.ILSPManagerService`) to `BridgeHub`
 *   2. Intercepts dialer secret code `*#*#5776733#*#*` (`android.telephony.action.SECRET_CODE`)
 *      and KernelSU/Magisk `action.sh` broadcasts to open the Parasitic Manager
 *   3. Posts & manages the persistent LSPosed Status Notification (tapping opens Manager!)
 *   4. Launches `com.android.shell/.BugreportWarningActivity` tagged with `LAUNCH_MANAGER`
 */
public final class ParasiticManagerHost {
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

    private static void onSystemReady() {
        if (sBootReady) return;
        sBootReady = true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getDeclaredMethod("currentActivityThread").invoke(null);
            Context ctx = (Context) atCls.getDeclaredMethod("getSystemContext").invoke(at);
            sSystemContext = ctx;
            if (ctx == null) return;

            // Register secret code (*#*#5776733#*#* & action.sh) + notification tap receiver
            new Handler(Looper.getMainLooper()).post(() -> {
                registerReceivers(ctx);
                // Show status notification if enabled in settings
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
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            startActivityAsUser(intent, 0);
            IpcBridge.sendLog(4, "LSPosed-NG", "Launched Parasitic Manager via " + PARASITIC_HOST_PKG);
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
