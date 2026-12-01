package es.ppk.gnsslogger.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Importa puntos de replanteo desde KML, KMZ o CSV.
 *
 * KML/KMZ: cada Placemark con geometría Point (también dentro de MultiGeometry).
 *          Las líneas y polígonos se ignoran, salvo con {@code includeVertices}.
 * CSV/TXT: columnas nombre, latitud, longitud [, altura] o nombre, X, Y [, h] en
 *          UTM ETRS89, separadas por coma, punto y coma o tabulador. Si lat/lon
 *          vienen intercambiadas se corrige solo para coordenadas de España.
 */
public final class PointsImporter {

    private PointsImporter() {}

    /** Error lanzado cuando un CSV está en UTM y no se ha indicado el huso. */
    public static final class NeedsUtmZoneException extends IOException {
        public NeedsUtmZoneException() {
            super("El CSV está en coordenadas UTM: indica el huso (ETRS89).");
        }
    }

    public static List<TargetPoint> read(InputStream in, String fileName, boolean includeVertices)
            throws IOException {
        return read(in, fileName, includeVertices, 0);
    }

    /** @param utmZone huso para CSV en UTM (0 = desconocido). */
    public static List<TargetPoint> read(InputStream in, String fileName, boolean includeVertices,
                                         int utmZone) throws IOException {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        byte[] data = readAll(in);
        if (lower.endsWith(".kmz") || isZip(data)) {
            return parseKml(kmlFromKmz(data), includeVertices);
        }
        String text = new String(data, StandardCharsets.UTF_8);
        if (lower.endsWith(".kml") || text.contains("<kml") || text.contains("<Placemark")) {
            return parseKml(text, includeVertices);
        }
        return parseCsv(text, utmZone);
    }

    // ------------------------------------------------------------------ KML

    private static final Pattern PLACEMARK = Pattern.compile(
            "<(?:\\w+:)?Placemark\\b[^>]*>(.*?)</(?:\\w+:)?Placemark>", Pattern.DOTALL);
    private static final Pattern NAME = Pattern.compile(
            "<(?:\\w+:)?name\\b[^>]*>(.*?)</(?:\\w+:)?name>", Pattern.DOTALL);
    private static final Pattern DESC = Pattern.compile(
            "<(?:\\w+:)?description\\b[^>]*>(.*?)</(?:\\w+:)?description>", Pattern.DOTALL);
    private static final Pattern POINT = Pattern.compile(
            "<(?:\\w+:)?Point\\b[^>]*>.*?<(?:\\w+:)?coordinates\\b[^>]*>(.*?)</(?:\\w+:)?coordinates>",
            Pattern.DOTALL);
    private static final Pattern ANY_COORDS = Pattern.compile(
            "<(?:\\w+:)?coordinates\\b[^>]*>(.*?)</(?:\\w+:)?coordinates>", Pattern.DOTALL);

    public static List<TargetPoint> parseKml(String kml, boolean includeVertices) {
        List<TargetPoint> out = new ArrayList<>();
        Matcher pm = PLACEMARK.matcher(kml);
        int auto = 1;
        while (pm.find()) {
            String body = pm.group(1);
            String name = firstGroup(NAME, body);
            name = name == null ? "" : clean(name);
            String desc = firstGroup(DESC, body);
            desc = desc == null ? "" : clean(desc);

            Matcher pt = POINT.matcher(body);
            boolean any = false;
            int idx = 0;
            while (pt.find()) {
                double[] c = firstTuple(pt.group(1));
                if (c == null) continue;
                String n = name.isEmpty() ? "PT" + (auto++) : name;
                if (idx > 0) n = n + "_" + (idx + 1);
                out.add(new TargetPoint(n, c[1], c[0], c[2], desc));
                idx++;
                any = true;
            }
            if (!any && includeVertices) {
                Matcher cm = ANY_COORDS.matcher(body);
                int v = 1;
                while (cm.find()) {
                    for (String tuple : cm.group(1).trim().split("\\s+")) {
                        double[] c = parseTuple(tuple);
                        if (c == null) continue;
                        String base = name.isEmpty() ? "V" : name;
                        out.add(new TargetPoint(base + "_" + (v++), c[1], c[0], c[2], desc));
                    }
                }
            }
        }
        return out;
    }

    private static double[] firstTuple(String coords) {
        for (String t : coords.trim().split("\\s+")) {
            double[] c = parseTuple(t);
            if (c != null) return c;
        }
        return null;
    }

