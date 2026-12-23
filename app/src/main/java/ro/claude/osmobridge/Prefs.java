package ro.claude.osmobridge;

import android.content.Context;
import android.content.SharedPreferences;

/** Setările aplicației, ținute în SharedPreferences. */
final class Prefs {
    private static final String FILE = "osmo";
    static final String SMOOTH_ZOOM = "smooth_zoom";
    static final String ZOOM_SPEED = "zoom_speed";
    static final String START_DELAY = "start_delay_v2";   // cheie nouă: valoarea veche era 0

    /** Apăsarea rotiței sare la treapta următoare de zoom, dubla apăsare la cea dinainte. */
    static final String WHEEL_STEPS = "wheel_steps";

    /** Cât trebuie rotită rotița (ms) până începe zoomul; ignoră atingerile mici. */
    // 0,3 s: apăsarea rotiței o rotește singură 50–410 ms (măsurat pe 31 de apăsări, majoritatea
    // sub 0,35 s); sub prag nu facem zoom, deci apăsarea nu mai mișcă imaginea.
    static final int DEFAULT_START_DELAY = 300;
    static final int MAX_START_DELAY = 500;

    /**
     * Viteza zoomului, în sutimi de „unitate logaritmică” pe secundă:
     * 70 înseamnă că distanța dintre degete crește de e^0,7 ≈ 2 ori pe secundă.
     */
    static final int DEFAULT_SPEED = 16;
    static final int MIN_SPEED = 4;
    static final int MAX_SPEED = 200;

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static boolean smoothZoom(Context c) {
        return get(c).getBoolean(SMOOTH_ZOOM, true);
    }

    static boolean wheelSteps(Context c) {
        return get(c).getBoolean(WHEEL_STEPS, true);
    }

    static int startDelay(Context c) {
        return get(c).getInt(START_DELAY, DEFAULT_START_DELAY);
    }

    static int zoomSpeed(Context c) {
        return get(c).getInt(ZOOM_SPEED, DEFAULT_SPEED);
    }
}
