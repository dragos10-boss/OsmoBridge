package ro.claude.osmobridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.graphics.Path;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;

/**
 * Transformă apăsările ținute pe Zoom In / Zoom Out într-un pinch continuu cu două degete,
 * trimis prin dispatchGesture în bucăți scurte legate cu continueStroke.
 *
 * Distanța dintre degete se schimbă exponențial (viteză constantă de zoom), cu o pornire
 * lentă ca să nu sară la prima atingere a rotiței (vezi duty/soft).
 *
 * Rotița e cu arc: când îi dai drumul, revine la mijloc și trece scurt prin sensul opus
 * (un segment opus care începe la sub 40 ms după eliberare). Acel „recul” îl ignorăm.
 *
 * Apăsarea rotiței produce și ea mici rotiri false; apăsarea propriu-zisă vine separat, pe
 * canalul DJI (vezi DjiLink), iar CameraUi sare la treapta cerută.
 */
final class ZoomEngine {

    private static final long SEG_MS = 16;          // durata minimă a unei bucăți de gest
    private static final long MAX_SEG_MS = 200;     // durata maximă (la viteze foarte mici)
    private static final long LEAD_MS = 6;          // cu cât timp înainte trimitem bucata următoare
    private long queueEndMs;                        // când se termină ultima bucată trimisă
    /**
     * Cât țin degetele pe ecran după ultima mișcare. Apoi le ridic, ca următoarea rotire să
     * pornească din mijloc, cu loc în ambele direcții (ridicarea nu schimbă zoomul).
     */
    private static final long HOLD_MS = 150;
    /**
     * Degete nemișcate pe imagine ~0,5 s = apăsare lungă: camera Honor blochează expunerea și
     * focalizarea și apoi ia glisările altfel (zoom în sens greșit). Deci ridicăm degetele
     * repede ori de câte ori nu le mișcăm (ridicarea nu schimbă zoomul).
     */

    // Reculul arcului și tiparul apăsării pe rotiță.
    private static final long SPRING_GAP_MS = 40;
    /**
     * Reculul arcului durează 0,1–0,35 s (măsurat). Un segment opus imediat care ține mai mult
     * e o rotire adevărată în sens invers: după acest timp pornește zoomul.
     */
    private static final long SPRING_MAX_MS = 450;   // revenirile din clătinare țin până la ~0,4 s
    private static final double CORRECTION_STEP = 0.03;
    private static final double MIN_MOVE_PX = 2.4;   // distanța minimă dintre degete pe bucată
    /**
     * Pragul camerei la un pinch nou. Măsurat la ~10x: nu există (10 px = +2%, 100 px = +18%,
     * proporțional). Există doar o zonă lipicioasă lângă butoanele 1x/2/3,7, pe care n-o compensăm:
     * o compensare fixă producea salturi de 6–14% la fiecare pinch nou.
     */
    private static final double SLOP_PX = 0;
    private int slopDir;             // ≠0: prima bucată a unui pinch nou trebuie să treacă pragul
    private boolean regrip;          // următorul pinch continuă unul ajuns la marginea ecranului

    private double accum;            // zoom adunat, încă netrimis (log)
    /** Crește când o rotire chiar începe să miște zoomul (nu la clătinarea de la apăsare). */
    int wheelMoves;
    private boolean moveCounted;
    private long startDelayMs;       // pragul de pornire al segmentului curent
    /**
     * Gimbalul nu spune cât de tare e împinsă rotița. La rotire înceată trimite impulsuri: ~250 ms
     * mișcare, ~150 ms pauză. Viteza zoomului urmează deci media lor („cât la sută din timp e împinsă”),
     * netezită: impulsurile dau un zoom lent și continuu, ținerea lungă dă viteza plină.
     * Constantele de timp (ms): cât de repede urmează media.
     */
    private static final double TAU_UP = 230, TAU_STOP = 130, TAU_NUDGE = 200, TAU_PULSE = 420, TAU_SOFT = 80;
    private static final long KEY_MAX_MS = 12_000;  // mai mult de atât nu ține nimeni o tastă de zoom
    private static final long PULSE_GAP_MS = 450;   // reluare mai scurtă de atât = aceeași rotire
    private static final long PULSE_WAIT_MS = 240;  // pauzele dintre impulsuri: de obicei 100–200 ms
    private static final long HOLD_SEG_MS = 800;    // o împingere mai lungă nu mai e impuls
    private static final long STEADY_SEG_MS = 32;   // lungimea bucății nu schimbă finețea (măsurat 16–96)
    private double duty, soft;                      // media impulsurilor (−1…1) și varianta netezită
    private boolean pulsing;                        // rotire înceată, din impulsuri
    private long realUpMs = -100_000, realSegMs;    // ultima împingere adevărată (nu recul)

