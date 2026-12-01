package es.ppk.gnsslogger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

import java.util.Locale;

/**
 * Indicador de replanteo: flecha hacia el punto (relativa a la orientación del
 * móvil si hay brújula; si no, hacia el norte de la pantalla) y distancia.
 * Cerca del punto (dentro de la tolerancia) muestra una diana verde con el
 * desplazamiento a escala.
 */
public class StakeoutView extends View {

    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint small = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    private boolean hasTarget;
    private double distance, bearing, heading = Double.NaN, dNorth, dEast, accuracy, tolerance = 1.0;

    public StakeoutView(Context c) { super(c); init(); }
    public StakeoutView(Context c, AttributeSet a) { super(c, a); init(); }

    private void init() {
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(4f);
        ring.setColor(Color.GRAY);
        arrow.setStyle(Paint.Style.FILL);
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
        small.setTextAlign(Paint.Align.CENTER);
        small.setColor(Color.DKGRAY);
        dot.setStyle(Paint.Style.FILL);
    }

    /** heading en grados respecto al norte geográfico, o NaN si no hay brújula. */
    public void update(double distance, double bearing, double dNorth, double dEast,
                       double heading, double accuracy, double tolerance) {
        this.hasTarget = true;
        this.distance = distance;
        this.bearing = bearing;
        this.dNorth = dNorth;
        this.dEast = dEast;
        this.heading = heading;
        this.accuracy = accuracy;
        this.tolerance = tolerance;
        invalidate();
    }

    public void clear() {
        hasTarget = false;
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        setMeasuredDimension(width, (int) (width * 0.85f));
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) * 0.42f;
        text.setTextSize(r * 0.28f);
        small.setTextSize(r * 0.11f);

        c.drawCircle(cx, cy, r, ring);
        if (!hasTarget) {
            c.drawText("Sin punto objetivo", cx, cy, small);
            return;
        }
        boolean compass = !Double.isNaN(heading);
        // Ángulo de dibujo: 0 = hacia arriba de la pantalla
        double ang = compass ? bearing - heading : bearing;

        if (distance <= tolerance * 3) {
            // Modo diana: el punto objetivo es el centro; el móvil, el punto azul.
            float scale = r / (float) (tolerance * 3);
            ring.setColor(Color.LTGRAY);
            c.drawCircle(cx, cy, (float) tolerance * scale, ring);
            c.drawCircle(cx, cy, (float) tolerance * 2 * scale, ring);
            ring.setColor(Color.GRAY);
            dot.setColor(distance <= tolerance ? Color.rgb(0, 160, 60) : Color.rgb(230, 140, 0));
            c.drawCircle(cx, cy, r * 0.05f, dot);
            // Posición del móvil respecto al objetivo (girada si hay brújula)
            double rot = compass ? Math.toRadians(heading) : 0; // pantalla = mundo girado -heading
            double e = -dEast, n = -dNorth; // móvil respecto al punto
            double x = e * Math.cos(rot) - n * Math.sin(rot);
            double y = e * Math.sin(rot) + n * Math.cos(rot);
            dot.setColor(Color.rgb(30, 100, 230));
            c.drawCircle(cx + (float) (x * scale), cy - (float) (y * scale), r * 0.07f, dot);
            text.setColor(distance <= tolerance ? Color.rgb(0, 140, 50) : Color.rgb(200, 110, 0));
            c.drawText(fmtDist(distance), cx, cy + r + text.getTextSize() * 0.3f - r * 0.05f, small);
            if (distance <= tolerance) {
                c.drawText("EN EL PUNTO", cx, cy - r * 0.55f, text);
            }
        } else {
            arrow.setColor(Color.rgb(30, 100, 230));
            c.save();
            c.rotate((float) ang, cx, cy);
            path.reset();
            path.moveTo(cx, cy - r * 0.95f);
            path.lineTo(cx + r * 0.28f, cy - r * 0.45f);
            path.lineTo(cx + r * 0.10f, cy - r * 0.45f);
            path.lineTo(cx + r * 0.10f, cy - r * 0.05f);
            path.lineTo(cx - r * 0.10f, cy - r * 0.05f);
            path.lineTo(cx - r * 0.10f, cy - r * 0.45f);
            path.lineTo(cx - r * 0.28f, cy - r * 0.45f);
            path.close();
            c.drawPath(path, arrow);
            c.restore();
            text.setColor(Color.BLACK);
            c.drawText(fmtDist(distance), cx, cy + r * 0.45f, text);
        }
        // Norte
        if (compass) {
            c.save();
            c.rotate((float) -heading, cx, cy);
            small.setColor(Color.RED);
            c.drawText("N", cx, cy - r - small.getTextSize() * 0.3f, small);
            small.setColor(Color.DKGRAY);
            c.restore();
        } else {
            c.drawText("N ↑ (sin brújula: arriba = norte)", cx, h - small.getTextSize() * 0.4f, small);
        }
        if (accuracy > 0) {
            c.drawText(String.format(Locale.ROOT, "precisión GPS ±%.1f m", accuracy),
                    cx, small.getTextSize() * 1.1f, small);
        }
    }

    static String fmtDist(double d) {
        if (d >= 1000) return String.format(Locale.ROOT, "%.2f km", d / 1000);
        if (d >= 10) return String.format(Locale.ROOT, "%.0f m", d);
        return String.format(Locale.ROOT, "%.2f m", d);
    }
}
