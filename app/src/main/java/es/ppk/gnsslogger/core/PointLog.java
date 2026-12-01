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
    private double sLat, sLon, sH;
    private int nLoc;
    private int gps, glo, gal, bds, qzs; // satélites en la última época

    public PointLog(File f, File emlidFile) throws IOException {
        w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8));
        w.write("punto,inicio_gpst,fin_gpst,duracion_s,epocas,antena_m,lat_movil,lon_movil,h_movil\n");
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
        sLat = sLon = sH = 0; nLoc = 0;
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

    /** Posición del propio móvil (solo orientativa, para comparar con la PPK). */
    public void onLocation(double lat, double lon, double h) {
        if (name == null) return;
        sLat += lat; sLon += lon; sH += h; nLoc++;
    }

    /** Cierra el estacionamiento y devuelve una línea resumen (o null si no hubo épocas). */
    public String close() throws IOException {
        if (name == null) return null;
        String result = null;
        if (start != null) {
            boolean hasLoc = nLoc > 0;
            double lat = hasLoc ? sLat / nLoc : Double.NaN, lon = hasLoc ? sLon / nLoc : Double.NaN;
            double h = hasLoc ? sH / nLoc : Double.NaN;
            String la = hasLoc ? String.format(Locale.ROOT, "%.9f", lat) : "";
            String lo = hasLoc ? String.format(Locale.ROOT, "%.9f", lon) : "";
            String hh = hasLoc ? String.format(Locale.ROOT, "%.3f", h) : "";
            w.write(String.format(Locale.ROOT, "%s,%s,%s,%.1f,%d,%.3f,%s,%s,%s\n", name,
                    start.gpstString(), lastEpoch.gpstString(), currentDurationS(), epochs,
                    antennaHeight, la, lo, hh));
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
