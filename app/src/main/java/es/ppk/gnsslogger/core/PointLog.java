package es.ppk.gnsslogger.core;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Registro de estacionamientos (puntos). Escribe dos ficheros:
 * <ul>
 *   <li>{@code *_puntos.csv}: tiempos en GPST (los del .pos de RTKLIB), para puntos_ppk.py.</li>
 *   <li>{@code *_emlid.csv}: formato de proyecto de Emlid Flow, para el modo
 *       «Stop &amp; Go with Emlid Flow» de Emlid Studio (tiempos en UTC).</li>
 * </ul>
 */
public final class PointLog {

    /** Cabecera de exportación CSV de Emlid Flow (no cambiar nombres ni orden). */
    static final String EMLID_HEADER = "Name,Code,Easting,Northing,Elevation,Description,Longitude,Latitude,"
            + "Ellipsoidal height,Origin,Tilt angle,Easting RMS,Northing RMS,Elevation RMS,Lateral RMS,"
            + "Antenna height,Antenna height units,Solution status,Averaging start,Averaging end,Samples,"
            + "PDOP,GDOP,Base easting,Base northing,Base elevation,Base longitude,Base latitude,"
            + "Base ellipsoidal height,Baseline,Mount point,CS name,GPS Satellites,GLONASS Satellites,"
            + "Galileo Satellites,BeiDou Satellites,QZSS Satellites";

    private final BufferedWriter w, emlid;

    private String name;
    private double antennaHeight;
    private Epoch start, lastEpoch;
    private int epochs;
    private final java.util.ArrayList<double[]> fixes = new java.util.ArrayList<>(); // lat, lon, h, accH, accV
    private int gps, glo, gal, bds, qzs; // satélites en la última época

    public PointLog(File f, File emlidFile) throws IOException {
        w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8));
        w.write("punto,inicio_gpst,fin_gpst,duracion_s,epocas,antena_m,lat_movil,lon_movil,h_movil,n_movil,precision_h_movil_m,precision_v_movil_m\n");
        w.flush();
        if (emlidFile != null) {
            emlid = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(emlidFile), StandardCharsets.UTF_8));
            emlid.write(EMLID_HEADER + "\n");
            emlid.flush();
        } else {
            emlid = null;
        }
    }

    public boolean isOpen() { return name != null; }
    public String currentName() { return name; }
    public int currentEpochs() { return epochs; }

    public double currentDurationS() {
        return (start == null || lastEpoch == null) ? 0 : lastEpoch.gpsSeconds() - start.gpsSeconds();
    }

    /** Abre un estacionamiento; empieza a contar desde la siguiente época. */
    public void open(String pointName, double antennaHeightM) {
        name = pointName.replace(',', '_').trim();
        antennaHeight = antennaHeightM;
        start = null; lastEpoch = null; epochs = 0;
        fixes.clear();
    }

    public void open(String pointName) { open(pointName, 0.0); }

    public void onEpoch(Epoch ep) {
        if (name == null) return;
        if (start == null) start = ep;
        lastEpoch = ep;
        epochs++;
        gps = glo = gal = bds = qzs = 0;
        for (Epoch.SatObs so : ep.sats.values()) {
            switch (so.sys) {
                case 'G': gps++; break;
                case 'R': glo++; break;
                case 'E': gal++; break;
                case 'C': bds++; break;
                case 'J': qzs++; break;
                default: break;
            }
        }
    }

    /**
     * Posición del propio móvil. En móviles sin fase ni doble frecuencia es la coordenada
     * final del punto (mediana de las posiciones del estacionamiento).
     * @param accH precisión horizontal que da Android (m, 68 %), NaN si no la hay
     * @param accV precisión vertical (m), NaN si no la hay
     */
    public void onLocation(double lat, double lon, double h, double accH, double accV) {
        if (name == null || start == null) return;
        fixes.add(new double[]{lat, lon, h, accH, accV});
    }

    public void onLocation(double lat, double lon, double h) { onLocation(lat, lon, h, Double.NaN, Double.NaN); }

    static double median(java.util.List<double[]> l, int k) {
        double[] v = l.stream().mapToDouble(a -> a[k]).filter(x -> !Double.isNaN(x)).sorted().toArray();
        if (v.length == 0) return Double.NaN;
        return v.length % 2 == 1 ? v[v.length / 2] : 0.5 * (v[v.length / 2 - 1] + v[v.length / 2]);
    }

    static String f(String fmt, double v) { return Double.isNaN(v) ? "" : String.format(Locale.ROOT, fmt, v); }

    /** Cierra el estacionamiento y devuelve una línea resumen (o null si no hubo épocas). */
    public String close() throws IOException {
        if (name == null) return null;
        String result = null;
        if (start != null) {
            boolean hasLoc = !fixes.isEmpty();
            double lat = median(fixes, 0), lon = median(fixes, 1), h = median(fixes, 2);
            w.write(String.format(Locale.ROOT, "%s,%s,%s,%.1f,%d,%.3f,%s,%s,%s,%d,%s,%s\n", name,
                    start.gpstString(), lastEpoch.gpstString(), currentDurationS(), epochs,
                    antennaHeight, f("%.9f", lat), f("%.9f", lon), f("%.3f", h), fixes.size(),
                    f("%.2f", median(fixes, 3)), f("%.2f", median(fixes, 4))));
            w.flush();
            if (emlid != null) writeEmlid(lat, lon, h, hasLoc);
            result = String.format(Locale.ROOT, "%s: %.0f s, %d épocas", name, currentDurationS(), epochs);
        }
        name = null;
        return result;
    }

    private void writeEmlid(double lat, double lon, double h, boolean hasLoc) throws IOException {
        String e = "", n = "", z = "", cs = "";
        if (hasLoc) {
            double[] u = Utm.fromLatLon(lat, lon, 0);
            e = String.format(Locale.ROOT, "%.3f", u[1]);
            n = String.format(Locale.ROOT, "%.3f", u[2]);
            z = String.format(Locale.ROOT, "%.3f", h - antennaHeight); // altura elipsoidal de la marca
            cs = "ETRS89 / UTM zone " + (int) u[0] + "N";
        }
        int leap = ObsBuilder.leapSeconds;
        String ini = start.utcEmlidString(leap);
        // Emlid Studio exige que el intervalo dure al menos 1 s
        String fin = (lastEpoch.gpsSeconds() - start.gpsSeconds() >= 1.0)
                ? lastEpoch.utcEmlidString(leap)
                : new Epoch(start.week, start.towNanos + 1_000_000_000L, start.fracNanos).utcEmlidString(leap);
        String[] f = {
                name, "", e, n, z, "Estacionamiento GnssPpkLogger",
                hasLoc ? String.format(Locale.ROOT, "%.9f", lon) : "",
                hasLoc ? String.format(Locale.ROOT, "%.9f", lat) : "",
                hasLoc ? String.format(Locale.ROOT, "%.3f", h - antennaHeight) : "",
                "Global", "", "", "", "", "",
                String.format(Locale.ROOT, "%.3f", antennaHeight), "m", "SINGLE",
                ini, fin, String.valueOf(epochs),
                "", "", "", "", "", "", "", "", "", "", cs,
                String.valueOf(gps), String.valueOf(glo), String.valueOf(gal), String.valueOf(bds), String.valueOf(qzs)
        };
        emlid.write(String.join(",", f) + "\n");
        emlid.flush();
    }

    public void finish() throws IOException {
        close();
        w.close();
        if (emlid != null) emlid.close();
    }
}
