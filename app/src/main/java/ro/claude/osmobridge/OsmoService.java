package ro.claude.osmobridge;

import android.accessibilityservice.AccessibilityService;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Serviciul de accesibilitate. Prinde tastele de zoom trimise de rotița gimbalului
 * (KEY_ZOOMIN / KEY_ZOOMOUT) cât timp camera Honor e în față și le transformă
 * în pinch lin pe ecran. Orice altă tastă trece neatinsă.
 */
public class OsmoService extends AccessibilityService {
    static final String CAMERA_PKG = "com.hihonor.camera";

    private static volatile boolean running;
    private ZoomEngine zoom;
    private DjiLink dji;
    private CameraUi ui;
    private android.os.HandlerThread djiThread;

    private static volatile boolean recording;
    static volatile boolean stopAfterRecording;

    static boolean isRecording() {
        return running && recording;
    }

    /** Serviciul merge și gimbalul e legat pe canalul DJI. */
    static boolean gimbalConnected() {
        return running && DjiLink.connected;
    }

    static boolean isRunning() {
        return running;
    }

    @Override
    protected void onServiceConnected() {
        running = true;
        DebugLog.init(this);
        zoom = new ZoomEngine(this);
        ui = new CameraUi(this, zoom);
        // Cerem explicit filtrarea tastelor și din cod, nu doar din XML.
        android.accessibilityservice.AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
            info = getServiceInfo();
        }
        DebugLog.w("serviciu pornit, flags=" + (info == null ? "null" : Integer.toHexString(info.flags))
                + " caps=" + (info == null ? "?" : info.getCapabilities()));
        noteLastExit();
        goForeground();
        addPixel();
        stopAfterRecording = false;
        if (GimbalReceiver.gimbalPresent(this)) Watchdog.onGimbalConnected(this);
        else Watchdog.onGimbalGone(this);
        KeepAlive.apply(this);
        djiThread = new android.os.HandlerThread("osmo-dji");
        djiThread.start();
        dji = new DjiLink(this, new android.os.Handler(djiThread.getLooper()), new DjiLink.Listener() {
            @Override public void onPacket(int set, int cmd, byte[] p) { onDji(set, cmd, p); }
            @Override public void onWheel(int speed, int pos) {
                if (DebugLog.verbose) DebugLog.w("W " + speed + " " + pos);
                wheelMsgs++;
                recHandler.post(() -> onWheelTurned(speed, pos));
            }
        });
        dji.start();
        addShield();
        recordingMaybeStarted();
        frontMaybeChanged();
        if (BuildConfig.DEBUG) registerTestReceiver();
    }

    /** Notează când și de ce a fost oprită ultima dată aplicația (fișierul opriri.log). */
    private void noteLastExit() {
        try {
            java.util.List<android.app.ApplicationExitInfo> l = getSystemService(android.app.ActivityManager.class)
                    .getHistoricalProcessExitReasons(null, 0, 5);
            android.content.SharedPreferences sp = Prefs.get(this);
            long seen = sp.getLong("last_exit", 0);
            StringBuilder sb = new StringBuilder();
            for (int k = l.size() - 1; k >= 0; k--) {
                android.app.ApplicationExitInfo x = l.get(k);
                if (x.getTimestamp() > seen) sb.append(new java.util.Date(x.getTimestamp())).append(" revenita la ")
                        .append(new java.util.Date()).append(" | ").append(x.getDescription()).append('\n');
            }
            if (sb.length() == 0) return;
            sp.edit().putLong("last_exit", l.get(0).getTimestamp()).apply();
            try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File(getFilesDir(), "opriri.log"), true)) {
                w.write(sb.toString());
            }
        } catch (Exception e) {
            DebugLog.w("opriri: " + e);
        }
    }

    // ------------------------------------------------------------ apăsările, de pe canalul DJI

    private volatile int wheelMsgs;      // câte mesaje de rotiță au venit

    // Rotița adevărată (vezi DjiLink.sendAlive). Poziția pornește de la 0 la fiecare mișcare nouă.
    private static final double WHEEL_GAIN = 0.003 / 35;   // logaritm de zoom pe unitate, la viteza 1
    private static final int WHEEL_DEAD = 4;               // primele unități: apăsarea o clatină puțin
    private int wheelPos;
    private boolean wheelFront, testFront;
    private long wheelFrontMs;

    private void onWheelTurned(int speed, int pos) {
        if (!running || !Prefs.smoothZoom(this)) return;
        if (speed == 0 && pos == 0) { wheelPos = 0; zoom.wheelStop(); return; }        // rotița s-a oprit
        long now = android.os.SystemClock.uptimeMillis();
        if (now - wheelFrontMs > 500) { wheelFront = testFront || cameraInFront(); wheelFrontMs = now; }
        if (!wheelFront) { wheelPos = pos; return; }
        noteWheel();
        if (wheelPos == 0) {
            if (Math.abs(pos) <= WHEEL_DEAD) return;
            wheelPos = pos > 0 ? WHEEL_DEAD : -WHEEL_DEAD;
        }
        double k = -WHEEL_GAIN * Prefs.zoomSpeed(this);      // minus: în sus mărește, în jos micșorează
        int d = (short) (pos - wheelPos);
        wheelPos = pos;
        zoom.wheel(d * k, speed * k);
    }
    private double zoomBefore = -1;      // zoomul dinaintea mișcării curente a rotiței
    private long wheelStartMs, wheelLastMs;

    /** Mesajul 04/57, octetul 6: 1 = rotița apăsată, 2 = dublu, 8 = filmare, 16 = filmare dublu. 0 = eliberat. */
    private void onDji(int set, int cmd, byte[] p) {
        if (set != 0x04 || cmd != 0x57 || p.length < 7) return;
        // Octetul 5: butonul de schimbat camera; de câte ori a fost apăsat = valoarea / 0x20.
        final int sw = (p[5] & 0xe0) >> 5;
        if (sw != switchSeen) {
            switchSeen = sw;
            if (sw != 0) recHandler.post(() -> onSwitch(sw));
        }
        if (p[6] == 0) return;
        final int b = p[6] & 0xff;
        new android.os.Handler(getMainLooper()).post(() -> onButton(b));
    }

    private int switchSeen;

    /** O apăsare: față/spate. Trei: foto/video. Două: recentrarea, pe care o face gimbalul singur. */
    private void onSwitch(int times) {
        DebugLog.w("buton camera x" + times);
        if (!dji.appMode() || !cameraInFront()) return;      // altfel telefonul primește deja tasta
        if (times == 1) ui.flip();
        else if (times == 3 && recSince == 0) ui.togglePhotoVideo();
    }

    private void onButton(int b) {
        DebugLog.w("buton " + b);
        if (b == 8) {
            recordingMaybeStarted();
            if (dji.appMode() && cameraInFront()) ui.shutter();   // altfel vine tasta de volum
        }
        // Butonul de filmare ținut apăsat: 48 = a început, 56 = i-ai dat drumul.
        if (b == 48 || b == 56) {
            if (b == 56 || dji.appMode() && cameraInFront()) ui.burst(b == 48);
            return;
        }
        if (b == 16) {
            if (cameraInFront()) ui.photoWhileRecording();
            return;
        }
        if (b != 1 && b != 2 || !Prefs.wheelSteps(this) || !cameraInFront()) return;
        long now = android.os.SystemClock.uptimeMillis();
        // Apăsarea mișcă puțin rotița; pornim de la zoomul de dinaintea ei.
        double from = zoomBefore > 0 && now - wheelStartMs < 1800 ? zoomBefore : -1;
        double t = ui.step(b == 1 ? +1 : -1, from);
        if (t > 0) { zoomBefore = t; wheelStartMs = wheelLastMs = now; }
    }

    // Cât filmează camera Honor îi spunem gimbalului că „se filmează”, ca o cameră DJI (02/80).
    // Fără asta nu trimite dublul clic pe butonul de filmare (verificat: 0 semnale fără, 5 din 5 cu).
    private long recSince;
    private int recOff;                  // câte anunțuri „nu mai filmez” mai avem de trimis
    private final android.os.Handler recHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable recWatch = this::watchRecording;
    private final Runnable recCheck = this::checkRecording;
    private long recSeenMs;              // când am citit ultima dată de pe ecran că se filmează

    /**
     * Un semnal spune că filmarea a pornit poate: camera a venit în față, butonul de filmare (gimbal
     * sau tasta de volum) ori o apăsare în cameră. Ne uităm de câteva ori în următoarele 3 secunde,
     * cât îi ia camerei să arate butonul de poză, apoi așteptăm alt semnal. Fără verificări permanente.
     */
    private void recordingMaybeStarted() {
        if (!running || recSince != 0) return;
        recHandler.removeCallbacks(recCheck);
        for (long t : new long[]{150, 500, 1000, 1800, 3000}) recHandler.postDelayed(recCheck, t);
    }

    private void checkRecording() {
        if (!running || recSince != 0 || !cameraInFront() || !ui.recording()) return;
        recHandler.removeCallbacks(recCheck);
        recHandler.removeCallbacks(recWatch);
        watchRecording();
    }

    /** Rulează doar cât se filmează: gimbalul trebuie anunțat des. Ecranul îl citim o dată pe secundă. */
    private void watchRecording() {
        if (!running) return;
        long now = android.os.SystemClock.uptimeMillis();
        boolean rec = recSince != 0 && now - recSeenMs < 1000;
        if (!rec && recOff == 0) {
            rec = cameraInFront() && ui.recording();
            if (rec) recSeenMs = now;
        }
        recording = rec;
        if (rec && recSince == 0) { recSince = now; DebugLog.w("filmare: pornita"); }
        if (!rec && recSince != 0) {
            recSince = 0; recOff = 4; DebugLog.w("filmare: oprita");
            recordingMaybeStarted();     // poate doar notificările au acoperit camera o clipă
            if (stopAfterRecording) {
                stopAfterRecording = false;
                if (!GimbalReceiver.gimbalPresent(this)) Watchdog.onGimbalGone(this);
            }
        }
        if (rec || recOff > 0) {
            if (!rec) recOff--;
            final int s = rec ? (int) ((now - recSince) / 1000) : 0;
            final boolean on = rec;
            dji.sendCameraState(0x01, 0x04, on, s);
            recHandler.postDelayed(() -> dji.sendCameraState(0x01, 0x27, on, s), 40);
        }
        if (rec || recOff > 0) recHandler.postDelayed(recWatch, 250);
    }

    private void noteWheel() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - wheelLastMs > 700) {
            recordingMaybeStarted();     // și rotița e un semnal bun: camera e sigur în față
            zoomBefore = ui.currentZoom();
            wheelStartMs = now;
            DebugLog.w("zoom inainte=" + zoomBefore + " citit in " + (android.os.SystemClock.uptimeMillis() - now) + " ms");
        }
        wheelLastMs = now;
    }

    private android.view.View pixel;

    /**
     * Fereastră transparentă (voie au serviciile de accesibilitate, fără permisiuni).
     * Cu o fereastră pe ecran procesul e „vizibil”, iar iAware nu-l mai omoară când pornește camera.
     */
    private void addPixel() {
        try {
            android.view.WindowManager wm = getSystemService(android.view.WindowManager.class);
            // 1 px: iAware nu numără deloc ferestrele de accesibilitate (protecția reală e addShield),
            // iar una pe tot ecranul costa ~15 MB de memorie grafică, care ne face „aplicație grea”.
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                    1, 1,
                    android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            pixel = new android.view.View(this);
            wm.addView(pixel, lp);
            DebugLog.w("pixel adaugat");
        } catch (Exception e) {
            // La o repornire rapidă, Android încă n-a înregistrat serviciul. Fără fereastră, MagicOS
            // îl închide mult mai ușor, deci reîncercăm până reușim.
            pixel = null;
            DebugLog.w("pixel esuat, reincerc: " + e.getClass().getSimpleName());
            recHandler.postDelayed(() -> { if (running && pixel == null) addPixel(); }, 1000);
        }
    }

    private android.view.View shield;

    /**
     * A doua fereastră invizibilă, de tip „afișare peste alte aplicații”. iAware construiește lista de
     * aplicații cu fereastră vizibilă doar din ferestrele cu permisiunea asta (op 24) și cu alpha > 0;
     * cea de accesibilitate (addPixel) nu e numărată. Mărimea minimă cerută de iAware e 1 dp
     * (AwareProcessWindowInfo.sMinWindowWidth), deci ajunge un punct de 5 dp în colțul de sus.
     * NU pe tot ecranul: Google ignoră atingerile acoperite de altă fereastră (schimbarea contului).
     */
    private void addShield() {
        if (shield != null || !android.provider.Settings.canDrawOverlays(this)) return;
        int size = Math.round(5 * getResources().getDisplayMetrics().density);
        android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                size, size,
                android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT);
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        lp.alpha = 0.5f;
        lp.setTitle("OsmoBridge scut");
        android.view.View v = new android.view.View(this);
        try {
            getApplicationContext().getSystemService(android.view.WindowManager.class).addView(v, lp);
            shield = v;
            DebugLog.w("scut adaugat");
        } catch (Exception e) {
            DebugLog.w("scut esuat: " + e);
        }
    }

    /** Notificare permanentă: serviciul trece în prim-plan și MagicOS nu-l mai omoară ușor. */
    private void goForeground() {
        try {
            android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
            nm.createNotificationChannel(new android.app.NotificationChannel(
                    "osmo", getString(R.string.notif_channel), android.app.NotificationManager.IMPORTANCE_MIN));
            android.app.Notification n = new android.app.Notification.Builder(this, "osmo")
                    .setSmallIcon(R.drawable.ic_notif)
                    .setContentTitle(getString(R.string.notif_title))
                    .setContentText(getString(R.string.notif_text))
                    .setOngoing(true)
                    .build();
            // „Dispozitiv conectat” (gimbalul Bluetooth): MagicOS îl protejează mai bine.
            try {
                startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                DebugLog.w("prim-plan pornit (connectedDevice)");
            } catch (Exception e) {
                startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                DebugLog.w("prim-plan pornit (specialUse): " + e);
            }
        } catch (Exception e) {
            DebugLog.w("prim-plan esuat: " + e);
        }
    }

    // ------------------------------------------------------------ test de pe PC (doar debug)
    // adb shell am broadcast -a ro.claude.osmobridge.TEST --es mode keys --ei dir 1 --ei ms 1500
    // adb shell am broadcast -a ro.claude.osmobridge.TEST --es mode pinch --ei from 300 --ei to 600 --ei ms 400
    private void registerTestReceiver() {
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, android.content.Intent i) {
                String mode = i.getStringExtra("mode");
                DebugLog.w("TEST " + mode);
                if ("duml".equals(mode)) {
                    String hex = i.getStringExtra("p") == null ? "" : i.getStringExtra("p");
                    byte[] p = new byte[hex.length() / 2];
                    for (int k = 0; k < p.length; k++) p[k] = (byte) Integer.parseInt(hex.substring(2 * k, 2 * k + 2), 16);
                    DebugLog.w("duml trimis=" + dji.send(Integer.parseInt(i.getStringExtra("to"), 16),
                            Integer.parseInt(i.getStringExtra("set"), 16), Integer.parseInt(i.getStringExtra("cmd"), 16), p));
                } else if ("zoom".equals(mode)) {
                    DebugLog.w("ZOOM " + ui.currentZoom());
                } else if ("button".equals(mode)) {
                    onButton(i.getIntExtra("b", 1));
                } else if ("tace".equals(mode)) {
                    dji.muteForTest = true;            // ca și cum legătura s-ar bloca
                } else if ("track".equals(mode)) {
                    // Rotire de `ms` în direcția `dir`, cu zoomul afișat citit la fiecare 40 ms.
                    int dir = i.getIntExtra("dir", 1), ms = i.getIntExtra("ms", 8000);
                    android.os.Handler h = new android.os.Handler(getMainLooper());
                    zoom.press(dir);
                    h.postDelayed(() -> zoom.release(dir), ms);
                    for (int t = 0; t < ms + 500; t += 40) h.postDelayed(() -> DebugLog.w("T " + ui.currentZoom()), t);
                } else if ("rot".equals(mode)) {
                    // Redă o rotire reală din files/rot.txt: „ms viteză poziție” pe linie.
                    testFront = i.getIntExtra("oriunde", 1) == 1;
                    try (java.io.BufferedReader rd = new java.io.BufferedReader(new java.io.FileReader(new java.io.File(getFilesDir(), "rot.txt")))) {
                        String l; long last = 0;
                        while ((l = rd.readLine()) != null) {
                            String[] x = l.trim().split(" ");
                            int sp = Integer.parseInt(x[1]), po = Integer.parseInt(x[2]);
                            recHandler.postDelayed(() -> onWheelTurned(sp, po), last = Long.parseLong(x[0]));
                        }
                        recHandler.postDelayed(() -> testFront = false, last + 1000);
                    } catch (Exception e) { DebugLog.w("rot: " + e); }
                } else if ("comuta".equals(mode)) {
                    onSwitch(i.getIntExtra("n", 1));
                } else if ("prez".equals(mode)) {
                    String l = i.getStringExtra("list");
                    if (l == null) Prefs.get(OsmoService.this).edit().remove("prez").commit();
                    else Prefs.get(OsmoService.this).edit().putString("prez", l).commit();
                } else if ("rotita".equals(mode)) {
                    DebugLog.w("ROTITA mesaje " + wheelMsgs);
                } else if ("stai".equals(mode)) {
                    // Teste fără gimbal: on=1 amână oprirea automată, on=0 o repornește.
                    if (i.getIntExtra("on", 1) == 1) Watchdog.onGimbalConnected(OsmoService.this);
                    else Watchdog.onGimbalGone(OsmoService.this);
                } else if ("foaie".equals(mode)) {
                    touchSheet(i.getIntExtra("ms", 8000));
                } else if ("verbose".equals(mode)) {
                    DebugLog.verbose = i.getIntExtra("on", 1) == 1;
                } else if ("dump".equals(mode)) {
                    if (cameraInFront()) dumpNodes(getRootInActiveWindow(), 0);      // niciodată din alte aplicații
                } else if ("keys".equals(mode)) {
                    int dir = i.getIntExtra("dir", 1);
                    zoom.press(dir);
                    new android.os.Handler(getMainLooper()).postDelayed(
                            () -> zoom.release(dir), i.getIntExtra("ms", 1000));
                } else if ("wheelpress".equals(mode)) {
                    // Exact ce trimite gimbalul la apăsarea rotiței: OUT ~0,4 s, imediat IN ~0,3 s.
                    android.os.Handler h = new android.os.Handler(getMainLooper());
                    zoom.press(-1);
                    h.postDelayed(() -> { zoom.release(-1); zoom.press(+1); }, 400);
                    h.postDelayed(() -> zoom.release(+1), 730);
                } else if ("chop".equals(mode)) {
                    // Rotire lungă cu micro-pauze, ca gimbalul: bucăți de `seg` ms, pauze de `gap` ms.
                    android.os.Handler h = new android.os.Handler(getMainLooper());
                    int dir = i.getIntExtra("dir", 1), total = i.getIntExtra("ms", 4000);
                    int seg = i.getIntExtra("seg", 600), gap = i.getIntExtra("gap", 50);
                    for (int t = 0; t < total; t += seg + gap) {
                        int end = Math.min(t + seg, total);
                        h.postDelayed(() -> zoom.press(dir), t);
                        h.postDelayed(() -> zoom.release(dir), end);
                    }
                } else if ("seq".equals(mode)) {
                    // Două segmente lipite: d1 timp de ms1, apoi imediat d2 timp de ms2.
                    android.os.Handler h = new android.os.Handler(getMainLooper());
                    int d1 = i.getIntExtra("d1", 1), d2 = i.getIntExtra("d2", -1);
                    int ms1 = i.getIntExtra("ms1", 1500), ms2 = i.getIntExtra("ms2", 250);
                    zoom.press(d1);
                    h.postDelayed(() -> { zoom.release(d1); zoom.press(d2); }, ms1);
                    h.postDelayed(() -> zoom.release(d2), ms1 + ms2);
                } else if ("replay".equals(mode)) {
                    // Segmente lipite (2 ms între ele): "1:120,-1:196,1:280" = dir:ms.
                    android.os.Handler h = new android.os.Handler(getMainLooper());
                    long t = 0;
                    for (String part : i.getStringExtra("p").split(",")) {
                        String[] x = part.split(":");
                        final int d = Integer.parseInt(x[0]);
                        if (d != 0) h.postDelayed(() -> zoom.press(d), t);     // 0 = pauză
                        t += Integer.parseInt(x[1]);
                        if (d != 0) h.postDelayed(() -> zoom.release(d), t);
                        t += d != 0 ? 2 : 0;
                    }
                } else if ("cont".equals(mode)) {
                    testCont(i.getIntExtra("gap", 250), i.getIntExtra("ms", 200));
                } else if ("pinch".equals(mode)) {
                    testPinch(i.getIntExtra("from", 300), i.getIntExtra("to", 600),
                            i.getIntExtra("ms", 400), i.getIntExtra("ypct", 45));
                }
            }
        };
        // Doar cine are permisiunea DUMP (calculatorul, prin cablu): alte aplicații n-au voie.
        registerReceiver(r, new android.content.IntentFilter("ro.claude.osmobridge.TEST"),
                android.Manifest.permission.DUMP, null, android.content.Context.RECEIVER_EXPORTED);
    }

    /** Foaie invizibilă care primește degetele virtuale și notează distanța dintre ele la fiecare moment. */
    private void touchSheet(int ms) {
        android.view.WindowManager wm = getSystemService(android.view.WindowManager.class);
        StringBuilder sb = new StringBuilder();
        android.view.View v = new android.view.View(this);
        v.setOnTouchListener((x, e) -> {
            if (e.getPointerCount() < 2) { sb.append(e.getEventTime()).append(" 0\n"); return true; }
            for (int k = 0; k < e.getHistorySize(); k++) sb.append(e.getHistoricalEventTime(k)).append(' ').append(Math.hypot(
                    e.getHistoricalX(0, k) - e.getHistoricalX(1, k), e.getHistoricalY(0, k) - e.getHistoricalY(1, k))).append('\n');
            sb.append(e.getEventTime()).append(' ').append(Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)))
                    .append(e.getActionMasked() == android.view.MotionEvent.ACTION_MOVE ? "" : " a" + e.getActionMasked()).append('\n');
            return true;
        });
        wm.addView(v, new android.view.WindowManager.LayoutParams(-1, -1,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, android.graphics.PixelFormat.TRANSLUCENT));
        recHandler.postDelayed(() -> {
            wm.removeView(v);
            try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File(getFilesDir(), "foaie.txt"))) { w.write(sb.toString()); }
            catch (Exception ignored) { }
        }, ms);
    }

    /** Două bucăți legate cu continueStroke: 300→500, apoi după `gap` ms 500→900. */
    private void testCont(int gap, int ms) {
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        getSystemService(android.hardware.display.DisplayManager.class)
                .getDisplay(0).getRealMetrics(m);
        float cx = m.widthPixels / 2f, cy = m.heightPixels * 0.45f;
        android.graphics.Path a1 = new android.graphics.Path(); a1.moveTo(cx - 150, cy); a1.lineTo(cx - 250, cy);
        android.graphics.Path b1 = new android.graphics.Path(); b1.moveTo(cx + 150, cy); b1.lineTo(cx + 250, cy);
        android.accessibilityservice.GestureDescription.StrokeDescription sa =
                new android.accessibilityservice.GestureDescription.StrokeDescription(a1, 0, ms, true);
        android.accessibilityservice.GestureDescription.StrokeDescription sb =
                new android.accessibilityservice.GestureDescription.StrokeDescription(b1, 0, ms, true);
        long t0 = android.os.SystemClock.uptimeMillis();
        GestureResultCallback cb1 = new GestureResultCallback() {
            @Override public void onCompleted(android.accessibilityservice.GestureDescription gd) {
                DebugLog.w("cont #1 COMPLET " + (android.os.SystemClock.uptimeMillis() - t0)); }
            @Override public void onCancelled(android.accessibilityservice.GestureDescription gd) {
                DebugLog.w("cont #1 ANULAT " + (android.os.SystemClock.uptimeMillis() - t0)); }
        };
        DebugLog.w("cont #1 ok=" + dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                .addStroke(sa).addStroke(sb).build(), cb1, null));
        new android.os.Handler(getMainLooper()).postDelayed(() -> {
            android.graphics.Path a2 = new android.graphics.Path(); a2.moveTo(cx - 250, cy); a2.lineTo(cx - 450, cy);
            android.graphics.Path b2 = new android.graphics.Path(); b2.moveTo(cx + 250, cy); b2.lineTo(cx + 450, cy);
            GestureResultCallback cb2 = new GestureResultCallback() {
                @Override public void onCompleted(android.accessibilityservice.GestureDescription gd) {
                    DebugLog.w("cont #2 COMPLET " + (android.os.SystemClock.uptimeMillis() - t0)); }
                @Override public void onCancelled(android.accessibilityservice.GestureDescription gd) {
                    DebugLog.w("cont #2 ANULAT " + (android.os.SystemClock.uptimeMillis() - t0)); }
            };
            DebugLog.w("cont #2 ok=" + dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(sa.continueStroke(a2, 0, ms, false))
                    .addStroke(sb.continueStroke(b2, 0, ms, false)).build(), cb2, null));
        }, gap);
    }

    private void dumpNodes(AccessibilityNodeInfo n, int depth) {
        if (n == null) { if (depth == 0) DebugLog.w("nod: fara fereastra"); return; }
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        if (n.getText() != null || n.getContentDescription() != null || n.isClickable())
            DebugLog.w("nod " + n.getViewIdResourceName() + " | " + n.getText() + " | " + n.getContentDescription()
                    + " | click=" + n.isClickable() + " sel=" + n.isSelected() + " viz=" + n.isVisibleToUser() + " " + r.toShortString());
        for (int k = 0; k < n.getChildCount(); k++) dumpNodes(n.getChild(k), depth + 1);
    }

    private void testPinch(int from, int to, int ms, int ypct) {
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        getSystemService(android.hardware.display.DisplayManager.class)
                .getDisplay(0).getRealMetrics(m);
        float cx = m.widthPixels / 2f, cy = m.heightPixels * ypct / 100f;
        android.graphics.Path a = new android.graphics.Path();
        a.moveTo(cx - from / 2f, cy);
        a.lineTo(cx - to / 2f, cy);
        android.graphics.Path b = new android.graphics.Path();
        b.moveTo(cx + from / 2f, cy);
        b.lineTo(cx + to / 2f, cy);
        android.accessibilityservice.GestureDescription g =
                new android.accessibilityservice.GestureDescription.Builder()
                        .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(a, 0, ms))
                        .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(b, 0, ms))
                        .build();
        long t0 = android.os.SystemClock.uptimeMillis();
        boolean ok = dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(android.accessibilityservice.GestureDescription gd) {
                DebugLog.w("test pinch COMPLET dupa " + (android.os.SystemClock.uptimeMillis() - t0));
            }
            @Override public void onCancelled(android.accessibilityservice.GestureDescription gd) {
                DebugLog.w("test pinch ANULAT dupa " + (android.os.SystemClock.uptimeMillis() - t0));
            }
        }, null);
        DebugLog.w("test pinch trimis ok=" + ok);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        CharSequence pkg = e.getPackageName();
        if (pkg == null || zoom == null) return;
        String p = pkg.toString();
        if (CAMERA_PKG.equals(p)) recordingMaybeStarted();
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) frontMaybeChanged();
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        addShield();                     // dacă tocmai a primit permisiunea
        if (CAMERA_PKG.equals(p)) return;
        // O fereastră străină peste cameră (notificare, volum) nu oprește zoomul; doar plecarea din
        // cameră. Ne uităm încă o dată după ce se termină trecerea, ca să nu facem zoom în altă parte.
        cancelIfAway();
        recHandler.postDelayed(this::cancelIfAway, 350);
    }

    /** S-a schimbat fereastra: cerem rotița când camera Honor e în față și o lăsăm când pleci din ea. */
    private void frontMaybeChanged() {
        recHandler.removeCallbacks(frontCheck);
        recHandler.postDelayed(frontCheck, 100);
        recHandler.postDelayed(frontCheck, 900);
    }

    private final Runnable frontCheck = this::checkFront;
    private boolean wheelAsked;
    private final Runnable wheelOff = () -> {
        wheelAsked = false;
        dji.setWheel(false);
        zoom.releaseKeys();
    };

    private void checkFront() {
        if (!running) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        if (CAMERA_PKG.equals(String.valueOf(root.getPackageName()))) {
            recHandler.removeCallbacks(wheelOff);
            awaySince = 0;
            if (!wheelAsked) zoom.releaseKeys();     // de aici tastele tac: niciuna să nu rămână apăsată
            wheelAsked = true;
            dji.setWheel(Prefs.smoothZoom(this));
        } else if (awaySince == 0 && recSince == 0) {     // notificările trase în jos nu contează 3 secunde
            awaySince = 1;
            recHandler.postDelayed(wheelOff, 3000);
        }
    }

    private int awaySince;

    private void cancelIfAway() {
        if (!running) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        // Fără fereastră citibilă nu știm nimic (se întâmplă o clipă la animații): nu oprim.
        if (root != null && !CAMERA_PKG.equals(String.valueOf(root.getPackageName()))) zoom.cancel();
    }

    /** Ce aplicație e acum în față, citit direct din fereastra activă. */
    private boolean cameraInFront() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        CharSequence p = root.getPackageName();
        return p != null && CAMERA_PKG.contentEquals(p);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent ev) {
        int code = ev.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            recordingMaybeStarted();
        }
        if (DebugLog.verbose) DebugLog.w("key " + KeyEvent.keyCodeToString(code) + " act=" + ev.getAction()
                + " rep=" + ev.getRepeatCount()
                + " dev=" + (ev.getDevice() == null ? "?" : ev.getDevice().getName()));
        if (code != KeyEvent.KEYCODE_ZOOM_IN && code != KeyEvent.KEYCODE_ZOOM_OUT) return false;
        if (zoom == null || !Prefs.smoothZoom(this)) return false;
        if (dji != null && dji.appMode()) {      // avem rotița adevărată: tastele nu mai contează
            zoom.releaseKeys();
            return true;
        }
        if (!cameraInFront()) {
            DebugLog.w("tasta zoom, dar camera nu e in fata");
            return false;
        }

        noteWheel();
        int dir = code == KeyEvent.KEYCODE_ZOOM_IN ? +1 : -1;
        if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
            DebugLog.w("DOWN " + (dir > 0 ? "IN" : "OUT"));
            zoom.press(dir);
        } else if (ev.getAction() == KeyEvent.ACTION_UP) {
            DebugLog.w("UP " + (dir > 0 ? "IN" : "OUT"));
            zoom.release(dir);
        }
        return true;
    }

    @Override
    public void onInterrupt() {
        if (zoom != null) zoom.cancel();
    }

    @Override
    public void onDestroy() {
        running = false;
        recHandler.removeCallbacksAndMessages(null);
        if (dji != null) { dji.stop(); djiThread.quitSafely(); }
        if (zoom != null) zoom.cancel();
        if (shield != null) {
            try {
                getApplicationContext().getSystemService(android.view.WindowManager.class).removeView(shield);
            } catch (Exception ignored) {}
            shield = null;
        }
        if (pixel != null) {
            try {
                getSystemService(android.view.WindowManager.class).removeView(pixel);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }
}
