package com.kartikey.saferun;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs in the background (foreground service with a small ongoing notification).
 * - Tracks GPS location and shares it to the tracker link.
 * - Counts steps; fast walking (>= 125 steps/min) or running, or GPS speed >= 6.5 km/h,
 *   for 8 seconds raises a "fast movement" alert, sent to the tracker at once.
 * - If "I'm safe" is not tapped within 60 seconds, it sends an EMERGENCY alert.
 */
public class TrackerService extends Service implements SensorEventListener, LocationListener {

    static final String ACT_START = "com.kartikey.saferun.START";
    static final String ACT_STOP = "com.kartikey.saferun.STOP";
    static final String ACT_SAFE = "com.kartikey.saferun.SAFE";

    static final String CH_RUN = "saferun_running";
    static final String CH_ALERT = "saferun_alert";
    static final int NOTIF_RUN = 1;
    static final int NOTIF_ALERT = 2;

    // Detection tuning (fast walking and running)
    static final int FAST_CADENCE = 125;          // steps per minute
    static final float FAST_GPS_SPEED = 1.8f;      // m/s  (about 6.5 km/h)
    static final long FAST_HOLD_MS = 8000;         // must last this long
    static final long RESPONSE_MS = 60000;         // time to tap "I'm safe"
    static final long COOLDOWN_MS = 120000;        // quiet time after "I'm safe"

    // Shared with the screen
    static volatile boolean running = false;
    static volatile Location lastLoc;
    static volatile String state = "ok";
    static volatile int cadence = 0;
    static volatile String lastSentInfo = "Nothing sent yet";
    static volatile boolean usingStepSensor = false;

    private final ArrayDeque<Long> steps = new ArrayDeque<>();
    private long fastSince = 0, lastFastSeen = 0, cooldownUntil = 0, alertStart = 0;
    private long locElapsed = 0;
    private float accSmooth = 9.81f;
    private boolean accAbove = false;
    private long lastPeak = 0;

    private Location lastSentLoc;
    private long lastSentAt = 0;
    private volatile boolean sending = false;

