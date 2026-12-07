package io.github.tgwsproxy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the proxy after device boot / app update when "autostart" is enabled. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent != null ? intent.getAction() : null;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        Prefs p = new Prefs(context);
        if (p.autostart() && (Intent.ACTION_BOOT_COMPLETED.equals(a) || p.wasRunning())) {
            try {
                ProxyService.start(context);
            } catch (RuntimeException e) {
                AppLog.INSTANCE.log("ERROR", "Autostart failed: " + e);
            }
        }
    }
}
