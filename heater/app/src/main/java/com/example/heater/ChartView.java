package com.example.heater;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import java.util.Locale;

/**
 * Minimal line chart of a {@link TimeSeries} over the last few minutes ("now" is the right
 * edge). Tap to cycle the time window. No dependencies.
 */
public class ChartView extends View {
    /** Selectable time windows in minutes; the last one is the maximum (1 hour). */
    public static final int[] WINDOWS_MIN = {5, 15, 30, 60};
    /** Samples further apart than this are not joined by a line (connection gap). */
    private static final long GAP_MS = 8000;

    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint();
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint boldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float dp;

    private TimeSeries series;
    private String title = "";
    private String unit = "";
    private float minSpan = 10f;
    private int windowMin = 15;
    private WindowListener listener;

    /** Called when the user taps the chart to pick the next window. */
    public interface WindowListener {
        void onWindowChanged(int minutes);
    }

    public ChartView(Context context) {
        this(context, null);
    }

    public ChartView(Context context, AttributeSet attrs) {
        super(context, attrs);
        dp = context.getResources().getDisplayMetrics().density;
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(2f * dp);
        linePaint.setStrokeJoin(Paint.Join.ROUND);
        gridPaint.setColor(0xFFE0E0E0);
        gridPaint.setStrokeWidth(1f);
        textPaint.setColor(0xFF757575);
        textPaint.setTextSize(sp(11));
        boldPaint.setColor(0xFF212121);
        boldPaint.setTextSize(sp(14));
        boldPaint.setFakeBoldText(true);
        setOnClickListener(v -> {
            int next = nextWindow(windowMin);
            if (listener != null) listener.onWindowChanged(next); else setWindowMinutes(next);
        });
    }

    private static int nextWindow(int current) {
        for (int i = 0; i < WINDOWS_MIN.length; i++) {
            if (WINDOWS_MIN[i] == current) return WINDOWS_MIN[(i + 1) % WINDOWS_MIN.length];
        }
        return WINDOWS_MIN[0];
    }

    private static String windowLabel(int minutes) {
        return minutes >= 60 ? "-" + (minutes / 60) + " h" : "-" + minutes + " min";
    }

    /** Sets the time window shown (one of {@link #WINDOWS_MIN}). */
    public void setWindowMinutes(int minutes) {
        windowMin = minutes;
        invalidate();
    }

    public void setWindowListener(WindowListener l) {
        listener = l;
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }

    /** minSpan: smallest value range shown on the y axis, so a flat line is not stretched. */
    public void configure(String title, String unit, int color, float minSpan, TimeSeries series) {
        this.title = title;
        this.unit = unit;
        this.minSpan = minSpan;
        this.series = series;
        linePaint.setColor(color);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float left = 46 * dp, right = getWidth() - 10 * dp;
        float top = 30 * dp, bottom = getHeight() - 22 * dp;
        c.drawText(title, 10 * dp, 20 * dp, boldPaint);
        if (series == null || right <= left || bottom <= top) return;

        long now = System.currentTimeMillis();
        long span = windowMin * 60_000L;
        long t0 = now - span;

        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE, last = 0;
        int n = 0;
        for (int i = 0; i < series.size(); i++) {
            if (series.timeAt(i) < t0) continue;
            float v = series.valueAt(i);
            min = Math.min(min, v);
            max = Math.max(max, v);
            last = v;
            n++;
        }
        if (n == 0) {
            textPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText("no data yet", (left + right) / 2, (top + bottom) / 2, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
            return;
        }
        float lo = min, hi = max, pad = (max - min) * 0.1f;
        lo -= pad;
        hi += pad;
        if (hi - lo < minSpan) {
            float mid = (hi + lo) / 2;
            lo = mid - minSpan / 2;
            hi = mid + minSpan / 2;
        }

        // grid and y labels
        textPaint.setTextAlign(Paint.Align.RIGHT);
        for (int k = 0; k <= 3; k++) {
            float y = bottom - (bottom - top) * k / 3f;
            c.drawLine(left, y, right, y, gridPaint);
            c.drawText(String.format(Locale.US, "%.0f", lo + (hi - lo) * k / 3f),
                    left - 4 * dp, y + 4 * dp, textPaint);
        }
        // x labels
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(windowLabel(windowMin), left, getHeight() - 6 * dp, textPaint);
        textPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText("tap: change window", (left + right) / 2, getHeight() - 6 * dp, textPaint);
        textPaint.setTextAlign(Paint.Align.RIGHT);
        c.drawText("now", right, getHeight() - 6 * dp, textPaint);
        textPaint.setTextAlign(Paint.Align.LEFT);

        // line
        path.reset();
        long prev = 0;
        for (int i = 0; i < series.size(); i++) {
            long t = series.timeAt(i);
            if (t < t0) continue;
            float x = left + (t - t0) / (float) span * (right - left);
            float y = bottom - (series.valueAt(i) - lo) / (hi - lo) * (bottom - top);
            if (prev == 0 || t - prev > GAP_MS) path.moveTo(x, y); else path.lineTo(x, y);
            prev = t;
        }
        c.drawPath(path, linePaint);

        boldPaint.setTextAlign(Paint.Align.RIGHT);
        c.drawText(String.format(Locale.US, "%.0f %s", last, unit), right, 20 * dp, boldPaint);
        boldPaint.setTextAlign(Paint.Align.LEFT);
    }
}
