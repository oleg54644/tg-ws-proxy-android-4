package io.github.tgwsproxy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import io.github.tgwsproxy.core.ProxyConfig;
import io.github.tgwsproxy.core.ProxyServer;

/** Foreground service that keeps the proxy alive in the background. */
public class ProxyService extends Service {
    public static final String ACTION_START = "io.github.tgwsproxy.START";
    public static final String ACTION_STOP = "io.github.tgwsproxy.STOP";
    public static final String ACTION_RESTART = "io.github.tgwsproxy.RESTART";

    private static final String CHANNEL_ID = "proxy";
    private static final int NOTIFICATION_ID = 1;

    private static volatile boolean running = false;
    private static volatile String lastError = null;

    private ProxyServer server;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback netCallback;

    public static boolean isRunning() {
        return running;
    }

    public static String lastError() {
        return lastError;
    }

    public static void start(Context ctx) {
        send(ctx, ACTION_START);
    }

    public static void restart(Context ctx) {
        send(ctx, ACTION_RESTART);
    }

    public static void stop(Context ctx) {
        if (!running) return;
        send(ctx, ACTION_STOP);
    }

    private static void send(Context ctx, String action) {
        Intent i = new Intent(ctx, ProxyService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            shutdown(true);
            return START_NOT_STICKY;
        }

        // Must be called quickly after startForegroundService().
        enterForeground(getString(R.string.notif_starting));

        if (ACTION_RESTART.equals(action)) stopServer();
        if (server == null) startServer();
        return START_STICKY;
    }

    private void startServer() {
        Prefs prefs = new Prefs(this);
        lastError = null;
        try {
            ProxyConfig cfg = prefs.toConfig();
            AppLog.INSTANCE.log("INFO", getString(R.string.log_starting));
            server = new ProxyServer(cfg, AppLog.INSTANCE);
            server.start();
            running = true;
            prefs.setWasRunning(true);
            acquireWakeLock(prefs);
            registerNetworkCallback();
            updateNotification(getString(R.string.notif_running, cfg.port));
        } catch (Exception e) {
            lastError = String.valueOf(e.getMessage() != null ? e.getMessage() : e);
            AppLog.INSTANCE.log("ERROR", getString(R.string.log_start_failed, lastError));
            server = null;
            shutdown(false);
        }
    }

    private void stopServer() {
        unregisterNetworkCallback();
        if (server != null) {
            server.stop();
            server = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        running = false;
    }

    private void shutdown(boolean userRequested) {
        stopServer();
        if (userRequested) new Prefs(this).setWasRunning(false);
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopServer();
        super.onDestroy();
    }

    // ---- wake lock / network ---------------------------------------------------

    private void acquireWakeLock(Prefs prefs) {
        if (!prefs.wakelock()) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tgwsproxy:proxy");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        netCallback = new ConnectivityManager.NetworkCallback() {
            private boolean first = true;

            @Override
            public void onAvailable(Network network) {
                if (first) {
                    first = false;
                    return;
                }
                ProxyServer s = server;
                if (s != null) s.resetFailures();
            }
        };
        try {
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (RuntimeException e) {
            netCallback = null;
        }
    }

    private void unregisterNetworkCallback() {
        if (netCallback == null) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        try {
            if (cm != null) cm.unregisterNetworkCallback(netCallback);
        } catch (RuntimeException ignore) {
            // already unregistered
        }
        netCallback = null;
    }

    // ---- notification ----------------------------------------------------------

    private void enterForeground(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent open = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), piFlags);
        PendingIntent stop = PendingIntent.getService(
                this, 1, new Intent(this, ProxyService.class).setAction(ACTION_STOP), piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_notification),
                        getString(R.string.notif_stop), stop).build());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }
}