    private final AccessibilityService service;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // Starea rotiței.
    private int dir;                 // +1 mărire, -1 micșorare, 0 nimic apăsat
    private long segStartMs;
    private long segGapBefore;
    private double segDisp;          // zoom produs de segmentul curent (log)
    private long lastUpMs = -100000;
    private int lastDir;
    private Seg lastSeg, prevSeg;
    private double pendingCorrection;
    private boolean cancelRequested;
    private boolean spring;          // segmentul curent e reculul arcului: nu face zoom
    private int springRealDir;       // direcția rotirii adevărate de dinaintea reculului

    // Starea gestului.
    private boolean strokeActive, inFlight;
    private StrokeDescription left, right;
    private float cx, cy;
    private double sep, minSep, maxSep;

    private static final class Seg {
        final int dir; final long dur; final long gapBefore; final double disp; final boolean spring;
        Seg(int dir, long dur, long gapBefore, double disp, boolean spring) {
            this.dir = dir; this.dur = dur; this.gapBefore = gapBefore; this.disp = disp;
            this.spring = spring;
        }
    }

    ZoomEngine(AccessibilityService service) {
        this.service = service;
    }

    // ---------------------------------------------------------------- rotița

    void press(int d) {
        if (dir == d) return;
        if (dir != 0) release(dir);
        long now = SystemClock.uptimeMillis();
        long gap = now - lastUpMs;
        pendingCorrection = 0;
        cancelRequested = false;
        moveCounted = false;

        // Reculul arcului: sens opus, imediat după eliberare. Nu face zoom.
        // La apăsarea rotiței, rotița se clatină: înainte, înapoi (recul), apoi IAR înainte.
        // Și acea revenire, lipită de un recul, e clătinare: altfel o luam drept continuarea
        // rotirii și făcea zoom imediat (măsurat: +11% înainte de treaptă).
        spring = gap <= SPRING_GAP_MS && lastSeg != null && (lastSeg.spring || d == -lastDir);
        // Reluarea unei rotiri care mișca deja zoomul: fără prag și fără filtrul de clătinare.
        // (Clătinarea de la apăsare abia mișcă zoomul, deci media ei rămâne mică.)
        boolean continuing = d == lastDir && now - realUpMs < PULSE_GAP_MS
                && (duty * d > 0.1 || lastSeg != null && !lastSeg.spring);   // fără recul între ele: impulsuri
        if (continuing) {
            spring = false;
            if (realSegMs < HOLD_SEG_MS) pulsing = true;
        } else if (!spring) {
            pulsing = false;
        }
        if (spring) springRealDir = lastDir;
        // O rotire nouă începe abia după pragul de pornire; continuarea merge imediat.
        startDelayMs = continuing ? 0 : Prefs.startDelay(service);
        segStartMs = now;
        segGapBefore = gap;
        segDisp = 0;
        dir = d;
        loop();
    }

    void release(int d) {
        if (d != dir) return;
        long now = SystemClock.uptimeMillis();
        prevSeg = lastSeg;
        lastSeg = new Seg(d, now - segStartMs, segGapBefore, segDisp, spring);
        lastUpMs = now;
        // După recul, „direcția de dinainte” rămâne cea reală (cea dinaintea reculului).
        lastDir = spring ? springRealDir : d;
        if (!spring) { realUpMs = now; realSegMs = now - segStartMs; }
        dir = 0;

        spring = false;
        loop();
    }

    /** Alunecă lin cu `log` (ln din raportul de zoom). Întoarce durata aproximativă în ms. */
    long glide(double log) {
        cancelRequested = false;
        duty = soft = 0;
        pendingCorrection = log;
        lastUpMs = SystemClock.uptimeMillis();
        loop();
        return (long) (Math.abs(log) / CORRECTION_STEP * (SEG_MS + 2)) + HOLD_MS;
    }

    /** Uită orice tastă de zoom ținută; zoomul din rotiță sau din trepte continuă. */
    void releaseKeys() {
        dir = 0;
        spring = false;
        realUpMs = -100_000;
    }

    void cancel() {
        dir = 0;
        pendingCorrection = 0;
        accum = 0;
        cancelRequested = true;
        duty = soft = 0;
        wheelOn = false;
        realUpMs = -100_000;
        loop();
    }

