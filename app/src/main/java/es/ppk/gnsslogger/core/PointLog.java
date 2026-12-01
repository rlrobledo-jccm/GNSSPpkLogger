package es.ppk.gnsslogger.core;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Registro de estacionamientos (puntos) en CSV. Los tiempos van en escala GPST,
 * la misma que usa RTKLIB en el fichero .pos, para poder cruzarlos después.
 */
public final class PointLog {

    private final BufferedWriter w;

    private String name;
    private Epoch start, lastEpoch;
    private int epochs;
    private double sLat, sLon, sH;
    private int nLoc;

    public PointLog(File f) throws IOException {
        w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8));
        w.write("punto,inicio_gpst,fin_gpst,duracion_s,epocas,lat_movil,lon_movil,h_movil\n");
        w.flush();
    }

    public boolean isOpen() { return name != null; }
    public String currentName() { return name; }
    public int currentEpochs() { return epochs; }

    public double currentDurationS() {
        return (start == null || lastEpoch == null) ? 0 : lastEpoch.gpsSeconds() - start.gpsSeconds();
    }

    /** Abre un estacionamiento; empieza a contar desde la siguiente época. */
    public void open(String pointName) {
        name = pointName.replace(',', '_').trim();
        start = null; lastEpoch = null; epochs = 0;
        sLat = sLon = sH = 0; nLoc = 0;
    }

    public void onEpoch(Epoch ep) {
        if (name == null) return;
        if (start == null) start = ep;
        lastEpoch = ep;
        epochs++;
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
            String la = nLoc > 0 ? String.format(Locale.ROOT, "%.8f", sLat / nLoc) : "";
            String lo = nLoc > 0 ? String.format(Locale.ROOT, "%.8f", sLon / nLoc) : "";
            String hh = nLoc > 0 ? String.format(Locale.ROOT, "%.2f", sH / nLoc) : "";
            w.write(String.format(Locale.ROOT, "%s,%s,%s,%.1f,%d,%s,%s,%s\n", name,
                    start.gpstString(), lastEpoch.gpstString(), currentDurationS(), epochs, la, lo, hh));
            w.flush();
            result = String.format(Locale.ROOT, "%s: %.0f s, %d épocas", name, currentDurationS(), epochs);
        }
        name = null;
        return result;
    }

    public void finish() throws IOException {
        close();
        w.close();
    }
}