    /** "lon,lat[,alt]" → {lon, lat, alt|NaN} */
    private static double[] parseTuple(String t) {
        String[] p = t.split(",");
        if (p.length < 2) return null;
        try {
            double lon = Double.parseDouble(p[0].trim());
            double lat = Double.parseDouble(p[1].trim());
            double h = p.length > 2 && !p[2].trim().isEmpty() ? Double.parseDouble(p[2].trim()) : Double.NaN;
            if (Math.abs(lat) > 90 || Math.abs(lon) > 180) return null;
            return new double[]{lon, lat, h};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String firstGroup(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    /** Quita CDATA, etiquetas HTML y entidades básicas. */
    static String clean(String s) {
        s = s.replaceAll("(?s)<!\\[CDATA\\[(.*?)]]>", "$1");
        s = s.replaceAll("(?s)<[^>]+>", " ");
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
        return s.replaceAll("\\s+", " ").trim();
    }

    // ------------------------------------------------------------------ KMZ

    private static boolean isZip(byte[] d) {
        return d.length > 4 && d[0] == 'P' && d[1] == 'K' && d[2] == 3 && d[3] == 4;
    }

    static String kmlFromKmz(byte[] data) throws IOException {
        String fallback = null;
        try (ZipInputStream z = new ZipInputStream(new java.io.ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                String n = e.getName().toLowerCase(Locale.ROOT);
                if (!n.endsWith(".kml")) continue;
                String kml = new String(readAll(z), StandardCharsets.UTF_8);
                if (n.equals("doc.kml")) return kml;
                if (fallback == null) fallback = kml;
            }
        }
        if (fallback == null) throw new IOException("El KMZ no contiene ningún .kml");
        return fallback;
    }

    // ------------------------------------------------------------------ CSV

    /**
     * CSV en geográficas (nombre, lat, lon[, h]) o en UTM ETRS89 (nombre, X, Y[, h]).
     * @param utmZone huso UTM; si el CSV está en UTM y vale 0, lanza NeedsUtmZoneException.
     */
    public static List<TargetPoint> parseCsv(String text, int utmZone) throws IOException {
        List<TargetPoint> out = new ArrayList<>();
        int auto = 1;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String sep = line.contains(";") ? ";" : line.contains("\t") ? "\t" : ",";
            String[] p = line.split(sep, -1);
            // Buscar las dos primeras columnas numéricas (lat, lon) y una tercera opcional (h)
            List<Integer> num = new ArrayList<>();
            for (int i = 0; i < p.length; i++) if (isNumber(p[i])) num.add(i);
            if (num.size() < 2) continue; // cabecera u otra línea no válida
            // Nombre numérico ("1, 440291.2, 4474254.6"): la primera columna es el nombre
            if (num.size() >= 3 && num.get(0) == 0 && !p[0].contains(".")
                    && plausiblePair(parse(p[num.get(1)]), parse(p[num.get(2)]))
                    && !plausiblePair(parse(p[num.get(0)]), parse(p[num.get(1)]))) {
                num.remove(0);
            }
            double a = parse(p[num.get(0)]), b = parse(p[num.get(1)]);
            double h = num.size() > 2 ? parse(p[num.get(2)]) : Double.NaN;
            double lat = a, lon = b;
            if (Math.abs(a) > 180 || Math.abs(b) > 180) {
                double x = a, y = b;
                if (!Utm.looksUtm(x, y) && Utm.looksUtm(b, a)) { x = b; y = a; } // Y, X
                if (!Utm.looksUtm(x, y)) {
                    throw new IOException("Coordenadas no reconocidas en la línea: " + line);
                }
                if (utmZone <= 0) throw new NeedsUtmZoneException();
                double[] ll = Utm.toLatLon(utmZone, x, y);
                lat = ll[0]; lon = ll[1];
            } else if (a >= -19 && a <= 5 && b >= 27 && b <= 44) {
                // España: latitud 27..44, longitud -19..5. Si vienen al revés, se corrigen.
                lat = b; lon = a;
            }
            String name = null;
            for (int i = 0; i < p.length; i++) {
                if (!num.contains(i) && !p[i].trim().isEmpty()) { name = p[i].trim(); break; }
            }
            if (name == null) name = "PT" + (auto++);
            out.add(new TargetPoint(name.replace("\"", ""), lat, lon, h, ""));
        }
        return out;
    }

    private static boolean plausiblePair(double a, double b) {
        boolean geo = Math.abs(a) <= 90 && Math.abs(b) <= 180 && !(a == Math.rint(a) && b == Math.rint(b) && a == 0);
        return geo || Utm.looksUtm(a, b) || Utm.looksUtm(b, a);
    }

    private static boolean isNumber(String s) {
        try { parse(s); return true; } catch (NumberFormatException e) { return false; }
    }

    private static double parse(String s) {
        String t = s.trim().replace("\"", "");
        if (t.isEmpty()) throw new NumberFormatException();
        return Double.parseDouble(t);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 14];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