    // ---------------------------------------------------------------- rotița adevărată

    /**
     * Rotița învârtită: `dLog` = cât s-a învârtit de la mesajul trecut, `vLog` = viteza ei acum (ambele
     * ca logaritm de zoom). Zoomul merge cu viteza rotiței și recuperează lin orice diferență, deci
     * ajunge exact unde ai învârtit.
     */
    void wheel(double dLog, double vLog) {
        // O tastă de zoom rămasă „apăsată” (gimbalul a trecut pe rotiță înainte să trimită eliberarea)
        // ar face zoom singură la nesfârșit.
        dir = 0;
        spring = false;
        boolean fresh = !wheelOn;
        if (fresh) { wheelOn = true; wheelPend = 0; wheelDir = 0; wheelU = 0; wheelMoves++; }
        cancelRequested = false;
        pendingCorrection = 0;
        duty = soft = 0;
        // Mai repede de atât camera nu ține pasul; surplusul se pierde, altfel zoomul ar continua după oprire.
        vLog = Math.max(-WHEEL_MAX_V, Math.min(WHEEL_MAX_V, vLog));
        wheelPend = Math.max(-WHEEL_MAX_PEND, Math.min(WHEEL_MAX_PEND, wheelPend + dLog));
        long now = SystemClock.uptimeMillis();
        // Viteza măsurată tremură puțin de la un mesaj la altul: o netezim.
        double a = 1 - Math.exp(-Math.min(100, now - wheelMs) / WHEEL_SOFT_MS);
        wheelV = fresh ? vLog * 0.5 : wheelV + (vLog - wheelV) * a;
        wheelMs = now;
        loop();
    }

    private boolean wheelOn;
    /** Rotița s-a oprit (o spune chiar gimbalul): nu mai mergem înainte din inerție. */
    void wheelStop() {
        wheelV = 0;
        wheelMs = Math.min(wheelMs, SystemClock.uptimeMillis() - WHEEL_IDLE_MS - 1);
    }

    private double wheelPend, wheelV, wheelDir;
    private long wheelMs;
    private static final double WHEEL_MAX_V = 4, WHEEL_MAX_PEND = 0.8;
    private static final double WHEEL_SOFT_MS = 90;
    private static final double WHEEL_CATCH_S = 0.20;     // în cât timp recuperează diferența
    private static final double WHEEL_END_S = 0.14;       // același lucru, după ce rotița s-a oprit
    private static final double WHEEL_EASE_S = 0.24;      // cât de lin se schimbă viteza la rotire lentă; la rotire rapidă deloc
    private static final double WHEEL_SLOW_V = 0.5;       // sub viteza asta netezim mai tare
    private double wheelU;                                // viteza netezită, cea trimisă
    private long wheelStepMs;
    private static final long WHEEL_IDLE_MS = 70;         // mesajele vin la ~16 ms; pauză = rotița stă

