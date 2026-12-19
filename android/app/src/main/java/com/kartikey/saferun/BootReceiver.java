package com.kartikey.saferun;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/** Restarts protection after a reboot or app update, if it was on before. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (!TrackerService.prefs(c).getBoolean("enabled", false)) return;
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        if (Build.VERSION.SDK_INT >= 29 &&
                c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        try {
            c.startForegroundService(new Intent(c, TrackerService.class).setAction(TrackerService.ACT_START));
        } catch (Exception ignored) { }
    }
}
