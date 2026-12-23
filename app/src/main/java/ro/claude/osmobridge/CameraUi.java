package ro.claude.osmobridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Citește și apasă butoanele camerei Honor după numele lor interne, nu după poziția pe ecran. */
final class CameraUi {
    private static final Pattern NUM = Pattern.compile("(\\d+(?:[.,]\\d+)?)");
    private static final String CURRENT = OsmoService.CAMERA_PKG + ":id/quick_choice_zoom_tips";

    static final class Slot { double value; boolean current; Rect r = new Rect(); }

    private final AccessibilityService svc;
    private final ZoomEngine zoom;
    private final Handler h = new Handler(Looper.getMainLooper());

    CameraUi(AccessibilityService svc, ZoomEngine zoom) {
        this.svc = svc;
        this.zoom = zoom;
    }

    /** Butoanele de zoom (0,5 / 1 / 2 / 3,7 …), de la stânga la dreapta. */
    List<Slot> slots() {
        List<Slot> out = new ArrayList<>();
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return out;
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText("Zoom")) {
            CharSequence d = n.getContentDescription();
            if (d == null || !n.isVisibleToUser()) continue;
            Matcher m = NUM.matcher(d);
            if (!m.find()) continue;
            Slot s = new Slot();
            s.value = Double.parseDouble(m.group(1).replace(',', '.'));
            s.current = CURRENT.equals(n.getViewIdResourceName());
            n.getBoundsInScreen(s.r);
            out.add(s);
        }
        out.sort((a, b) -> a.r.top != b.r.top ? a.r.top - b.r.top : a.r.left - b.r.left);
        return out;
    }

    private AccessibilityNodeInfo byId(String id) {
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return null;
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(OsmoService.CAMERA_PKG + ":id/" + id))
            if (n.isVisibleToUser()) return n;
        return null;
    }

    /** Butonul „fotografie în videoclip” există pe ecran doar cât se filmează. */
    boolean recording() { return byId("btn_capture") != null || byId("btn_stop") != null; }

    /** Butonul mare al camerei: poză, pornirea sau oprirea filmării. */
    void shutter() {
        if (recording()) { stopRecording(2); return; }
        boolean ok = press(byId("shutter_button"));
        DebugLog.w("declansator apasat de noi: " + ok);
    }

    /**
     * Cât se filmează, butonul mare e înlocuit de două: „Oprire” (btn_stop) și „Pauză” (btn_pause),
     * unul lângă altul. Apăsăm „Oprire” după nume; dacă filmarea merge în continuare, îl atingem.
     */
    private void stopRecording(int tries) {
        AccessibilityNodeInfo stop = byId("btn_stop_layout");
        if (stop == null) stop = byId("btn_stop");
        if (stop == null) return;                      // s-a oprit
        boolean ok;
        if (tries > 1) {
            ok = press(stop);
        } else {
            Rect r = new Rect();
            stop.getBoundsInScreen(r);
            zoom.cancel();
            h.postDelayed(() -> tap(r.centerX(), r.centerY()), 40);
            ok = true;
        }
        DebugLog.w("opresc filmarea: " + (tries > 1 ? "buton " : "atingere ") + ok);
        if (tries > 1) h.postDelayed(() -> stopRecording(tries - 1), 1200);
    }

    // ---- rafală: ținem apăsat butonul mare cât ții apăsat butonul gimbalului
    private GestureDescription.StrokeDescription hold;
    private float holdX, holdY;
    private boolean holding;
    private int holdN;

    void burst(boolean on) {
        if (!on) { holding = false; return; }
        AccessibilityNodeInfo n = byId("shutter_button");
        if (n == null || holding || recording()) return;
        // În Videoclipuri butonul se numește „Înregistrare videoclip”: acolo nu există rafală.
        if (String.valueOf(n.getContentDescription()).toLowerCase(java.util.Locale.ROOT).contains("video")) return;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        holdX = r.centerX();
        holdY = r.centerY();
        zoom.cancel();
        holding = true;
        hold = null;
        holdN = 0;
        DebugLog.w("rafala: pornita");
        h.postDelayed(this::holdStep, 40);
    }

    /** O bucată de 100 ms de deget ținut pe buton; MagicOS cere puțină mișcare, deci tremură 3 px. */
    private void holdStep() {
        boolean last = !holding || holdN > 150;           // cel mult 15 secunde
        float a = holdN % 2 == 0 ? 0 : 3, b = 3 - a;
        Path p = new Path();
        p.moveTo(holdX + a, holdY);
        p.lineTo(holdX + b, holdY);
        hold = hold == null ? new GestureDescription.StrokeDescription(p, 0, 100, true)
                : hold.continueStroke(p, 0, last ? 20 : 100, !last);
        boolean ok = svc.dispatchGesture(new GestureDescription.Builder().addStroke(hold).build(), null, null);
        holdN++;
        if (last || !ok) {
            holding = false;
            hold = null;
            DebugLog.w("rafala: oprita dupa " + holdN + " bucati, ok=" + ok);
            return;
        }
        h.postDelayed(this::holdStep, 94);
    }

    /** Schimbă camera față/spate. */
    boolean flip() {
        boolean ok = press(byId("switch_control_default_button_icon"));
        DebugLog.w("schimb camera: " + ok);
        return ok;
    }

    /** Trece între Fotografie și Videoclipuri. */
    boolean togglePhotoVideo() {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(byId("mode_switcher"), all);
        AccessibilityNodeInfo photo = null, video = null;
        boolean inVideo = false;
        for (AccessibilityNodeInfo n : all) {
            if (n.getText() == null) continue;
            String t = n.getText().toString().toLowerCase(java.util.Locale.ROOT);
            String d = String.valueOf(n.getContentDescription()).toLowerCase(java.util.Locale.ROOT);
            // „Selectat” apare în descriere doar la modul curent.
            boolean sel = n.isSelected() || !d.startsWith(t.substring(0, Math.min(4, t.length())));
            if (t.startsWith("foto") || t.startsWith("photo")) photo = n;
            else if (t.startsWith("video")) { video = n; inVideo = sel; }
        }
        boolean ok = press(inVideo ? photo : video);
        DebugLog.w("foto/video: eram in video=" + inVideo + " apasat=" + ok);
        return ok;
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out) {
        if (n == null || out.size() > 200) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out);
    }

    /** Apasă nodul (sau primul părinte care se poate apăsa); dacă nu se poate, atinge ecranul acolo. */
    private boolean press(AccessibilityNodeInfo n) {
        if (n == null) return false;
        AccessibilityNodeInfo p = n;
        for (int k = 0; p != null && k < 4; k++, p = p.getParent())
            if (p.isClickable()) { if (p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true; break; }
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (r.isEmpty()) return false;
        tap(r.centerX(), r.centerY());
        return true;
    }

    /** Poză în timpul filmării. Zoomul în curs nu se oprește: butonul se apasă direct, fără atingere. */
    boolean photoWhileRecording() {
        AccessibilityNodeInfo n = byId("btn_capture");
        boolean ok = n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        DebugLog.w("poza in filmare: buton=" + (n != null) + " apasat=" + ok);
        return ok;
    }

    /** Zoomul afișat acum, sau -1 dacă nu se poate citi. */
    double currentZoom() {
        for (Slot s : slots()) if (s.current) return s.value;
        return -1;
    }

    /**
     * Trece la treapta următoare (dir=+1) sau anterioară (-1) față de `from`.
     * Până la ultimul buton apasă butonul camerei; peste el (10x, apoi maximul) face pinch.
     * Întoarce treapta aleasă sau -1.
     */
    double step(int dir, double from) {
        List<Slot> sl = slots();
        if (sl.isEmpty()) { DebugLog.w("trepte: nu vad butoanele de zoom"); return -1; }
        double cur = from;
        // Butonul zoomului curent arată valoarea curentă, nu treapta lui: o punem la loc.
        double[] base = {0.5, 1, 2, 3.7, 10};
        for (int i = 0; i < sl.size(); i++) {
            Slot s = sl.get(i);
            if (s.current) {
                if (cur <= 0) cur = s.value;
                if (sl.get(0).value < 0.95 || i == 0 && sl.size() >= 4) s.value = i < base.length ? base[i] : s.value;
            }
        }
        List<Double> stops = new ArrayList<>();
        for (Slot s : sl) stops.add(s.value);
        // Trepte în plus, peste butoanele camerei: 7,4 (2 × 3,7), 10 și 14,8 (4 × 3,7).
        // 15x e maximul în Video, deci 14,8 încape peste tot.
        if (sl.size() >= 4) for (double extra : new double[]{7.4, 10.0, 14.8}) {
            boolean have = false;
            for (double v : stops) if (Math.abs(v / extra - 1) < 0.03) have = true;
            if (!have) stops.add(extra);
        }
        java.util.Collections.sort(stops);
        double target = -1;
        if (dir > 0) { for (double v : stops) if (v > cur * 1.03) { target = v; break; } }
        else for (double v : stops) if (v < cur * 0.97) target = v;
        DebugLog.w("trepte: de la " + cur + " la " + target + " " + stops);
        if (target < 0) return cur;
        zoom.cancel();
        final int id = ++glideId;        // oprește corectura rămasă de la treapta dinainte
        final int moves = zoom.wheelMoves;
        for (Slot s : sl) if (s.value == target) {
            h.postDelayed(() -> tap(s.r.centerX(), s.r.centerY()), 60);
            return target;
        }
        final double t = target;
        h.postDelayed(() -> glideTo(t, 2, id, moves), 80);
        return target;
    }

    private int glideId;

    /** Corectează până la treaptă, dar renunță dacă între timp ai rotit rotița sau ai cerut altă treaptă. */
    private void glideTo(double target, int tries, int id, int moves) {
        if (id != glideId || moves != zoom.wheelMoves) return;
        double z = currentZoom();
        if (z <= 0 || Math.abs(z / target - 1) < 0.025) return;
        // Camera ignoră începutul unui pinch nou (~4%, măsurat): îl adăugăm.
        double log = Math.log(target / z);
        long ms = zoom.glide(log + 0.04 * Math.signum(log));
        if (tries > 0) h.postDelayed(() -> glideTo(target, tries - 1, id, moves), ms + 350);
    }

    void tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        svc.dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 50)).build(), null, null);
    }
}
