package com.kartikey.saferun.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Stays connected in the background to Phone 1's tracker feed and raises loud
 * notifications when Phone 1 moves fast or sends an emergency.
 */
public class WatchService extends Service {

    static final String ACT_STOP = "com.kartikey.saferun.watch.STOP";
    static final String CH_RUN = "watch_running";
    static final String CH_ALERT = "watch_alert";
    static final String CH_INFO = "watch_info";
    static final int NOTIF_RUN = 1;

    static volatile boolean running = false;
    static volatile String status = "Not connected";
    static volatile String lastEvent = "No alerts yet";

    private Thread worker;
    private volatile boolean stop = false;
    private PowerManager.WakeLock wakeLock;
    private HttpURLConnection conn;
    private int alertId = 100;

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("watch", MODE_PRIVATE);
    }

    static String id(Context c) { return prefs(c).getString("id", null); }

    static String extractId(String s) {
        if (s == null) return null;
        s = s.trim();
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(h + 1);
        if (s.startsWith("saferun-")) s = s.substring(8);
        s = s.replaceAll("[^A-Za-z0-9]", "");
        return s.length() >= 8 ? s : null;
    }

    @Override public void onCreate() {
        super.onCreate();
        makeChannels();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACT_STOP.equals(intent.getAction())) {
            prefs(this).edit().putBoolean("enabled", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!running) startWatching();
        return START_STICKY;
    }

    private void startWatching() {
        Notification n = runningNotification("Watching for alerts from Phone 1");
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_RUN, n);
            }
        } catch (Exception e) {
            stopSelf();
            return;
        }
        String id = id(this);
        if (id == null) { stopSelf(); return; }
        running = true;
        stop = false;
        prefs(this).edit().putBoolean("enabled", true).apply();
        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SafeRunWatch:feed");
        wakeLock.acquire();
        worker = new Thread(() -> loop(id), "watch-feed");
        worker.start();
    }

    @Override public void onDestroy() {
        running = false;
        stop = true;
        status = "Not connected";
        try { if (conn != null) conn.disconnect(); } catch (Exception ignored) { }
        if (worker != null) worker.interrupt();
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    // Long-lived stream of Phone 1's updates (ntfy.sh JSON stream)
    private void loop(String id) {
        int wait = 3000;
        while (!stop) {
            try {
                String since = prefs(this).getString("lastId", null);
                String q = since != null ? since : "5m";
                URL u = new URL("https://ntfy.sh/saferun-" + id + "/json?since=" + q);
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(120000); // server sends a keepalive every ~45 s
                int code = conn.getResponseCode();
                if (code != 200) throw new Exception("HTTP " + code);
                status = "Connected – watching Phone 1";
                updateRunning("Connected – watching Phone 1");
                wait = 3000;
                BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (!stop && (line = r.readLine()) != null) {
                    handle(line);
                }
            } catch (Exception e) {
                if (stop) break;
                status = "Reconnecting… (" + e.getMessage() + ")";
                updateRunning("Reconnecting to Phone 1's feed…");
            } finally {
                try { if (conn != null) conn.disconnect(); } catch (Exception ignored) { }
            }
            try { Thread.sleep(wait); } catch (InterruptedException ie) { if (stop) break; }
            wait = Math.min(wait * 2, 60000);
        }
    }

    private void handle(String line) {
        try {
            JSONObject m = new JSONObject(line);
            if (!"message".equals(m.optString("event"))) return;
            prefs(this).edit().putString("lastId", m.optString("id")).apply();
            String msg = m.optString("message", "");
            JSONObject d = null;
            for (String part : msg.split("\n")) {
                if (part.startsWith("#{")) d = new JSONObject(part.substring(1));
            }
            if (d == null) return;
            String s = d.optString("s");
            boolean test = d.optInt("test", 0) == 1;
            String where = d.has("lat") ? "https://maps.google.com/?q=" + d.optDouble("lat") + "," + d.optDouble("lng") : null;
            String time = DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault()).format(new Date(d.optLong("t", System.currentTimeMillis())));
            prefs(this).edit().putString("lastSeen", time).apply();
            String pre = test ? "TEST – " : "";
            switch (s) {
                case "fast":
                    lastEvent = pre + "Moving fast at " + time;
                    alert(pre + "Phone 1 is moving fast!", "Fast walking or running detected at " + time
                            + (d.has("cad") ? " (" + d.optInt("cad") + " steps/min)" : "") + ". Tap to see where.", where, false);
                    break;
                case "alert":
                    lastEvent = pre + "EMERGENCY at " + time;
                    alert(pre + "EMERGENCY – Phone 1", "Fast movement and no \"I'm safe\" response since " + time + ". Call them now. Tap to see the location.", where, true);
                    break;
                case "safe":
                    lastEvent = pre + "Marked safe at " + time;
                    info(pre + "Phone 1 is safe", "They tapped \"I'm safe\" at " + time + ".");
                    break;
                case "stop":
                    lastEvent = "Phone 1 stopped protection at " + time;
                    info("Phone 1 stopped protection", "SafeRun was turned off on Phone 1 at " + time + ".");
                    break;
                default:
                    break;
            }
        } catch (Exception ignored) { }
    }

    // ---------- notifications ----------

    private void makeChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel run = new NotificationChannel(CH_RUN, "Watching", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(run);
        NotificationChannel al = new NotificationChannel(CH_ALERT, "Fast movement and emergency alerts", NotificationManager.IMPORTANCE_HIGH);
        al.enableVibration(true);
        al.setVibrationPattern(new long[]{0, 800, 300, 800, 300, 800});
        Uri alarm = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (alarm == null) alarm = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        al.setSound(alarm, new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        al.setBypassDnd(true);
        nm.createNotificationChannel(al);
        NotificationChannel info = new NotificationChannel(CH_INFO, "Status updates", NotificationManager.IMPORTANCE_DEFAULT);
        nm.createNotificationChannel(info);
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification runningNotification(String text) {
        Intent stopI = new Intent(this, WatchService.class).setAction(ACT_STOP);
        PendingIntent stopP = PendingIntent.getService(this, 5, stopI, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH_RUN)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("SafeRun Watch")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openApp())
                .addAction(new Notification.Action.Builder(null, "Stop watching", stopP).build())
                .build();
    }

    private void updateRunning(String text) {
        if (!running) return;
        getSystemService(NotificationManager.class).notify(NOTIF_RUN, runningNotification(text));
    }

    private void alert(String title, String text, String mapUrl, boolean emergency) {
        PendingIntent tap = openApp();
        Notification.Builder b = new Notification.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_ALARM)
                .setColor(emergency ? 0xFFFF2D2D : 0xFFFFB347)
                .setAutoCancel(true)
                .setContentIntent(tap);
        if (mapUrl != null) {
            Intent m = new Intent(Intent.ACTION_VIEW, Uri.parse(mapUrl));
            PendingIntent mp = PendingIntent.getActivity(this, alertId + 1000, m, PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder(null, "Open map", mp).build());
        }
        getSystemService(NotificationManager.class).notify(alertId++, b.build());
    }

    private void info(String title, String text) {
        Notification n = new Notification.Builder(this, CH_INFO)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build();
        getSystemService(NotificationManager.class).notify(alertId++, n);
    }
}
