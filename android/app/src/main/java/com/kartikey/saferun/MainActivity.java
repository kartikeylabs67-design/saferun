package com.kartikey.saferun;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {

    static final int BG = Color.parseColor("#0F1A17");
    static final int CARD = Color.parseColor("#17251F");
    static final int INK = Color.parseColor("#EEF5F1");
    static final int MUTE = Color.parseColor("#9BB3A8");
    static final int OK = Color.parseColor("#7BE0A8");
    static final int WARN = Color.parseColor("#FFB347");
    static final int RED = Color.parseColor("#FF4B4B");

    private TextView status, motion, place, sent;
    private Button startBtn;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() { update(); handler.postDelayed(this, 1000); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(18);
        root.setPadding(p, dp(28), p, dp(40));
        scroll.addView(root);

        TextView title = text("SafeRun", 32, INK, true);
        root.addView(title);
        root.addView(text("Live location and fast-movement alerts, running in the background.", 15, MUTE, false));

        LinearLayout c1 = card(root);
        status = text("Off", 22, INK, true);
        c1.addView(status);
        motion = text("", 15, MUTE, false);
        c1.addView(motion);
        startBtn = button("Start protection", OK, Color.parseColor("#06130D"));
        startBtn.setOnClickListener(v -> toggle());
        c1.addView(startBtn);

        LinearLayout c2 = card(root);
        c2.addView(text("Live location", 17, INK, true));
        place = text("Waiting for GPS…", 16, INK, false);
        c2.addView(place);
        Button maps = button("Open in Google Maps", Color.TRANSPARENT, INK);
        maps.setOnClickListener(v -> {
            Location l = TrackerService.lastLoc;
            if (l == null) { toast("No location yet"); return; }
            open("https://maps.google.com/?q=" + l.getLatitude() + "," + l.getLongitude());
        });
        c2.addView(maps);

        LinearLayout c3 = card(root);
        c3.addView(text("Tracker link", 17, INK, true));
        c3.addView(text("Open this link on another phone or computer to see this phone's live location and get fast-movement alerts. Anyone with the link can see your location.", 14, MUTE, false));
        TextView link = text(TrackerService.trackerLink(this), 14, OK, false);
        link.setTextIsSelectable(true);
        c3.addView(link);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button copy = button("Copy", Color.TRANSPARENT, INK);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            cm.setPrimaryClip(ClipData.newPlainText("SafeRun tracker", TrackerService.trackerLink(this)));
            toast("Link copied");
        });
        Button share = button("Share", Color.TRANSPARENT, INK);
        share.setOnClickListener(v -> {
            Intent s = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "My SafeRun live location: " + TrackerService.trackerLink(this));
            startActivity(Intent.createChooser(s, "Share tracker link"));
        });
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(share, new LinearLayout.LayoutParams(0, -2, 1));
        c3.addView(row);
        sent = text("", 13, MUTE, false);
        c3.addView(sent);

        LinearLayout c4 = card(root);
        c4.addView(text("Keep it running", 17, INK, true));
        c4.addView(text("Allow SafeRun to run without battery limits, otherwise the phone may stop it when the screen is off.", 14, MUTE, false));
        Button batt = button("Allow background running", Color.TRANSPARENT, INK);
        batt.setOnClickListener(v -> askBattery(true));
        c4.addView(batt);
        Button call = button("Call 112", RED, Color.WHITE);
        call.setOnClickListener(v -> startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:112"))));
        c4.addView(call);

        setContentView(scroll);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(refresh);
    }

    @Override protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    // ---------- start / stop ----------

    private void toggle() {
        if (TrackerService.running) {
            startService(new Intent(this, TrackerService.class).setAction(TrackerService.ACT_STOP));
            handler.postDelayed(this::update, 300);
            return;
        }
        ArrayList<String> need = new ArrayList<>();
        need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 29) need.add(Manifest.permission.ACTIVITY_RECOGNITION);
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS);
        ArrayList<String> missing = new ArrayList<>();
        for (String s : need) if (checkSelfPermission(s) != PackageManager.PERMISSION_GRANTED) missing.add(s);
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), 1);
        } else {
            startProtection();
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 1) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                toast("SafeRun needs precise location to work");
                return;
            }
            startProtection();
        }
    }

    private void startProtection() {
        Intent i = new Intent(this, TrackerService.class).setAction(TrackerService.ACT_START);
        startForegroundService(i);
        askBattery(false);
        // "Allow all the time" lets SafeRun restart by itself after the phone reboots
        if (Build.VERSION.SDK_INT >= 29 &&
                checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
                && !TrackerService.prefs(this).getBoolean("askedBg", false)) {
            TrackerService.prefs(this).edit().putBoolean("askedBg", true).apply();
            toast("Choose \"Allow all the time\" so SafeRun restarts after a reboot");
            handler.postDelayed(() -> requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 2), 1500);
        }
        handler.postDelayed(this::update, 300);
    }

    private void askBattery(boolean always) {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            if (always) toast("Already allowed");
            return;
        }
        if (!always && TrackerService.prefs(this).getBoolean("askedBatt", false)) return;
        TrackerService.prefs(this).edit().putBoolean("askedBatt", true).apply();
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) { }
        }
    }

    // ---------- screen ----------

    private void update() {
        boolean on = TrackerService.running;
        String st = TrackerService.state;
        if (!on) {
            status.setText("Off");
            status.setTextColor(MUTE);
            startBtn.setText("Start protection");
            motion.setText("Tap Start. SafeRun keeps working with the screen locked.");
        } else {
            startBtn.setText("Stop protection");
            if ("alert".equals(st)) { status.setText("EMERGENCY sent"); status.setTextColor(RED); }
            else if ("fast".equals(st)) { status.setText("Moving fast – alert sent"); status.setTextColor(WARN); }
            else { status.setText("Protecting you"); status.setTextColor(OK); }
            int cad = TrackerService.cadence;
            String m = cad >= TrackerService.FAST_CADENCE ? "Fast walking / running" : cad >= 60 ? "Walking" : "Still";
            motion.setText("Motion: " + m + " (" + cad + " steps/min)" + (TrackerService.usingStepSensor ? "" : " · basic sensor"));
        }
        Location l = TrackerService.lastLoc;
        if (l != null) {
            String q = l.getAccuracy() <= 10 ? "Excellent" : l.getAccuracy() <= 30 ? "Good" : l.getAccuracy() <= 100 ? "Fair" : "Poor";
            place.setText(String.format(Locale.US, "%.6f, %.6f\nAccuracy ±%d m (%s)%s", l.getLatitude(), l.getLongitude(),
                    Math.round(l.getAccuracy()), q, l.hasSpeed() ? String.format(Locale.US, " · %.1f km/h", l.getSpeed() * 3.6) : ""));
        } else {
            place.setText(on ? "Waiting for GPS… go near a window or outdoors" : "Location appears after you tap Start");
        }
        sent.setText(TrackerService.lastSentInfo);
    }

    // ---------- small UI helpers ----------

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        return t;
    }

    private LinearLayout card(LinearLayout root) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), Color.parseColor("#26382F"));
        c.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        root.addView(c, lp);
        return c;
    }

    private Button button(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(fg);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(12));
        if (bg == Color.TRANSPARENT) g.setStroke(dp(1), Color.parseColor("#26382F"));
        b.setBackground(g);
        b.setMinHeight(dp(50));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private void open(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception e) { toast("No app to open the link"); }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
