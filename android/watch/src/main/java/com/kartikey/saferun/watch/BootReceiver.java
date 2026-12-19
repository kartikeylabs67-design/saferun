package com.kartikey.saferun.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Turns alerts back on after a reboot or app update, if they were on before. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (!WatchService.prefs(c).getBoolean("enabled", false) || WatchService.id(c) == null) return;
        try {
            c.startForegroundService(new Intent(c, WatchService.class));
        } catch (Exception ignored) { }
    }
}