    /** Întoarce true dacă a trimis ceva sau mai are de lucru. */
    private boolean wheelStep(long now) {
        boolean idle = now - wheelMs > WHEEL_IDLE_MS;
        if (idle && wheelPend * wheelDir < 0) wheelPend = 0;   // am trecut puțin de țintă: rămânem, nu dăm înapoi
        double slow = Math.max(0, 1 - Math.abs(wheelV) / WHEEL_SLOW_V);      // 1 = rotești foarte încet
        double ff = idle ? 0 : wheelV, v = ff + wheelPend / (idle ? WHEEL_END_S : WHEEL_CATCH_S + 0.25 * slow);
        if (ff != 0 && v * ff < 0) v = ff * 0.3;           // am luat-o puțin înainte: încetinim, nu dăm înapoi
        // La rotire lentă netezim și schimbările de viteză: degetul împinge rotița în valuri mici, care se
        // vedeau ca tremur (măsurat: tools/simfin.py, tools/redare.sh). La rotire rapidă nu: ar trece de țintă.
        double dt = Math.max(SEG_MS, Math.min(120, now - wheelStepMs)) / 1000.0;
        wheelStepMs = now;
        double ease = idle ? 0.001 : 0.001 + WHEEL_EASE_S * slow;
        if (wheelPend * wheelU < 0) ease = Math.min(ease, 0.08);      // am luat-o înaintea rotiței: frânăm repede
        wheelU += (v - wheelU) * (1 - Math.exp(-dt / ease));
        if (idle && wheelU * wheelPend <= 0) wheelU = wheelPend / WHEEL_END_S;
        v = Math.max(-WHEEL_MAX_V, Math.min(WHEEL_MAX_V, wheelU));
        if (!strokeActive) startStroke(v == 0 ? 1 : v);
        if (idle && Math.abs(wheelPend) * sep < MIN_MOVE_PX) {
            wheelOn = false;
            return false;
        }
        long dur = Math.max(24, Math.min(120, (long) Math.ceil(MIN_MOVE_PX / Math.max(Math.abs(v) * sep, 1e-6) * 1000)));
        double delta = v * dur / 1000.0;
        // La oprire, restul mic se trimite dintr-o dată. (Împărțit, ieșea sub pragul MagicOS și nu mai
        // pleca niciodată: degetele rămâneau lipite de ecran, camera le lua drept apăsare lungă.)
        if (idle && (Math.abs(delta) > Math.abs(wheelPend) || Math.abs(wheelPend) * sep < MIN_MOVE_PX * 3)) delta = wheelPend;
        if (Math.abs(delta) * sep < MIN_MOVE_PX * 0.8) {
            // Prea puțin deocamdată: așteptăm să se adune, dar niciodată cu degetele nemișcate pe ecran.
            if (now - lastMoveMs >= HOLD_MS && left != null) endStroke();
            else waitTick();
            return true;
        }
        double target = sep * Math.exp(delta);
        if (target > maxSep || target < minSep) { regrip = true; endStroke(); return true; }
        wheelPend -= delta;
        wheelDir = Math.signum(delta);
        move(target, dur);
        return true;
    }

    // ---------------------------------------------------------------- gestul

    private void loop() {
        if (inFlight) return;
        long now = SystemClock.uptimeMillis();

        if (cancelRequested) {
            cancelRequested = false;
            if (strokeActive) endStroke();
            return;
        }

        if (wheelOn && wheelStep(now)) return;

        if (spring && now - segStartMs >= SPRING_MAX_MS) {
            // Ține prea mult ca să fie recul: e o rotire în sens invers. Pornim zoomul.
            spring = false;
        }
        if (spring && soft == 0 && strokeActive && now - lastMoveMs >= HOLD_MS) {
            endStroke();                 // nu ținem degetele nemișcate (apăsare lungă)
            return;
        }
        // Împinsă acum? Reculul și pragul de pornire nu se pun.
        if (dir != 0 && now - segStartMs > KEY_MAX_MS) releaseKeys();     // eliberarea s-a pierdut
        int push = spring || now - segStartMs < startDelayMs ? 0 : dir;
        if (push != 0 && now - segStartMs >= HOLD_SEG_MS) pulsing = false;
        boolean gliding = Math.abs(pendingCorrection) > 1e-4;
        if (push != 0 || soft != 0 && !gliding) {
            double full = Prefs.zoomSpeed(service) / 100.0;          // log pe secundă
            // Pauză mai lungă decât cele dintre impulsuri: ai lăsat rotița, ne oprim repede.
            double tau = push == 0 && now - realUpMs > PULSE_WAIT_MS ? TAU_STOP : pulsing ? TAU_PULSE : push != 0 ? TAU_UP : realSegMs >= HOLD_SEG_MS ? TAU_STOP : TAU_NUDGE;
            duty += (push - duty) * (1 - Math.exp(-STEADY_SEG_MS / tau));
            soft += (duty - soft) * (1 - Math.exp(-STEADY_SEG_MS / TAU_SOFT));
            double v = full * soft;
            if (push != 0 && v * push < full * 0.12) v = full * 0.12 * push;   // pornim fără să așteptăm
            // Gata când bucățile ar ieși prea mici pentru MagicOS.
            if (push == 0 && (!strokeActive && !regrip || Math.abs(v) * sep * 0.1 < MIN_MOVE_PX)) {
                duty = soft = 0;
                waitTick();
                return;
            }
            if (!moveCounted) { moveCounted = true; wheelMoves++; }
            if (!strokeActive) startStroke(v);
            // Mișcare continuă: bucata ține exact cât trebuie ca degetele să parcurgă câțiva
            // pixeli (MagicOS respinge mișcările mai mici), deci la viteze mici nu mai „sare”.
            double pxPerSec = Math.abs(v) * sep;
            long dur = Math.max(STEADY_SEG_MS, Math.min(MAX_SEG_MS,
                    (long) Math.ceil(MIN_MOVE_PX / Math.max(pxPerSec, 1e-6) * 1000)));
            double delta = v * dur / 1000.0;
            double target = sep * Math.exp(delta);
            if (target > maxSep || target < minSep) {
                regrip = true;
                endStroke();
                return;
            }
            segDisp += delta;
            move(target, dur);
            return;
        } else if (Math.abs(pendingCorrection) > 1e-4) {
            double delta = Math.max(-CORRECTION_STEP, Math.min(CORRECTION_STEP, pendingCorrection));
            pendingCorrection -= delta;
            accum += delta;
        } else if (Math.abs(accum) < 1e-4) {
            // Rotița stă: degetele rămân pe ecran fără să trimitem nimic (bucățile goale
            // sunt respinse de MagicOS). După HOLD_MS le ridicăm.
            if (!strokeActive) {
                // În timpul reculului continuăm să verificăm: poate devine rotire adevărată.
                if (dir != 0) waitTick();
                return;
            }
            if (now - lastMoveMs >= HOLD_MS) endStroke();
            else waitTick();
            return;
        }

        if (!strokeActive) startStroke(accum);
        double target = sep * Math.exp(accum);
        if (target > maxSep || target < minSep) {
            // Am ajuns la marginea ecranului: ridic degetele și le pun din nou.
            regrip = true;
            endStroke();
            return;
        }
        if (Math.abs(target - sep) < MIN_MOVE_PX) {
            // Prea puțin pentru o bucată: MagicOS respinge mișcările sub un pixel.
            // Adunăm până se strânge destul. Dacă rotița s-a oprit, renunțăm la rest.
            if (dir == 0 && Math.abs(pendingCorrection) <= 1e-4) accum = 0;
            waitTick();
            return;
        }
        accum = 0;
        move(target, SEG_MS);
    }

