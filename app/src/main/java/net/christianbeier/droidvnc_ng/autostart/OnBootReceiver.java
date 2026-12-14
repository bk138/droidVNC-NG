/*
 * DroidVNC-NG broadcast receiver that listens for boot-completed events
 * and starts MainService in turn.
 *
 * Author: Christian Beier <info@christianbeier.net>
 *
 * Copyright (C) 2020, 2023 Kitchen Armor.
 *
 * You can redistribute and/or modify this program under the terms of the
 * GNU General Public License version 2 as published by the Free Software
 * Foundation.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place Suite 330, Boston, MA 02111-1307, USA.
 */

package net.christianbeier.droidvnc_ng.autostart;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import net.christianbeier.droidvnc_ng.Constants;
import net.christianbeier.droidvnc_ng.Defaults;
import net.christianbeier.droidvnc_ng.InputService;
import net.christianbeier.droidvnc_ng.MainService;
import net.christianbeier.droidvnc_ng.root.RootLauncher;


public class OnBootReceiver extends BroadcastReceiver {

    private static final String TAG = "OnBootReceiver";

    public void onReceive(Context context, Intent arg1) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(arg1.getAction())) {
            final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            Defaults defaults = new Defaults(context);
            if (prefs.getBoolean(Constants.PREFS_KEY_SETTINGS_START_ON_BOOT, defaults.getStartOnBoot())) {

                if (prefs.getBoolean(Constants.PREFS_KEY_SETTINGS_USE_ROOT, false)) {
                    // Root mode needs neither the accessibility service nor a screen capture
                    // consent, so the headless server is just started through su. goAsync()
                    // because aquiring the grant can take longer than a broadcast may.
                    Log.i(TAG, "onReceive: starting the headless root server");
                    final PendingResult pendingResult = goAsync();
                    final Context appContext = context.getApplicationContext();
                    new Thread(() -> {
                        try {
                            RootLauncher.start(appContext);
                        } finally {
                            pendingResult.finish();
                        }
                    }, "root-server-boot").start();
                    return;
                }

                // autostart needs InputService on Android 11 and newer, both for the activity starts from MainService
                // (could be reworked) but most importantly for fallback screen capture
                if (Build.VERSION.SDK_INT >= 30 && !InputService.isConnected()) {
                    Log.w(TAG, "onReceive: configured to start, but on Android 11+ and InputService not set up, bailing out");
                    return;
                }

                Intent intent = new Intent(context.getApplicationContext(), MainService.class);
                intent.setAction(MainService.ACTION_START);
                intent.putExtra(MainService.EXTRA_PORT, prefs.getInt(Constants.PREFS_KEY_SETTINGS_PORT, defaults.getPort()));
                intent.putExtra(MainService.EXTRA_PASSWORD, prefs.getString(Constants.PREFS_KEY_SETTINGS_PASSWORD, defaults.getPassword()));
                intent.putExtra(MainService.EXTRA_FILE_TRANSFER, prefs.getBoolean(Constants.PREFS_KEY_SETTINGS_FILE_TRANSFER, defaults.getFileTransfer()));
                intent.putExtra(MainService.EXTRA_VIEW_ONLY, prefs.getBoolean(Constants.PREFS_KEY_SETTINGS_VIEW_ONLY, defaults.getViewOnly()));
                intent.putExtra(MainService.EXTRA_SCALING, prefs.getFloat(Constants.PREFS_KEY_SETTINGS_SCALING, defaults.getScaling()));
                intent.putExtra(MainService.EXTRA_ACCESS_KEY, prefs.getString(Constants.PREFS_KEY_SETTINGS_ACCESS_KEY, defaults.getAccessKey()));
                MainService.addFallbackScreenCaptureIfNotAppOp(context.getApplicationContext(), intent);

                long delayMillis = 1000L * prefs.getInt(Constants.PREFS_KEY_SETTINGS_START_ON_BOOT_DELAY, defaults.getStartOnBootDelay());
                if (delayMillis > 0) {
                    Log.i(TAG, "onReceive: configured to start delayed by " + delayMillis / 1000 + "s");
                    AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
                    PendingIntent pendingIntent;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        pendingIntent = PendingIntent.getForegroundService(context.getApplicationContext(), 0, intent, PendingIntent.FLAG_IMMUTABLE);
                    } else {
                        pendingIntent = PendingIntent.getService(context.getApplicationContext(), 0, intent, PendingIntent.FLAG_IMMUTABLE);
                    }
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMillis, pendingIntent);
                } else {
                    Log.i(TAG, "onReceive: configured to start immediately");
                    ContextCompat.startForegroundService(context.getApplicationContext(), intent);
                }
            } else {
                Log.i(TAG, "onReceive: configured NOT to start");
            }
        }
    }

}
