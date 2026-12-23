package ro.claude.osmobridge;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Ecranul aplicației: starea (serviciu, gimbal, protecție), reglajele zoomului și ce face fiecare buton. */
public class MainActivity extends Activity {
    private static final int FILL = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView headline, detail, action;
    private View dot;
    private LinearLayout shield;
    private LinearLayout tuning;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = column();
        col.setPadding(dp(16), dp(16), dp(16), dp(32));

        TextView title = text("OsmoBridge", 28, R.color.ink, true);
        title.setPadding(dp(4), dp(8), 0, dp(16));
        title.setAccessibilityHeading(true);
        col.addView(title);

        col.addView(statusCard());
        col.addView(shieldCard());

        // ---- rotirea rotiței
        LinearLayout turn = card();
        tuning = column();
        turn.addView(toggle(getString(R.string.smooth), getString(R.string.smooth_sub),
                Prefs.smoothZoom(this), Prefs.SMOOTH_ZOOM));
        tuning.addView(divider());
        tuning.addView(slider(getString(R.string.speed), Prefs.MIN_SPEED, Prefs.MAX_SPEED, 1, Prefs.zoomSpeed(this),
                String::valueOf,
                v -> getString(R.string.speed_sub),
                v -> save(Prefs.ZOOM_SPEED, v)));
        tuning.addView(divider());
        tuning.addView(slider(getString(R.string.delay), 0, Prefs.MAX_START_DELAY, 10, Prefs.startDelay(this),
                v -> num2(v / 1000.0) + " s",
                v -> v < 300 ? getString(R.string.delay_low)
                        : getString(R.string.delay_sub),
                v -> save(Prefs.START_DELAY, v)));
        turn.addView(tuning);
        col.addView(heading(getString(R.string.turn_head)));
        col.addView(turn);

        // ---- apăsarea rotiței
        LinearLayout press = card();
        press.addView(toggle(getString(R.string.steps), getString(R.string.steps_sub),
                Prefs.wheelSteps(this), Prefs.WHEEL_STEPS));
        ZoomScaleView scale = new ZoomScaleView(this);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(FILL, WRAP);
        sl.setMargins(dp(8), dp(4), dp(8), dp(16));
        press.addView(scale, sl);
        col.addView(heading(getString(R.string.press_head)));
        col.addView(press);

        // ---- butonul de filmare și Mimo
        LinearLayout rec = card();
        rec.addView(info(getString(R.string.rec_one), getString(R.string.rec_one_sub)));
        rec.addView(divider());
        rec.addView(info(getString(R.string.rec_two), getString(R.string.rec_two_sub)));
        col.addView(heading(getString(R.string.rec_head)));
        col.addView(rec);

