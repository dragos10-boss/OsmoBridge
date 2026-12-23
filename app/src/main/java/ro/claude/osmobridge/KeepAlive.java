package ro.claude.osmobridge;

import android.content.Context;

import java.lang.reflect.Method;

/**
 * Cere la MagicOS (PowerKit, din framework-magic.jar) ca aplicația să nu fie oprită.
 * E mecanismul prin care aplicațiile protejate supraviețuiesc curățeniei de memorie (iAware)
 * de la pornirea camerei. Apelat prin reflecție: clasa există doar pe telefoanele Honor.
 *
 * Valorile resurselor sunt citite din PowerKit: CPU=1, WAKELOCK=2, BT_SCN=8, AUTOSTART=64,
 * HIGH_CURRENT=128, ALL=65535.
 */
final class KeepAlive {
    private static final int RES_TYPE_ALL = 65535;
    /** Cât ține o cerere; o reînnoim mult mai des (la fiecare tic al paznicului). */
    private static final long TIMEOUT_MS = 30 * 60 * 1000L;
    private static long lastApplyMs;

    private KeepAlive() {}

    private static Object kit() throws Exception {
        Class<?> pk = Class.forName("com.hihonor.android.pgmng.plug.PowerKit");
        return pk.getMethod("getInstance").invoke(null);
    }

    /** Cere protecția; reînnoiește cel mult o dată pe minut. */
    static void apply(Context c) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (lastApplyMs != 0 && now - lastApplyMs < 60_000) return;
        lastApplyMs = now;
        try {
            Object kit = kit();
            Method m = kit.getClass().getMethod("applyForResourceUse",
                    Context.class, String.class, int.class, long.class, String.class);
            Object ok = m.invoke(kit, c, c.getPackageName(), RES_TYPE_ALL, TIMEOUT_MS,
                    "Preia rotita gimbalului Osmo pentru camera");
            DebugLog.w("PowerKit applyForResourceUse = " + ok + ", kept alive = " + isKeptAlive(c));
        } catch (Throwable e) {
            DebugLog.w("PowerKit indisponibil: " + e);
        }
    }

    static String isKeptAlive(Context c) {
        try {
            Object kit = kit();
            Method m = kit.getClass().getMethod("isKeptAliveApp", Context.class, String.class, int.class);
            return String.valueOf(m.invoke(kit, c, c.getPackageName(), RES_TYPE_ALL));
        } catch (Throwable e) {
            return "? (" + e.getClass().getSimpleName() + ")";
        }
    }
}
