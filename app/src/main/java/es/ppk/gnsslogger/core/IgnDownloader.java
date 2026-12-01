package es.ppk.gnsslogger.core;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Descarga los datos horarios de una estación ERGNSS del IGN que cubren una
 * sesión, los descomprime (gzip + Hatanaka) y los une en un RINEX de
 * observación y otro de navegación mixta, listos para Emlid Studio o RTKLIB.
 *
 * Estructura del servidor (datos-geodesia.ign.es/ERGNSS):
 *   horario_1s/AAAAMMDD/HH/   (días anteriores)    horario_1s/HH/  (día en curso)
 *   horario_30s/AAAAMMDD/HH/                        horario_30s/HH/
 * Se lee el listado de la carpeta y se descargan los ficheros de la estación.
 */
public final class IgnDownloader {

    public static final String BASE_URL = "https://datos-geodesia.ign.es/ERGNSS/";

    public interface Progress {
        void message(String msg);
    }

    public static final class Result {
        public File obs, nav;
        public String station;
        public String interval;              // "1 s" o "30 s"
        public final List<File> rawKept = new ArrayList<>(); // originales guardados si algo falla
        public final List<String> missingHours = new ArrayList<>();
    }

    /** Horas UTC (inicio) que cubren el intervalo GPST [first, last]. */
    public static List<LocalDateTime> hoursUtc(LocalDateTime firstGpst, LocalDateTime lastGpst, int leapSeconds) {
        LocalDateTime a = firstGpst.minusSeconds(leapSeconds).withMinute(0).withSecond(0).withNano(0);
        LocalDateTime b = lastGpst.minusSeconds(leapSeconds);
        List<LocalDateTime> out = new ArrayList<>();
        for (LocalDateTime h = a; !h.isAfter(b); h = h.plusHours(1)) out.add(h);
        return out;
    }

    /** Carpetas candidatas para una hora (primero 1 s, luego 30 s). */
    public static List<String> candidateDirs(LocalDateTime hourUtc, LocalDate todayUtc) {
        String ymd = String.format(Locale.ROOT, "%04d%02d%02d", hourUtc.getYear(), hourUtc.getMonthValue(), hourUtc.getDayOfMonth());
        String hh = String.format(Locale.ROOT, "%02d", hourUtc.getHour());
        List<String> dirs = new ArrayList<>();
        for (String kind : new String[]{"horario_1s", "horario_30s"}) {
            dirs.add(BASE_URL + kind + "/" + ymd + "/" + hh + "/");
            if (hourUtc.toLocalDate().equals(todayUtc)) dirs.add(BASE_URL + kind + "/" + hh + "/");
        }
        return dirs;
    }