    private void waitTick() {
        inFlight = true;
        handler.postDelayed(tick, SEG_MS);
    }

    private void startStroke(double delta) {
        DisplayManager dm = service.getSystemService(DisplayManager.class);
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        int w = m.widthPixels, h = m.heightPixels;
        // Degetele se mișcă pe DIAGONALA zonei de imagine: cursa e aproape dublă față de
        // orizontală, deci degetele pot sta mereu departe unul de altul (pași fini de zoom,
        // MagicOS cere minim ~1 px/deget) și ridicările rămân rare.
        // Imaginea începe la 0,131h. Degetul de sus trebuie să PORNEASCĂ în ea: la 0,11h cădea pe
        // butonul „mai multe funcții”, camera vedea un singur deget și zoomul se bloca la
        // micșorare după ce ridicam degetele (reprodus: 15x -> blocat la 4,4x).
        float top = h * 0.145f, bottom = h * 0.59f;
        cx = w / 2f;
        cy = (top + bottom) / 2f;
        // Din dreapta-sus spre stânga-jos: în modul Foto, la zoom mare apare în stânga-sus o
        // mini-hartă care ar prinde degetul. Nu mai verticală de atât: camera ia mișcarea
        // verticală drept glisare și deschide panoul de funcții.
        // La mișcări rapide camera făcea asta și la 51° (deschidea panoul în ~40% din rotirile
        // rapide, iar panoul blochează zoomul), deci mergem mai mult pe lateral decât pe verticală.
        double dx = -w * 0.84, dy = Math.min(bottom - top, w * 0.84 * SLOPE);
        double len = Math.hypot(dx, dy);
        ux = dx / len;
        uy = dy / len;
        maxSep = len;
        minSep = len * 0.24;
        // Un pinch nou pornește de la mijloc (loc în ambele direcții). Doar după ce am ajuns
        // la marginea ecranului într-o direcție îl reluăm de la capătul opus.
        if (regrip) {
            sep = delta >= 0 ? minSep : maxSep;
        } else {
            // Pornim mai aproape de capătul care lasă loc în direcția rotirii (80% din cursă
            // înainte, 20% înapoi pentru o eventuală întoarcere): ridicările devin foarte rare.
            // Rotița se poate întoarce oricând: pornim din mijloc, cu loc egal în ambele sensuri.
            double f = wheelOn ? 0.5 : delta >= 0 ? 0.15 : 0.85;
            sep = minSep * Math.pow(maxSep / minSep, f);
        }
        regrip = false;
        left = right = null;
        strokeActive = true;
        slopDir = delta >= 0 ? +1 : -1;
        DebugLog.w("pinch start " + w + "x" + h + " sep=" + (int) sep);
    }

