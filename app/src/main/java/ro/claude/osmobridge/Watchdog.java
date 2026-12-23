package ro.claude.osmobridge;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * Repornire automată: verifică des dacă serviciul rulează și îl repornește dacă MagicOS
 * (iAware, curățenia de memorie de la pornirea camerei) l-a oprit.
 *
 * După ce oprește o aplicație, MagicOS îi blochează câteva secunde și repornirea. Cu o singură
 * alarmă care o programează pe următoarea, lanțul se rupea dacă alarma cădea în acel interval.
 * De aceea programăm deodată COUNT alarme independente (la 2, 4, … 30 s) plus una care se repetă
 * la un minut: oricare reușește, le reprogramează pe toate.
 *
 * Lucrează doar cât gimbalul e conectat. Pornirea și oprirea aplicației vin din evenimentele de
 * conectare și deconectare (onGimbalConnected / onGimbalGone), nu din verificări.
 *
 * Alarme fără trezire (ELAPSED_REALTIME): cu ecranul stins nu sună, deci nu consumă baterie.
 */
public class Watchdog extends BroadcastReceiver {
    static final long INTERVAL_MS = 2_000;
    private static final int COUNT = 15;            // la 2 s: primele 30 s
    private static final int COUNT_LONG = 54;       // apoi la 5 s: până la 5 minute
    private static final long LONG_STEP_MS = 5_000;
    private static final int REPEAT_ID = 999;
    private static final long REPEAT_MS = 60_000;

    static final long OFF_AFTER_MS = 10_000;
    private static final int OFF_ID = 998;
    private static final String OFF = "ro.claude.osmobridge.OFF";

    /** Eveniment: gimbalul s-a conectat. Anulează oprirea și pune paznicul la treabă. */
    static void onGimbalConnected(Context c) {
        c.getSystemService(AlarmManager.class).cancel(off(c));
        schedule(c);
    }

    /** Eveniment: gimbalul s-a deconectat. Paznicul se oprește; rămâne un singur cronometru de 10 secunde. */
    static void onGimbalGone(Context c) {
        cancel(c);
        c.getSystemService(AlarmManager.class).setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + OFF_AFTER_MS, off(c));
    }

    private static PendingIntent off(Context c) {
        return PendingIntent.getBroadcast(c, OFF_ID, new Intent(c, Watchdog.class).setAction(OFF),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void cancel(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        for (int k = 0; k < COUNT + COUNT_LONG; k++) am.cancel(pi(c, k));
        am.cancel(pi(c, REPEAT_ID));
    }

    private static PendingIntent pi(Context c, int id) {
        return PendingIntent.getBroadcast(c, id, new Intent(c, Watchdog.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static void schedule(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        long now = SystemClock.elapsedRealtime();
        for (int k = 0; k < COUNT; k++) {
            long at = now + INTERVAL_MS * (k + 1);
            try {
                am.setExact(AlarmManager.ELAPSED_REALTIME, at, pi(c, k));
            } catch (SecurityException e) {
                am.set(AlarmManager.ELAPSED_REALTIME, at, pi(c, k));
            }
        }
        // MagicOS blochează repornirea cât memoria e sub pragul de urgență (cât filmează camera
        // poate ține minute). Acoperim până la 5 minute cu alarme exacte la 5 s.
        long base = now + INTERVAL_MS * COUNT;
        for (int k = 0; k < COUNT_LONG; k++) {
            long at = base + LONG_STEP_MS * (k + 1);
            try {
                am.setExact(AlarmManager.ELAPSED_REALTIME, at, pi(c, COUNT + k));
            } catch (SecurityException e) {
                am.set(AlarmManager.ELAPSED_REALTIME, at, pi(c, COUNT + k));
            }
        }
        // Plasă de siguranță: se repetă singură, chiar dacă nicio altă alarmă nu reușește.
        am.setRepeating(AlarmManager.ELAPSED_REALTIME, now + REPEAT_MS, REPEAT_MS, pi(c, REPEAT_ID));
    }

    static void stopService(Context c) {
        DebugLog.w("gimbalul nu mai e conectat: opresc serviciul");
        cancel(c);
        ServiceSwitch.disable(c);
    }

    private static long lastScheduleMs;

    @Override
    public void onReceive(Context c, Intent i) {
        DebugLog.init(c);
        long now = SystemClock.elapsedRealtime();
        boolean present = GimbalReceiver.gimbalPresent(c);
        if (OFF.equals(i.getAction())) {
            if (present) {                                  // s-a reconectat între timp
                schedule(c);
            } else if (OsmoService.isRecording()) {
                OsmoService.stopAfterRecording = true;      // îl oprește chiar sfârșitul filmării
            } else {
                stopService(c);
            }
            return;
        }
        if (!present) return;            // paznicul repornește doar cât gimbalul e conectat
        if (OsmoService.isRunning()) {
            // Totul merge: reîmprospătăm setul de alarme doar o dată la 30 s.
            if (now - lastScheduleMs > 30_000) {
                schedule(c);
                lastScheduleMs = now;
            }
            return;
        }
        schedule(c);
        lastScheduleMs = now;
        DebugLog.w("paznic: serviciul era oprit, il repornesc");
        PendingResult pr = goAsync();
        ServiceSwitch.ensureRunningAsync(c, pr::finish);
    }
}
