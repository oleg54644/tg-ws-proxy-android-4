package io.github.tgwsproxy;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends Activity {
    private static final int MENU_SETTINGS = 1;
    private static final int MAX_LOG_CHARS = 12000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Prefs prefs;

    private TextView statusView;
    private TextView errorView;
    private Button toggleButton;
    private TextView linkView;
    private TextView lanView;
    private Button batteryButton;
    private TextView logView;
    private long shownLogVersion = -1;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        buildUi();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        prefs = new Prefs(this);
        shownLogVersion = -1;
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, MENU_SETTINGS, 0, R.string.settings).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == MENU_SETTINGS) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ---- UI --------------------------------------------------------------------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusView = new TextView(this);
        statusView.setTextSize(20);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setTextColor(0xFFFFFFFF);
        statusView.setPadding(dp(16), dp(18), dp(16), dp(18));
        root.addView(statusView, matchWrap());

        errorView = new TextView(this);
        errorView.setTextColor(0xFFC62828);
        errorView.setPadding(0, dp(8), 0, 0);
        errorView.setVisibility(View.GONE);
        root.addView(errorView, matchWrap());

        toggleButton = new Button(this);
        toggleButton.setTextSize(18);
        toggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ProxyService.isRunning()) {
                    ProxyService.stop(MainActivity.this);
                } else {
                    ProxyService.start(MainActivity.this);
                }
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                }, 400);
            }
        });
        LinearLayout.LayoutParams tp = matchWrap();
        tp.topMargin = dp(12);
        root.addView(toggleButton, tp);

        root.addView(sectionTitle(getString(R.string.link_title)), titleParams());

        linkView = new TextView(this);
        linkView.setTypeface(Typeface.MONOSPACE);
        linkView.setTextSize(13);
        linkView.setTextIsSelectable(true);
        linkView.setPadding(dp(12), dp(12), dp(12), dp(12));
        linkView.setBackground(rounded(0x14000000, 8));
        root.addView(linkView, matchWrap());

        lanView = new TextView(this);
        lanView.setTextSize(13);
        lanView.setPadding(0, dp(6), 0, 0);
        lanView.setTextIsSelectable(true);
        root.addView(lanView, matchWrap());

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button openTg = new Button(this);
        openTg.setText(R.string.btn_open_tg);
        openTg.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openInTelegram();
            }
        });
        Button copy = new Button(this);
        copy.setText(R.string.btn_copy);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyToClipboard(prefs.link());
                Toast.makeText(MainActivity.this, R.string.copied, Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(openTg, half);
        row.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row, matchWrap());

        TextView manual = new TextView(this);
        manual.setTextSize(13);
        manual.setText(R.string.manual_hint);
        manual.setPadding(0, dp(8), 0, 0);
        root.addView(manual, matchWrap());

        batteryButton = new Button(this);
        batteryButton.setText(R.string.battery_btn);
        batteryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestIgnoreBatteryOptimizations();
            }
        });
        LinearLayout.LayoutParams bp = matchWrap();
        bp.topMargin = dp(16);
        root.addView(batteryButton, bp);

        root.addView(sectionTitle(getString(R.string.log_title)), titleParams());

        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(11);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(10), dp(10), dp(10), dp(10));
        logView.setBackground(rounded(0x14000000, 8));
        logView.setMinHeight(dp(120));
        root.addView(logView, matchWrap());

        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        Button logCopy = new Button(this);
        logCopy.setText(R.string.log_copy);
        logCopy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyToClipboard(AppLog.INSTANCE.text());
                Toast.makeText(MainActivity.this, R.string.copied, Toast.LENGTH_SHORT).show();
            }
        });
        Button logClear = new Button(this);
        logClear.setText(R.string.log_clear);
        logClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                AppLog.INSTANCE.clear();
                refresh();
            }
        });
        logRow.addView(logCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        logRow.addView(logClear, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(logRow, matchWrap());

        setContentView(scroll);
    }

    private void refresh() {
        boolean running = ProxyService.isRunning();
        if (running) {
            statusView.setText(getString(R.string.status_running, prefs.lan() ? "0.0.0.0" : "127.0.0.1", prefs.port()));
            statusView.setBackground(rounded(0xFF2E7D32, 12));
            toggleButton.setText(R.string.btn_stop);
        } else {
            statusView.setText(R.string.status_stopped);
            statusView.setBackground(rounded(0xFF757575, 12));
            toggleButton.setText(R.string.btn_start);
        }

        String err = ProxyService.lastError();
        if (!running && err != null) {
            errorView.setText(getString(R.string.start_error, err));
            errorView.setVisibility(View.VISIBLE);
        } else {
            errorView.setVisibility(View.GONE);
        }

        linkView.setText(prefs.link());
        if (prefs.lan()) {
            String ip = lanIp();
            lanView.setText(getString(R.string.lan_hint, ip != null ? ip : "?", prefs.port(), prefs.secret()));
            lanView.setVisibility(View.VISIBLE);
        } else {
            lanView.setVisibility(View.GONE);
        }

        batteryButton.setVisibility(isIgnoringBatteryOptimizations() ? View.GONE : View.VISIBLE);

        long v = AppLog.INSTANCE.version();
        if (v != shownLogVersion) {
            shownLogVersion = v;
            String t = AppLog.INSTANCE.text();
            if (t.length() > MAX_LOG_CHARS) t = t.substring(t.length() - MAX_LOG_CHARS);
            logView.setText(t.isEmpty() ? getString(R.string.log_empty) : t);
        }
    }

    // ---- actions ---------------------------------------------------------------

    private void openInTelegram() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(prefs.link())));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.tg_not_found, Toast.LENGTH_LONG).show();
        }
        if (!ProxyService.isRunning()) {
            Toast.makeText(this, R.string.start_first, Toast.LENGTH_LONG).show();
        }
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("tg-ws-proxy", text));
    }

    private boolean isIgnoringBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void requestIgnoreBatteryOptimizations() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (RuntimeException ignore) {
                // nothing else to try
            }
        }
    }

    private static String lanIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignore) {
            // fall through
        }
        return null;
    }

    // ---- view helpers ----------------------------------------------------------

    private TextView sectionTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout.LayoutParams titleParams() {
        LinearLayout.LayoutParams p = matchWrap();
        p.topMargin = dp(20);
        p.bottomMargin = dp(8);
        return p;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