    /** Nombres de fichero de la estación en un listado HTML de Apache. */
    public static List<String> filesForStation(String html, String code) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("href=\"(" + Pattern.quote(code) + "\\d\\d[A-Z]{3}_[^\"/?]+)\"").matcher(html);
        while (m.find()) if (!out.contains(m.group(1))) out.add(m.group(1));
        return out;
    }

    /**
     * @param baseName nombre sin extensión; se crean baseName.YYo (observación)
     *                 y baseName.YYp (navegación mixta)
     */
    public static Result download(String code, List<LocalDateTime> hours, File outDir, String baseName,
                                  Progress p) throws IOException {
        Result res = new Result();
        res.station = code;
        File tmp = new File(outDir, ".ign_tmp");
        //noinspection ResultOfMethodCallIgnored
        tmp.mkdirs();
        List<File> obsParts = new ArrayList<>();
        List<File> navParts = new ArrayList<>();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        try {
            for (LocalDateTime h : hours) {
                String label = String.format(Locale.ROOT, "%s %02d:00 UTC", h.toLocalDate(), h.getHour());
                List<String> names = null;
                String dirUrl = null;
                for (String d : candidateDirs(h, today)) {
                    String html;
                    try {
                        html = new String(get(d), StandardCharsets.ISO_8859_1);
                    } catch (IOException e) {
                        continue; // carpeta inexistente
                    }
                    List<String> n = filesForStation(html, code);
                    boolean hasObs = false;
                    for (String s : n) if (s.contains("_MO.")) hasObs = true;
                    if (hasObs) { names = n; dirUrl = d; break; }
                }
                if (names == null) {
                    res.missingHours.add(label);
                    p.message(code + ": no hay datos de " + label + " (¿aún no publicados?)");
                    continue;
                }
                if (res.interval == null) res.interval = dirUrl.contains("horario_1s") ? "1 s" : "30 s";
                for (String name : names) {
                    p.message("Descargando " + name);
                    File gz = new File(tmp, name);
                    try (OutputStream os = new FileOutputStream(gz)) {
                        os.write(get(dirUrl + name));
                    }
                    String plainName = name.endsWith(".gz") ? name.substring(0, name.length() - 3) : name;
                    File plain = new File(tmp, plainName);
                    gunzipIfNeeded(gz, plain);
                    if (plainName.contains("_MO.")) {
                        if (plainName.endsWith(".crx")) {
                            File rnx = new File(tmp, plainName.replace(".crx", ".rnx"));
                            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                                    new FileInputStream(plain), StandardCharsets.US_ASCII), 1 << 16);
                                 Writer w = RinexTools.writer(rnx)) {
                                Hatanaka.decompress(r, w);
                            } catch (IOException | RuntimeException e) {
                                // Se guarda el original para convertirlo a mano con CRX2RNX
                                File keep = new File(outDir, name);
                                copy(gz, keep);
                                res.rawKept.add(keep);
                                throw new IOException("No se pudo descomprimir " + name + ": " + e.getMessage()
                                        + ". Se ha guardado el original en el proyecto.", e);
                            }
                            obsParts.add(rnx);
                        } else {
                            obsParts.add(plain);
                        }
                    } else if (plainName.matches(".*_[A-Z]N\\.rnx$")) {
                        navParts.add(plain);
                    }
                }
            }
            if (obsParts.isEmpty()) {
                throw new IOException("La estación " + code + " no tiene datos publicados para esas horas.");
            }
            // Si hay navegación mixta (MN) se usa solo esa
            List<File> mn = new ArrayList<>();
            for (File f : navParts) if (f.getName().contains("_MN.")) mn.add(f);
            if (!mn.isEmpty()) navParts = mn;

            String yy = String.format(Locale.ROOT, "%02d", hours.get(0).getYear() % 100);
            res.obs = new File(outDir, baseName + "." + yy + "o");
            RinexTools.mergeObs(obsParts, res.obs);
            if (!navParts.isEmpty()) {
                res.nav = new File(outDir, baseName + "." + yy + "p");
                RinexTools.mergeNav(navParts, res.nav);
            }
            return res;
        } finally {
            deleteRecursive(tmp);
        }
    }

    // ------------------------------------------------------------------ red

    /** GET con seguimiento manual de redirecciones (también https ↔ http). */
    static byte[] get(String url) throws IOException {
        String u = url;
        for (int i = 0; i < 6; i++) {
            HttpURLConnection c = (HttpURLConnection) java.net.URI.create(u).toURL().openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", "GnssPpkLogger/1.0 (Android)");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Redirección sin destino: " + u);
                u = java.net.URI.create(u).resolve(loc).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new IOException("HTTP " + code + " en " + u);
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Demasiadas redirecciones: " + url);
    }

    static void gunzipIfNeeded(File src, File dst) throws IOException {
        if (!src.getName().endsWith(".gz")) {
            if (!src.equals(dst)) copy(src, dst);
            return;
        }
        try (InputStream in = new GZIPInputStream(new FileInputStream(src), 1 << 16);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    static void copy(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void deleteRecursive(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
