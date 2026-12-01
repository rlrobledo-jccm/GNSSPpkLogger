package es.ppk.gnsslogger.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Lectura de cabeceras y unión de ficheros RINEX 3 (observación y navegación). */
public final class RinexTools {
    private RinexTools() {}

    public static final class ObsInfo {
        public double x, y, z;            // APPROX POSITION XYZ
        public LocalDateTime first, last; // en escala GPS
    }

    /** Lee la cabecera de un RINEX de observación (los de esta app incluyen primera y última época). */
    public static ObsInfo readObsInfo(File f) throws IOException {
        ObsInfo oi = new ObsInfo();
        try (BufferedReader r = reader(f)) {
            String line;
            while ((line = r.readLine()) != null) {
                String label = line.length() > 60 ? line.substring(60).trim() : "";
                if (label.equals("APPROX POSITION XYZ")) {
                    oi.x = Double.parseDouble(line.substring(0, 14).trim());
                    oi.y = Double.parseDouble(line.substring(14, 28).trim());
                    oi.z = Double.parseDouble(line.substring(28, 42).trim());
                } else if (label.equals("TIME OF FIRST OBS")) {
                    oi.first = parseTime(line);
                } else if (label.equals("TIME OF LAST OBS")) {
                    oi.last = parseTime(line);
                } else if (label.equals("END OF HEADER")) {
                    break;
                }
            }
        }
        if (oi.first == null) throw new IOException("El RINEX no indica TIME OF FIRST OBS");
        if (oi.last == null) oi.last = oi.first;
        return oi;
    }

    private static LocalDateTime parseTime(String l) {
        int y = Integer.parseInt(l.substring(0, 6).trim());
        int mo = Integer.parseInt(l.substring(6, 12).trim());
        int d = Integer.parseInt(l.substring(12, 18).trim());
        int h = Integer.parseInt(l.substring(18, 24).trim());
        int mi = Integer.parseInt(l.substring(24, 30).trim());
        double s = Double.parseDouble(l.substring(30, 43).trim());
        return LocalDateTime.of(y, mo, d, h, mi, (int) Math.floor(s));
    }

    /** ECEF → {lat, lon, h} (grados, m) sobre GRS80. */
    public static double[] ecefToLlh(double x, double y, double z) {
        double a = 6378137.0, f = 1 / 298.257222101, e2 = f * (2 - f);
        double lon = Math.atan2(y, x);
        double p = Math.hypot(x, y);
        double lat = Math.atan2(z, p * (1 - e2)), h = 0;
        for (int i = 0; i < 10; i++) {
            double n = a / Math.sqrt(1 - e2 * Math.sin(lat) * Math.sin(lat));
            h = p / Math.cos(lat) - n;
            lat = Math.atan2(z, p * (1 - e2 * n / (n + h)));
        }
        return new double[]{Math.toDegrees(lat), Math.toDegrees(lon), h};
    }

    /** Une varios RINEX de observación consecutivos: cabecera del primero y todos los cuerpos. */
    public static void mergeObs(List<File> files, File out) throws IOException {
        try (Writer w = writer(out)) {
            boolean first = true;
            for (File f : files) {
                try (BufferedReader r = reader(f)) {
                    String line;
                    boolean inHeader = true;
                    while ((line = r.readLine()) != null) {
                        if (inHeader) {
                            if (first && !line.contains("TIME OF LAST OBS")) { w.write(line); w.write('\n'); }
                            if (line.length() > 60 && line.substring(60).trim().equals("END OF HEADER")) inHeader = false;
                        } else {
                            w.write(line);
                            w.write('\n');
                        }
                    }
                }
                first = false;
            }
        }
    }

    /**
     * Une ficheros de navegación RINEX 3 (GPS, GLONASS, Galileo, BeiDou…) en uno
     * mixto: una sola cabecera con todas las correcciones y todos los mensajes.
     */
    public static void mergeNav(List<File> files, File out) throws IOException {
        String version = null, pgm = null;
        Set<String> extra = new LinkedHashSet<>();
        List<String> bodies = new ArrayList<>();
        for (File f : files) {
            StringBuilder body = new StringBuilder();
            try (BufferedReader r = reader(f)) {
                String line;
                boolean inHeader = true;
                while ((line = r.readLine()) != null) {
                    if (!inHeader) { body.append(line).append('\n'); continue; }
                    String label = line.length() > 60 ? line.substring(60).trim() : "";
                    switch (label) {
                        case "RINEX VERSION / TYPE":
                            if (version == null) version = line;
                            break;
                        case "PGM / RUN BY / DATE":
                            if (pgm == null) pgm = line;
                            break;
                        case "END OF HEADER":
                            inHeader = false;
                            break;
                        case "COMMENT":
                            break;
                        default:
                            extra.add(line);
                    }
                }
            }
            bodies.add(body.toString());
        }
        if (version == null) throw new IOException("Navegación sin cabecera RINEX");
        // Sistema de satélites 'M' (mixto) en la columna 41
        StringBuilder v = new StringBuilder(String.format(Locale.ROOT, "%-80s", version));
        String mixed = "M: MIXED";
        for (int i = 0; i < mixed.length(); i++) v.setCharAt(40 + i, mixed.charAt(i));
        for (int i = 40 + mixed.length(); i < 60; i++) v.setCharAt(i, ' ');
        try (Writer w = writer(out)) {
            w.write(Hatanaka.rtrim(v.toString()));
            w.write('\n');
            if (pgm != null) { w.write(pgm); w.write('\n'); }
            for (String e : extra) { w.write(e); w.write('\n'); }
            w.write(String.format(Locale.ROOT, "%-60s%s%n", "", "END OF HEADER").replace("\r", ""));
            for (String b : bodies) w.write(b);
        }
    }

    static BufferedReader reader(File f) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.US_ASCII), 1 << 16);
    }

    static Writer writer(File f) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.US_ASCII), 1 << 16);
    }
}
