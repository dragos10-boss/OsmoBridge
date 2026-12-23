package ro.claude.osmobridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Scala de zoom, gradată ca un inel de obiectiv: treptele la care sare apăsarea rotiței. */
final class ZoomScaleView extends View {
    private static final double[] STOPS = {0.5, 1, 2, 3.7, 7.4, 10, 14.8};

    /** 0,5 sau 0.5, după limba telefonului. */
    private static String name(double v) {
        return new java.text.DecimalFormat("0.#").format(v);
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float d, sp;

    ZoomScaleView(Context c) {
        super(c);
        d = getResources().getDisplayMetrics().density;
        sp = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 1,
                getResources().getDisplayMetrics());
        setContentDescription(c.getString(R.string.scale_desc));
    }

    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(30 * d + 18 * sp));
    }

    private float x(double zoom) {
        float pad = 16 * sp;
        double t = Math.log(zoom / 0.5) / Math.log(14.8 / 0.5);
        return (float) (pad + t * (getWidth() - 2 * pad));
    }

    @Override
    protected void onDraw(Canvas c) {
        p.setStrokeCap(Paint.Cap.ROUND);
        // Gradații mici, egale ca raport de zoom (ca pe un obiectiv).
        p.setColor(getContext().getColor(R.color.line));
        p.setStrokeWidth(1.5f * d);
        for (int i = 0; i <= 40; i++) {
            float x = x(0.5 * Math.pow(14.8 / 0.5, i / 40.0));
            c.drawLine(x, 10 * d, x, 18 * d, p);
        }
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(14 * sp);
        for (int i = 0; i < STOPS.length; i++) {
            float x = x(STOPS[i]);
            p.setColor(getContext().getColor(R.color.mark));
            p.setStrokeWidth(3 * d);
            c.drawLine(x, 4 * d, x, 18 * d, p);
            p.setColor(getContext().getColor(R.color.ink));
            c.drawText(name(STOPS[i]), x, 24 * d + 13 * sp, p);
        }
    }
}
