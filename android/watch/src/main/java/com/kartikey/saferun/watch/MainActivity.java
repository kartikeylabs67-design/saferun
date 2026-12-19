package com.kartikey.saferun.watch;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    static final int BG = Color.parseColor("#0F1A17");
    static final int CARD = Color.parseColor("#17251F");
    static final int INK = Color.parseColor("#EEF5F1");
    static final int MUTE = Color.parseColor("#9BB3A8");
    static final int OK = Color.parseColor("#7BE0A8");

    private TextView statusTxt;
    private WebView web;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (statusTxt != null) {
                String seen = WatchService.prefs(MainActivity.this).getString("lastSeen", null);
                statusTxt.setText((WatchService.running ? WatchService.status : "Alerts are off – tap Start alerts")
                        + "\nLast alert: " + WatchService.lastEvent
                        + (seen != null ? "\nLast message from Phone 1: " + seen : ""));
            }
            handler.postDelayed(this, 2000);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        if (WatchService.id(this) == null) showSetup(); else showWatch();
    }

    @Override protected void onResume() { super.onResume(); handler.post(refresh); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(refresh); }

    // ---------- first run: paste Phone 1's tracker link ----------

    private void showSetup() {
        statusTxt = null;
        LinearLayout root = column();
        root.setPadding(dp(18), dp(36), dp(18), dp(24));
        root.addView(text("SafeRun Watch", 30, INK, true));
        root.addView(text("Paste the tracker link from the SafeRun app on Phone 1 (tap Copy or Share there).", 15, MUTE, false));
        EditText in = new EditText(this);
        in.setHint("https://…/saferun/track.html#…");
        in.setHintTextColor(MUTE);
        in.setTextColor(INK);
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        in.setSingleLine(true);
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        try {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence t = clip.getItemAt(0).getText();
                if (t != null && t.toString().contains("track.html#")) in.setText(t.toString());
            }
        } catch (Exception ignored) { }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(16);
        root.addView(in, lp);
        Button save = button("Start watching", OK, Color.parseColor("#06130D"));
        save.setOnClickListener(v -> {
            String id = WatchService.extractId(in.getText().toString());
            if (id == null) { toast("That doesn't look like a SafeRun tracker link"); return; }
            WatchService.prefs(this).edit().putString("id", id).remove("lastId").apply();
            showWatch();
            startAlerts();
        });
        root.addView(save);
        setContentView(root);
    }

    // ---------- main screen: live map + alert status ----------

    private void showWatch() {
        LinearLayout root = column();
        root.setPadding(dp(14), dp(18), dp(14), dp(8));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(14));
        top.setBackground(g);
        statusTxt = text("", 14, INK, false);
        top.addView(statusTxt);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button start = button(WatchService.running ? "Alerts on" : "Start alerts", OK, Color.parseColor("#06130D"));
        start.setOnClickListener(v -> { startAlerts(); start.setText("Alerts on"); });
        Button batt = button("Battery", Color.TRANSPARENT, INK);
        batt.setOnClickListener(v -> askBattery(true));
        Button change = button("Change", Color.TRANSPARENT, INK);
        change.setOnClickListener(v -> {
            stopService(new Intent(this, WatchService.class));
            WatchService.prefs(this).edit().remove("id").remove("lastId").putBoolean("enabled", false).apply();
            showSetup();
        });
        LinearLayout.LayoutParams w1 = new LinearLayout.LayoutParams(0, -2, 1.4f);
        LinearLayout.LayoutParams w2 = new LinearLayout.LayoutParams(0, -2, 1f);
        w2.leftMargin = dp(8);
        LinearLayout.LayoutParams w3 = new LinearLayout.LayoutParams(0, -2, 1f);
        w3.leftMargin = dp(8);
        row.addView(start, w1);
        row.addView(batt, w2);
        row.addView(change, w3);
        top.addView(row);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setBackgroundColor(BG);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                if (url.contains("github.io/saferun/")) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
                return true;
            }
        });
        web.loadUrl("https://kartikeylabs67-design.github.io/saferun/track.html#" + WatchService.id(this));
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(-1, 0, 1);
        wl.topMargin = dp(10);
        root.addView(web, wl);
        setContentView(root);
        handler.post(refresh);
        if (WatchService.prefs(this).getBoolean("enabled", false) && !WatchService.running) startAlerts();
    }

    private void startAlerts() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            return;
        }
        startForegroundService(new Intent(this, WatchService.class));
        askBattery(false);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        if (code == 1) {
            if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                toast("Allow notifications, or you won't hear alerts");
                return;
            }
            startForegroundService(new Intent(this, WatchService.class));
            askBattery(false);
        }
    }

    private void askBattery(boolean always) {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            if (always) toast("Background running is already allowed");
            return;
        }
        if (!always && WatchService.prefs(this).getBoolean("askedBatt", false)) return;
        WatchService.prefs(this).edit().putBoolean("askedBatt", true).apply();
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) { }
        }
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    // ---------- helpers ----------

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundColor(BG);
        return l;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        return t;
    }

    private Button button(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(fg);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(12));
        if (bg == Color.TRANSPARENT) g.setStroke(dp(1), Color.parseColor("#26382F"));
        b.setBackground(g);
        b.setMinHeight(dp(48));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