    private Handler handler;
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private PowerManager.WakeLock wakeLock;
    private SensorManager sensors;
    private LocationManager locations;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            evaluate();
            handler.postDelayed(this, 1000);
        }
    };

    // ---------- helpers shared with MainActivity ----------

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("saferun", MODE_PRIVATE);
    }

    static String trackerId(Context c) {
        SharedPreferences p = prefs(c);
        String id = p.getString("id", null);
        if (id == null) {
            String abc = "abcdefghijkmnpqrstuvwxyz23456789";
            SecureRandom r = new SecureRandom();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 12; i++) b.append(abc.charAt(r.nextInt(abc.length())));
            id = b.toString();
            p.edit().putString("id", id).apply();
        }
        return id;
    }

    static String trackerLink(Context c) {
        return "https://kartikeylabs67-design.github.io/saferun/track.html#" + trackerId(c);
    }

    // ---------- lifecycle ----------

    @Override public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        makeChannels();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if (ACT_STOP.equals(a)) {
            prefs(this).edit().putBoolean("enabled", false).apply();
            publish("stop", 2);
            handler.postDelayed(this::stopSelf, 1500);
            return START_NOT_STICKY;
        }
        if (ACT_SAFE.equals(a)) {
            markSafe();
            if (running) return START_STICKY;
        }
        if (!running) startTracking();
        return START_STICKY;
    }

    private void startTracking() {
        Notification n = runningNotification("Protecting you – live location is shared");
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_RUN, n);
            }
        } catch (Exception e) {
            stopSelf();
            return;
        }
        running = true;
        state = "ok";
        prefs(this).edit().putBoolean("enabled", true).apply();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SafeRun:tracker");
        wakeLock.acquire();

        locations = (LocationManager) getSystemService(LOCATION_SERVICE);
        try {
            if (locations.isProviderEnabled(LocationManager.GPS_PROVIDER))
                locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3000, 0, this, Looper.getMainLooper());
        } catch (SecurityException | IllegalArgumentException ignored) { }
        try {
            if (locations.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10000, 0, this, Looper.getMainLooper());
        } catch (SecurityException | IllegalArgumentException ignored) { }

        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        Sensor stepSensor = sensors.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR);
        boolean stepAllowed = Build.VERSION.SDK_INT < 29 ||
                checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
        usingStepSensor = stepSensor != null && stepAllowed &&
                sensors.registerListener(this, stepSensor, SensorManager.SENSOR_DELAY_FASTEST);
        if (!usingStepSensor) {
            Sensor acc = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) sensors.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
        }

        handler.post(tick);
        publish("start", 2);
    }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        try { if (sensors != null) sensors.unregisterListener(this); } catch (Exception ignored) { }
        try { if (locations != null) locations.removeUpdates(this); } catch (Exception ignored) { }
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.cancel(NOTIF_ALERT);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------- sensors ----------

    @Override public void onSensorChanged(SensorEvent e) {
        long now = SystemClock.elapsedRealtime();
        if (e.sensor.getType() == Sensor.TYPE_STEP_DETECTOR) {
            long t = e.timestamp / 1_000_000L; // ns since boot -> ms
            if (t <= 0 || t > now + 1000) t = now;
            addStep(t);
        } else if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            float x = e.values[0], y = e.values[1], z = e.values[2];
            float m = (float) Math.sqrt(x * x + y * y + z * z);
            accSmooth = accSmooth * 0.75f + m * 0.25f;
            if (!accAbove && accSmooth > 11.3f && now - lastPeak > 270) {
                accAbove = true;
                lastPeak = now;
                addStep(now);
            } else if (accAbove && accSmooth < 10.2f) {
                accAbove = false;
            }
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private void addStep(long t) {
        synchronized (steps) { steps.addLast(t); }
    }

    // ---------- location ----------

    @Override public void onLocationChanged(Location loc) {
        Location cur = lastLoc;
        long now = SystemClock.elapsedRealtime();
        // Keep a fresh, sharper GPS fix rather than a rough network one
        if (cur != null && LocationManager.NETWORK_PROVIDER.equals(loc.getProvider())
                && LocationManager.GPS_PROVIDER.equals(cur.getProvider())
                && now - locElapsed < 20000 && cur.getAccuracy() <= loc.getAccuracy()) {
            return;
        }
        lastLoc = loc;
        locElapsed = now;
        if (lastSentLoc == null) publish(state.equals("ok") ? "ok" : state, 1);
    }

    @Override public void onStatusChanged(String p, int s, Bundle b) { }
    @Override public void onProviderEnabled(String p) { }
    @Override public void onProviderDisabled(String p) { }

    // ---------- detection ----------

    private void evaluate() {
        long now = SystemClock.elapsedRealtime();
        int count;
        synchronized (steps) {
            while (!steps.isEmpty() && steps.peekFirst() < now - 10000) steps.pollFirst();
            count = steps.size();
        }
        cadence = count * 6; // steps in last 10 s -> per minute

        Location l = lastLoc;
        boolean gpsFast = l != null && l.hasSpeed() && l.getSpeed() >= FAST_GPS_SPEED
                && now - locElapsed < 10000 && l.getAccuracy() <= 40;
        boolean fast = cadence >= FAST_CADENCE || gpsFast;

        if (fast) {
            lastFastSeen = now;
            if (fastSince == 0) fastSince = now;
        } else if (now - lastFastSeen > 4000) {
            fastSince = 0;
        }

        if ("ok".equals(state) && fastSince > 0 && now - fastSince >= FAST_HOLD_MS && now > cooldownUntil) {
            triggerFast(gpsFast);
        } else if ("fast".equals(state) && now - alertStart >= RESPONSE_MS) {
            state = "alert";
            publish("alert", 5);
            showAlert("EMERGENCY alert sent", "No response after fast movement. Your tracker shows an emergency. Tap I'm safe if you are OK.");
        }

        maybeSendLocation();
    }

    private void triggerFast(boolean byGps) {
        state = "fast";
        alertStart = SystemClock.elapsedRealtime();
        fastSince = 0;
        publish("fast", 4);
        showAlert("Moving fast – are you OK?",
                "Fast " + (byGps ? "movement" : "walking/running") + " detected and sent to your tracker. Tap I'm safe within 60 seconds.");
    }

    private void markSafe() {
        boolean wasAlert = !"ok".equals(state);
        state = "ok";
        cooldownUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS;
        fastSince = 0;
        getSystemService(NotificationManager.class).cancel(NOTIF_ALERT);
        if (wasAlert) publish("safe", 3);
    }

    private void maybeSendLocation() {
        Location l = lastLoc;
        if (l == null || sending) return;
        long age = System.currentTimeMillis() - lastSentAt;
        float moved = lastSentLoc == null ? Float.MAX_VALUE : l.distanceTo(lastSentLoc);
        boolean due;
        if (!"ok".equals(state)) due = age >= 60000;                    // during an alert: every minute
        else due = (moved > 50 && age >= 120000) || age >= 900000;       // normal: on the move every 2 min, else every 15 min
        if (due) publish("ok".equals(state) ? "ok" : state, 1);
    }

    // ---------- sending to the tracker (ntfy.sh relay) ----------

    private void publish(String s, int priority) {
        final Location l = lastLoc;
        final String topic = "saferun-" + trackerId(this);
        final boolean important = priority >= 3;
        if (!important) sending = true;
        net.execute(() -> {
            int tries = important ? 4 : 1;
            for (int i = 0; i < tries; i++) {
                try {
                    JSONObject d = new JSONObject();
                    d.put("s", s);
                    if (l != null) {
                        d.put("lat", Math.round(l.getLatitude() * 1e6) / 1e6);
                        d.put("lng", Math.round(l.getLongitude() * 1e6) / 1e6);
                        d.put("acc", Math.round(l.getAccuracy()));
                        if (l.hasSpeed()) d.put("spd", Math.round(l.getSpeed() * 36) / 10.0);
                    }
                    d.put("cad", cadence);
                    d.put("t", System.currentTimeMillis());
                    d.put("app", 1);

                    String text;
                    switch (s) {
                        case "fast": text = "Phone 1 is moving fast (" + cadence + " steps/min)"; break;
                        case "alert": text = "EMERGENCY – fast movement and no response"; break;
                        case "safe": text = "Marked safe"; break;
                        case "start": text = "Protection started"; break;
                        case "stop": text = "Protection stopped"; break;
                        default: text = "Location update";
                    }
                    String msg = text;
                    if (l != null) msg += "\nhttps://maps.google.com/?q=" + d.get("lat") + "," + d.get("lng");
                    msg += "\n#" + d.toString();

                    JSONObject body = new JSONObject();
                    body.put("topic", topic);
                    body.put("title", "SafeRun");
                    body.put("message", msg);
                    body.put("priority", priority);
                    JSONArray tags = new JSONArray();
                    tags.put(s.equals("alert") ? "rotating_light" : s.equals("fast") ? "warning"
                            : s.equals("safe") ? "white_check_mark" : "round_pushpin");
                    body.put("tags", tags);

                    HttpURLConnection c = (HttpURLConnection) new URL("https://ntfy.sh/").openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(15000);
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream o = c.getOutputStream()) {
                        o.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int code = c.getResponseCode();
                    c.disconnect();
                    String time = DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault()).format(new Date());
                    if (code >= 200 && code < 300) {
                        lastSentAt = System.currentTimeMillis();
                        if (l != null) lastSentLoc = l;
                        lastSentInfo = "Sent " + time + " (" + text.toLowerCase(Locale.ROOT) + ")";
                        break;
                    } else {
                        lastSentInfo = "Send failed at " + time + " (error " + code + ")";
                        if (code == 429) { lastSentAt = System.currentTimeMillis(); break; }
                    }
                } catch (Exception e) {
                    lastSentInfo = "Send failed – no internet? Will retry";
                }
                try { Thread.sleep(10000); } catch (InterruptedException ignored) { }
            }
            if (!important) sending = false;
        });
    }

    // ---------- notifications ----------

    private void makeChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel run = new NotificationChannel(CH_RUN, "SafeRun running", NotificationManager.IMPORTANCE_LOW);
        run.setDescription("Shows that SafeRun is protecting you in the background");
        nm.createNotificationChannel(run);
        NotificationChannel alert = new NotificationChannel(CH_ALERT, "SafeRun alerts", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("Fast movement and emergency alerts");
        alert.enableVibration(true);
        alert.setVibrationPattern(new long[]{0, 600, 200, 600, 200, 600});
        nm.createNotificationChannel(alert);
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent serviceAction(String action, int code) {
        Intent i = new Intent(this, TrackerService.class).setAction(action);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification runningNotification(String text) {
        return new Notification.Builder(this, CH_RUN)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("SafeRun is active")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openApp())
                .addAction(new Notification.Action.Builder(null, "Stop", serviceAction(ACT_STOP, 10)).build())
                .build();
    }

    private void showAlert(String title, String text) {
        Notification n = new Notification.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(openApp())
                .setAutoCancel(false)
                .addAction(new Notification.Action.Builder(null, "I'm safe", serviceAction(ACT_SAFE, 11)).build())
                .build();
        getSystemService(NotificationManager.class).notify(NOTIF_ALERT, n);
    }
}
