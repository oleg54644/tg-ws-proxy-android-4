package io.github.tgwsproxy;

import android.content.Context;
import android.content.SharedPreferences;

import io.github.tgwsproxy.core.ProxyConfig;

/** Persistent settings. */
public final class Prefs {
    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (!ProxyConfig.isValidSecret(sp.getString("secret", ""))) {
            sp.edit().putString("secret", ProxyConfig.randomSecret()).apply();
        }
    }

    public int port() {
        return sp.getInt("port", 1443);
    }

    public boolean lan() {
        return sp.getBoolean("lan", false);
    }

    public String secret() {
        return sp.getString("secret", "");
    }

    public String dcIps() {
        return sp.getString("dcIps", ProxyConfig.defaultDcText());
    }

    public boolean cfFallback() {
        return sp.getBoolean("cfFallback", true);
    }

    public String cfDomains() {
        return sp.getString("cfDomains", "");
    }

    public boolean cfRefresh() {
        return sp.getBoolean("cfRefresh", true);
    }

    public boolean tcpFallback() {
        return sp.getBoolean("tcpFallback", true);
    }

    public boolean verbose() {
        return sp.getBoolean("verbose", false);
    }

    public boolean autostart() {
        return sp.getBoolean("autostart", false);
    }

    public boolean wakelock() {
        return sp.getBoolean("wakelock", false);
    }

    public boolean wasRunning() {
        return sp.getBoolean("wasRunning", false);
    }

    public void setWasRunning(boolean v) {
        sp.edit().putBoolean("wasRunning", v).apply();
    }

    public SharedPreferences.Editor edit() {
        return sp.edit();
    }

    /** Builds the core config from the stored settings. */
    public ProxyConfig toConfig() {
        ProxyConfig c = new ProxyConfig();
        c.host = lan() ? "0.0.0.0" : "127.0.0.1";
        c.port = port();
        c.secret = secret();
        c.dcRedirects = ProxyConfig.parseDcIps(dcIps());
        c.cfFallback = cfFallback();
        c.cfDomains = ProxyConfig.splitDomains(cfDomains());
        c.cfRefresh = cfRefresh();
        c.tcpFallback = tcpFallback();
        c.verbose = verbose();
        return c;
    }

    public String link() {
        return ProxyConfig.link("127.0.0.1", port(), secret());
    }
}