        LinearLayout help = card();
        help.addView(info(getString(R.string.mimo), getString(R.string.mimo_sub)));
        help.addView(divider());
        help.addView(info(getString(R.string.unlock),
                getString(R.string.unlock_sub)));
        col.addView(heading(getString(R.string.help_head)));
        col.addView(help);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.addView(col, new ViewGroup.LayoutParams(FILL, WRAP));
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.addView(scroll, new ViewGroup.LayoutParams(FILL, FILL));
        // Sus ținem loc ferm pentru ceas; jos conținutul trece pe sub bara de gesturi.
        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets s = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(s.left, s.top, s.right, 0);
            scroll.setPadding(0, 0, 0, s.bottom);
            return WindowInsets.CONSUMED;
        });
        getWindow().setDecorFitsSystemWindows(false);
        setContentView(root);
        dimTuning();
        askPermissions();
    }

    /** Bluetooth („dispozitive din apropiere”) ca să găsim gimbalul; notificarea ține serviciul pornit. */
    private void askPermissions() {
        java.util.List<String> need = new java.util.ArrayList<>();
        for (String p : new String[]{android.Manifest.permission.BLUETOOTH_CONNECT, "android.permission.POST_NOTIFICATIONS"})
            if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) need.add(p);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    @Override
    protected void onResume() {
        super.onResume();
        DebugLog.init(this);
        // Fără gimbal nu pornim nimic: serviciul pornește singur când se conectează.
        if (GimbalReceiver.gimbalPresent(this)) {
            ServiceSwitch.ensureRunningAsync(this, null);
            Watchdog.schedule(this);
        }
        refresh.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(refresh);
    }

    // ---------------------------------------------------------------- starea

    private int shown = -1;
    private final Runnable refresh = this::refreshStatus;

    private void refreshStatus() {
        h.postDelayed(refresh, 1000);
        shield.setVisibility(Settings.canDrawOverlays(this) ? View.GONE : View.VISIBLE);
        int s = OsmoService.gimbalConnected() ? 2 : GimbalReceiver.gimbalPresent(this) && !OsmoService.isRunning() ? 0 : 1;
        if (s == shown) return;
        shown = s;
        headline.setText(new String[]{getString(R.string.st_off), getString(R.string.st_wait), getString(R.string.st_ok)}[s]);
        detail.setText(new String[]{
                getString(R.string.st_off_sub),
                getString(R.string.st_wait_sub),
                getString(R.string.st_ok_sub)}[s]);
        action.setText(new String[]{getString(R.string.open_acc), getString(R.string.open_bt), getString(R.string.open_cam)}[s]);
        dot.getBackground().setTint(getColor(s == 2 ? R.color.ok : R.color.warn));
    }

    private void onAction() {
        Intent i;
        if (shown == 0) i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        else if (shown == 1) i = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        else i = getPackageManager().getLaunchIntentForPackage(OsmoService.CAMERA_PKG);
        if (i == null) i = new Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        startActivity(i);
    }

    private View statusCard() {
        LinearLayout c = card();
        c.setPadding(dp(20), dp(20), dp(20), dp(20));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(this);
        GradientDrawable o = new GradientDrawable();
        o.setShape(GradientDrawable.OVAL);
        o.setColor(0xFFFFFFFF);
        dot.setBackground(o);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(12), dp(12));
        dl.setMarginEnd(dp(12));
        row.addView(dot, dl);
        headline = text("", 22, R.color.ink, true);
        headline.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        row.addView(headline);
        c.addView(row);
        detail = text("", 15, R.color.ink2, false);
        detail.setPadding(0, dp(6), 0, dp(16));
        c.addView(detail);
        action = button("", true);
        action.setOnClickListener(v -> onAction());
        c.addView(action, new LinearLayout.LayoutParams(FILL, WRAP));
        return c;
    }

    private View shieldCard() {
        shield = card();
        shield.setPadding(dp(20), dp(20), dp(20), dp(20));
        ((LinearLayout.LayoutParams) shield.getLayoutParams()).topMargin = dp(12);
        shield.addView(text(getString(R.string.shield), 17, R.color.warn, true));
        TextView t = text(getString(R.string.shield_sub), 15, R.color.ink2, false);
        t.setPadding(0, dp(6), 0, dp(16));
        shield.addView(t);
        TextView b = button(getString(R.string.shield_btn), false);
        b.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + getPackageName()))));
        shield.addView(b, new LinearLayout.LayoutParams(FILL, WRAP));
        return shield;
    }

    // ---------------------------------------------------------------- piesele ecranului

    private View toggle(String title, String sub, boolean on, String key) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(16), dp(20), dp(16));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(getColor(R.color.line)), null, round(0xFFFFFFFF, 20)));
        LinearLayout t = column();
        t.addView(text(title, 17, R.color.ink, true));
        t.addView(text(sub, 14, R.color.ink2, false));
        row.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1));
        Switch s = new Switch(this);
        int[][] st = {{android.R.attr.state_checked}, {}};
        s.setThumbTintList(new ColorStateList(st, new int[]{getColor(R.color.fill), getColor(R.color.ink2)}));
        s.setTrackTintList(new ColorStateList(st, new int[]{getColor(R.color.fill), getColor(R.color.line)}));
        s.setChecked(on);
        s.setContentDescription(title);
        s.setOnCheckedChangeListener((v, c) -> {
            Prefs.get(this).edit().putBoolean(key, c).apply();
            dimTuning();
        });
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(WRAP, WRAP);
        l.setMarginStart(dp(16));
        row.addView(s, l);
        row.setOnClickListener(v -> s.toggle());
        row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return row;
    }

    /** Glisor cu − și + pentru reglaj exact; sub titlu scrie ce înseamnă valoarea. */
    private View slider(String title, int min, int max, int step, int value,
                        IntFunction<String> label, IntFunction<String> meaning, IntConsumer onChange) {
        LinearLayout c = column();
        c.setPadding(dp(20), dp(16), dp(20), dp(8));
        LinearLayout top = new LinearLayout(this);
        top.addView(text(title, 17, R.color.ink, true), new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView val = text(label.apply(value), 17, R.color.accent, true);
        val.setFontFeatureSettings("tnum");
        top.addView(val);
        c.addView(top);
        TextView sub = text(meaning.apply(value), 14, R.color.ink2, false);
        c.addView(sub);

        SeekBar bar = new SeekBar(this);
        bar.setMax((max - min) / step);
        bar.setProgress((value - min) / step);
        ColorStateList a = ColorStateList.valueOf(getColor(R.color.fill));
        bar.setProgressTintList(a);
        bar.setThumbTintList(a);
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(getColor(R.color.ink2)));
        bar.setContentDescription(title);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                int v = min + p * step;
                val.setText(label.apply(v));
                sub.setText(meaning.apply(v));
                s.setStateDescription(label.apply(v));
                onChange.accept(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView less = round("−", getString(R.string.less, title)), more = round("+", getString(R.string.more, title));
        less.setOnClickListener(v -> bar.setProgress(bar.getProgress() - 1));
        more.setOnClickListener(v -> bar.setProgress(bar.getProgress() + 1));
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(WRAP, WRAP);
        rl.setMarginStart(-dp(4));
        row.addView(less, rl);
        row.addView(bar, new LinearLayout.LayoutParams(0, dp(48), 1));
        rl = new LinearLayout.LayoutParams(WRAP, WRAP);
        rl.setMarginEnd(-dp(4));
        row.addView(more, rl);
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(FILL, WRAP);
        l.topMargin = dp(4);
        c.addView(row, l);
        return c;
    }

    private View info(String title, String sub) {
        LinearLayout c = column();
        c.setPadding(dp(20), dp(14), dp(20), dp(14));
        c.addView(text(title, 16, R.color.ink, true));
        c.addView(text(sub, 14, R.color.ink2, false));
        return c;
    }

    /** Reglajele rotirii nu au efect cât zoomul lin e oprit. */
    private void dimTuning() {
        if (tuning == null) return;
        boolean on = Prefs.smoothZoom(this);
        tuning.setAlpha(on ? 1f : 0.4f);
        enable(tuning, on);
    }

    private static void enable(View v, boolean on) {
        v.setEnabled(on);
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++)
            enable(((ViewGroup) v).getChildAt(i), on);
    }

    private TextView heading(String s) {
        TextView t = text(s, 15, R.color.ink2, true);
        t.setPadding(dp(4), dp(28), 0, dp(8));
        t.setAccessibilityHeading(true);
        return t;
    }

    private LinearLayout column() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    private LinearLayout card() {
        LinearLayout c = column();
        c.setBackground(round(getColor(R.color.card), 20));
        c.setClipToOutline(true);
        c.setLayoutParams(new LinearLayout.LayoutParams(FILL, WRAP));
        return c;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(getColor(R.color.line));
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(FILL, Math.max(1, dp(1) / 2));
        l.setMargins(dp(20), 0, dp(20), 0);
        v.setLayoutParams(l);
        return v;
    }

    private TextView button(String s, boolean primary) {
        TextView t = text(s, 16, primary ? R.color.on_accent : R.color.accent, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(52));
        t.setPadding(dp(16), dp(8), dp(16), dp(8));
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),
                round(getColor(primary ? R.color.fill : R.color.soft), 14), null));
        asButton(t);
        return t;
    }

    private TextView round(String s, String what) {
        TextView t = text(s, 22, R.color.accent, false);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(48));
        t.setMinHeight(dp(48));
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),
                new android.graphics.drawable.InsetDrawable(round(getColor(R.color.soft), 20), dp(4)), null));
        t.setContentDescription(what);
        asButton(t);
        return t;
    }

    private static void asButton(View v) {
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View x,
                    android.view.accessibility.AccessibilityNodeInfo n) {
                super.onInitializeAccessibilityNodeInfo(x, n);
                n.setClassName("android.widget.Button");
            }
        });
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    private TextView text(String s, int sp, int color, boolean strong) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(getColor(color));
        if (strong) t.setTypeface(Typeface.create(Typeface.DEFAULT, 600, false));
        else t.setLineSpacing(0, 1.12f);
        return t;
    }

    private void save(String key, int v) {
        Prefs.get(this).edit().putInt(key, v).apply();
    }

    private static String num2(double v) { return String.format(Locale.getDefault(), "%.2f", v); }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