    private static final double SLOPE = 0.7;     // cât de abruptă e diagonala (sub 1 = mai mult orizontală)
    private double ux = 1, uy = 0;   // direcția diagonalei

    /** Poziția unui deget pe diagonală: s>0 stânga-jos, s<0 dreapta-sus, la distanța |s|/2 de centru. */
    private float px(double s) { return q(cx + s / 2 * ux); }
    private float py(double s) { return q(cy + s / 2 * uy); }

    /**
     * Rotunjire la 1/16 px. Android cere ca o bucată să înceapă EXACT unde s-a terminat cea
     * dinainte; cu zecimale oarecare, calculul lui greșea uneori la ultima cifră și anula gestul
     * (mereu în aceleași puncte, ex. la distanța 639). Cu șaisprezecimi calculul e exact.
     */
    private static float q(double v) { return Math.round(v * 16) / 16f; }

    private void move(double target, long dur) {
        if (left == null && slopDir != 0) {
            // Prima bucată: trecem pragul camerei plus mișcarea cerută.
            target = target + slopDir * SLOP_PX;
            slopDir = 0;
        }
        lastMoveMs = SystemClock.uptimeMillis() + dur;
        if (DebugLog.verbose) DebugLog.w("move " + (int) sep + " -> " + (int) target);
        Path pl = new Path();
        pl.moveTo(px(-sep), py(-sep));
        pl.lineTo(px(-target), py(-target));
        Path pr = new Path();
        pr.moveTo(px(sep), py(sep));
        pr.lineTo(px(target), py(target));

        if (left == null) {
            left = new StrokeDescription(pl, 0, dur, true);
            right = new StrokeDescription(pr, 0, dur, true);
        } else {
            left = left.continueStroke(pl, 0, dur, true);
            right = right.continueStroke(pr, 0, dur, true);
        }
        dispatch(target, false, dur);
    }

    private void endStroke() {
        DebugLog.w("pinch stop sep=" + (int) sep);
        if (left == null) {
            strokeActive = false;
            waitTick();
            return;
        }
        // Ultima bucată ridică degetele. MagicOS respinge bucățile fără mișcare, așa că le mișcăm
        // pe amândouă 3 px perpendicular pe diagonală: distanța dintre ele (zoomul) rămâne aceeași.
        float ox = q(-uy * 3), oy = q(ux * 3);
        Path pl = new Path();
        pl.moveTo(px(-sep), py(-sep));
        pl.lineTo(px(-sep) + ox, py(-sep) + oy);
        Path pr = new Path();
        pr.moveTo(px(sep), py(sep));
        pr.lineTo(px(sep) + ox, py(sep) + oy);
        left = left.continueStroke(pl, 0, 16, false);
        right = right.continueStroke(pr, 0, 16, false);
        dispatch(sep, true, 16);
    }

    /**
     * Trimite bucata curentă și programează următoarea pe ceas. Pe MagicOS un gest cu
     * willContinue=true nu primește niciodată onCompleted, deci nu putem aștepta după el.
     */
    private void dispatch(double target, boolean ending, long dur) {
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(left).addStroke(right).build();
        final int id = ++gestureId;
        inFlight = true;
        sep = target;
        if (ending) {
            strokeActive = false;
            left = right = null;
        }
        boolean ok = service.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCancelled(GestureDescription gd) {
                if (id != gestureId) return;   // o bucată veche, înlocuită de una nouă: normal
                // De obicei: ai atins ecranul. Renunțăm la gestul curent.
                DebugLog.w("gest anulat");
                strokeActive = false;
                left = right = null;
            }
        }, handler);
        if (!ok) {
            DebugLog.w("dispatchGesture refuzat");
            strokeActive = false;
            left = right = null;
        }
        // Bucățile se pun în coadă una după alta (verificat pe MagicOS). Trimitem următoarea
        // cu LEAD_MS înainte să se termine cea curentă, ca mișcarea să nu aibă goluri.
        long now = SystemClock.uptimeMillis();
        queueEndMs = Math.max(now, queueEndMs) + dur;
        // La ridicare reluăm imediat (pinch-ul nou se pune pe ecran fără pauză).
        long next = ending ? Math.max(1, queueEndMs - now) : Math.max(1, queueEndMs - LEAD_MS - now);
        handler.postDelayed(tick, next);
    }

    private int gestureId;
    private long lastMoveMs;         // când se termină ultima mișcare trimisă
    private final Runnable tick = () -> {
        inFlight = false;
        loop();
    };
}
