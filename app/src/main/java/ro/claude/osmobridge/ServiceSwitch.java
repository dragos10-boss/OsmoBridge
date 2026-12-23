package ro.claude.osmobridge;

import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;

/**
 * Activează serviciul de accesibilitate scriind direct în setările sistemului.
 * Are nevoie de WRITE_SECURE_SETTINGS, dată o singură dată de pe PC:
 * adb shell pm grant ro.claude.osmobridge android.permission.WRITE_SECURE_SETTINGS
 */
final class ServiceSwitch {
    private ServiceSwitch() {}

    static String me(Context c) {
        return new ComponentName(c, OsmoService.class).flattenToString();
    }

    /** Ca ensureRunning, dar pe un fir separat (are o pauză de o secundă). */
    static void ensureRunningAsync(Context c, Runnable done) {
        Context app = c.getApplicationContext();
        new Thread(() -> {
            ensureRunning(app);
            if (done != null) done.run();
        }, "osmo-switch").start();
    }

    /** Lista serviciilor de accesibilitate pornite, fără al nostru. */
    private static String others(Context c) {
        String me = me(c), list = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        StringBuilder others = new StringBuilder();
        if (list != null && !list.equals("null")) {
            for (String s : list.split(":")) {
                if (s.isEmpty() || s.equals(me)) continue;
                if (others.length() > 0) others.append(':');
                others.append(s);
            }
        }
        return others.toString();
    }

    /** Oprește serviciul (gimbalul nu mai e conectat). Celelalte servicii de accesibilitate rămân. */
    static void disable(Context c) {
        try {
            String without = others(c);
            Settings.Secure.putString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without);
            if (without.isEmpty())
                Settings.Secure.putInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        } catch (SecurityException e) {
            DebugLog.w("nu pot opri serviciul (lipseste WRITE_SECURE_SETTINGS): " + e);
        }
    }

    /** Dacă serviciul nu rulează, îl scoate și îl pune la loc în listă, ca Android să-l lege din nou. */
    private static long lastTryMs = -100_000;

    static void ensureRunning(Context c) {
        // Un singur pornitor odată: dacă două alarme cad aproape, a doua ar opri ce tocmai a pornit prima.
        synchronized (ServiceSwitch.class) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (!OsmoService.isRunning() && now - lastTryMs < 2_500) return;
            lastTryMs = now;
        }
        if (OsmoService.isRunning()) {
            DebugLog.w("serviciul ruleaza deja");
            return;
        }
        try {
            String me = me(c);
            String without = others(c);
            String with = without.isEmpty() ? me : without + ":" + me;
            Settings.Secure.putString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without);
            // Fără pauză, Android vede doar starea finală (neschimbată) și nu leagă serviciul din nou.
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
            }
            Settings.Secure.putString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, with);
            Settings.Secure.putInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            DebugLog.w("serviciu reactivat");
        } catch (SecurityException e) {
            DebugLog.w("nu pot reactiva serviciul (lipseste WRITE_SECURE_SETTINGS): " + e);
        }
    }
}
