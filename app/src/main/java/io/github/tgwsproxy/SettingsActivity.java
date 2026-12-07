package io.github.tgwsproxy;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import io.github.tgwsproxy.core.ProxyConfig;

public class SettingsActivity extends Activity {
    private Prefs prefs;

    private EditText portEdit;
    private Switch lanSwitch;
    private EditText secretEdit;
    private EditText dcEdit;
    private Switch cfSwitch;
    private EditText cfDomainsEdit;
    private Switch cfRefreshSwitch;
    private Switch tcpSwitch;
    private Switch verboseSwitch;
    private Switch autostartSwitch;
    private Switch wakelockSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.settings);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        prefs = new Prefs(this);
        buildUi();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // --- Connection
        root.addView(header(R.string.s_group_connection));
        root.addView(label(R.string.s_port));
        portEdit = edit(String.valueOf(prefs.port()), InputType.TYPE_CLASS_NUMBER);
        root.addView(portEdit, matchWrap());

        lanSwitch = toggle(R.string.s_lan, prefs.lan());
        root.addView(lanSwitch, matchWrap());
        root.addView(hint(R.string.s_lan_desc));

        root.addView(label(R.string.s_secret));
        secretEdit = edit(prefs.secret(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        root.addView(secretEdit, matchWrap());
        Button newSecret = new Button(this);
        newSecret.setText(R.string.s_secret_new);
        newSecret.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                secretEdit.setText(ProxyConfig.randomSecret());
            }
        });
        root.addView(newSecret, matchWrap());
        root.addView(hint(R.string.s_secret_desc));

        // --- Routing
        root.addView(header(R.string.s_group_routing));
        root.addView(label(R.string.s_dc));
        dcEdit = edit(prefs.dcIps(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        dcEdit.setMinLines(3);
        root.addView(dcEdit, matchWrap());
        root.addView(hint(R.string.s_dc_desc));
        Button dcReset = new Button(this);
        dcReset.setText(R.string.s_dc_reset);
        dcReset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dcEdit.setText(ProxyConfig.defaultDcText());
            }
        });
        root.addView(dcReset, matchWrap());

        // --- Fallback
        root.addView(header(R.string.s_group_fallback));
        cfSwitch = toggle(R.string.s_cf, prefs.cfFallback());
        root.addView(cfSwitch, matchWrap());
        root.addView(hint(R.string.s_cf_desc));
        root.addView(label(R.string.s_cf_domains));
        cfDomainsEdit = edit(prefs.cfDomains(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        cfDomainsEdit.setMinLines(2);
        root.addView(cfDomainsEdit, matchWrap());
        root.addView(hint(R.string.s_cf_domains_desc));
        cfRefreshSwitch = toggle(R.string.s_cf_refresh, prefs.cfRefresh());
        root.addView(cfRefreshSwitch, matchWrap());
        tcpSwitch = toggle(R.string.s_tcp, prefs.tcpFallback());
        root.addView(tcpSwitch, matchWrap());
        root.addView(hint(R.string.s_tcp_desc));

        // --- App
        root.addView(header(R.string.s_group_app));
        autostartSwitch = toggle(R.string.s_autostart, prefs.autostart());
        root.addView(autostartSwitch, matchWrap());
        wakelockSwitch = toggle(R.string.s_wakelock, prefs.wakelock());
        root.addView(wakelockSwitch, matchWrap());
        root.addView(hint(R.string.s_wakelock_desc));
        verboseSwitch = toggle(R.string.s_verbose, prefs.verbose());
        root.addView(verboseSwitch, matchWrap());

        Button save = new Button(this);
        save.setText(R.string.s_save);
        save.setTextSize(17);
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
            }
        });
        LinearLayout.LayoutParams sp = matchWrap();
        sp.topMargin = dp(24);
        root.addView(save, sp);

        setContentView(scroll);
    }

    private void save() {
        int port;
        try {
            port = Integer.parseInt(portEdit.getText().toString().trim());
        } catch (NumberFormatException e) {
            port = -1;
        }
        if (port < 1024 || port > 65535) {
            portEdit.setError(getString(R.string.err_port));
            portEdit.requestFocus();
            return;
        }

        String secret = secretEdit.getText().toString().trim().toLowerCase();
        if (!ProxyConfig.isValidSecret(secret)) {
            secretEdit.setError(getString(R.string.err_secret));
            secretEdit.requestFocus();
            return;
        }

        String dc = dcEdit.getText().toString().trim();
        try {
            ProxyConfig.parseDcIps(dc);
        } catch (IllegalArgumentException e) {
            dcEdit.setError(getString(R.string.err_dc, e.getMessage()));
            dcEdit.requestFocus();
            return;
        }

        prefs.edit()
                .putInt("port", port)
                .putBoolean("lan", lanSwitch.isChecked())
                .putString("secret", secret)
                .putString("dcIps", dc)
                .putBoolean("cfFallback", cfSwitch.isChecked())
                .putString("cfDomains", cfDomainsEdit.getText().toString().trim())
                .putBoolean("cfRefresh", cfRefreshSwitch.isChecked())
                .putBoolean("tcpFallback", tcpSwitch.isChecked())
                .putBoolean("verbose", verboseSwitch.isChecked())
                .putBoolean("autostart", autostartSwitch.isChecked())
                .putBoolean("wakelock", wakelockSwitch.isChecked())
                .apply();

        if (ProxyService.isRunning()) {
            ProxyService.restart(this);
            Toast.makeText(this, R.string.saved_restarted, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    // ---- view helpers ----------------------------------------------------------

    private TextView header(int res) {
        TextView t = new TextView(this);
        t.setText(res);
        t.setTextSize(15);
        t.setAllCaps(true);
        t.setTextColor(0xFF3F51B5);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams p = matchWrap();
        p.topMargin = dp(24);
        p.bottomMargin = dp(4);
        t.setLayoutParams(p);
        return t;
    }

    private TextView label(int res) {
        TextView t = new TextView(this);
        t.setText(res);
        t.setTextSize(15);
        LinearLayout.LayoutParams p = matchWrap();
        p.topMargin = dp(12);
        t.setLayoutParams(p);
        return t;
    }

    private TextView hint(int res) {
        TextView t = new TextView(this);
        t.setText(res);
        t.setTextSize(12);
        t.setTextColor(0xFF757575);
        t.setPadding(0, dp(2), 0, dp(4));
        return t;
    }

    private EditText edit(String value, int inputType) {
        EditText e = new EditText(this);
        e.setInputType(inputType);
        e.setText(value);
        return e;
    }

    private Switch toggle(int res, boolean checked) {
        Switch s = new Switch(this);
        s.setText(res);
        s.setChecked(checked);
        s.setPadding(0, dp(10), 0, dp(10));
        return s;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
