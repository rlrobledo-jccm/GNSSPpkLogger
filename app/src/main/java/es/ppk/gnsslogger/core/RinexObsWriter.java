package es.ppk.gnsslogger.core;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Escribe un fichero de observación RINEX 3.03 mixto.
 * El cuerpo se va escribiendo a un fichero temporal durante la grabación; la
 * cabecera (posición aproximada, sistemas presentes, primera/última época,
 * canales GLONASS) se compone al final, en {@link #finish}.
 */
public final class RinexObsWriter {

    /** Ranuras de señal fijas por sistema (orden de la cabecera). */
    public static final Map<Character, String[]> SLOTS = new LinkedHashMap<>();
    static {
        SLOTS.put('G', new String[]{"1C", "5Q"});
        SLOTS.put('R', new String[]{"1C"});
        SLOTS.put('E', new String[]{"1C", "5Q"});
        SLOTS.put('C', new String[]{"2I", "1P", "5P"});
        SLOTS.put('J', new String[]{"1C", "5Q"});
    }
    private static final char[] OBS_KINDS = {'C', 'L', 'D', 'S'};

    public static final class HeaderInfo {
        public String markerName = "MOVIL";
        public String observer = "";
        public String agency = "";
        public String receiverType = "ANDROID";
        public String receiverVersion = "";
        public String antennaType = "INTERNAL";
        public String program = "GnssPpkLogger";
        /** Posición aproximada en grados/metros (elipsoidal WGS84); NaN si se desconoce. */
        public double lat = Double.NaN, lon = Double.NaN, h = Double.NaN;
        public String comment = null;
    }

    private final File bodyFile;
    private final BufferedWriter body;
    private final TreeSet<Character> systems = new TreeSet<>();
    private final TreeMap<Integer, Integer> gloChannels = new TreeMap<>();
    private Epoch first, last;
    private long epochCount;
    private Double minInterval = null;

    public RinexObsWriter(File bodyFile) throws IOException {
        this.bodyFile = bodyFile;
        this.body = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(bodyFile), StandardCharsets.US_ASCII), 1 << 16);
    }

    public long getEpochCount() { return epochCount; }

    /** Registra el canal de frecuencia de un satélite GLONASS (para la cabecera). */
    public void noteGlonassChannel(int prn, int k) {
        gloChannels.put(prn, k);
    }

    public void writeEpoch(Epoch ep) throws IOException {
        if (ep == null || ep.sats.isEmpty()) return;
        if (last != null) {
            double dt = ep.gpsSeconds() - last.gpsSeconds();
            if (dt <= 1e-4) return; // época repetida o fuera de orden
            if (minInterval == null || dt < minInterval) minInterval = dt;
        }
        int[] c = ep.calendar();
        StringBuilder sb = new StringBuilder(64 * (ep.sats.size() + 1));
        sb.append(String.format(Locale.ROOT, "> %04d %02d %02d %02d %02d%11.7f  0%3d",
                c[0], c[1], c[2], c[3], c[4], ep.secondsOfMinute(), ep.sats.size()));
        sb.append('\n');
        for (Epoch.SatObs so : ep.sats.values()) {
            systems.add(so.sys);
            StringBuilder line = new StringBuilder(so.id());
            for (String slot : SLOTS.get(so.sys)) {
                Epoch.Signal s = so.signals.get(slot);
                for (char kind : OBS_KINDS) {
                    double v = Double.NaN;
                    int lli = 0;
                    if (s != null) {
                        switch (kind) {
                            case 'C': v = s.pseudorange; break;
                            case 'L': v = s.phase; lli = s.lli; break;
                            case 'D': v = s.doppler; break;
                            case 'S': v = s.snr; break;
                        }
                    }
                    appendObs(line, v, lli);
                }
            }
            // RINEX permite omitir los blancos finales
            int end = line.length();
            while (end > 3 && line.charAt(end - 1) == ' ') end--;
            line.setLength(end);
            sb.append(line).append('\n');
        }
        body.write(sb.toString());
        if (first == null) first = ep;
        last = ep;
        epochCount++;
    }

    static void appendObs(StringBuilder sb, double v, int lli) {
        if (Double.isNaN(v) || Math.abs(v) >= 9.9999999e9) {
            sb.append("                "); // 16 blancos
            return;
        }
        sb.append(String.format(Locale.ROOT, "%14.3f", v));
        sb.append(lli == 0 ? ' ' : (char) ('0' + lli));
        sb.append(' '); // SSI vacío
    }

    /** Cierra el cuerpo y escribe el fichero RINEX final (cabecera + cuerpo). */
    public void finish(File out, HeaderInfo hi) throws IOException {
        body.close();
        try (OutputStream os = new FileOutputStream(out)) {
            os.write(buildHeader(hi).getBytes(StandardCharsets.US_ASCII));
            try (InputStream is = new FileInputStream(bodyFile)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        bodyFile.delete();
    }

    String buildHeader(HeaderInfo hi) {
        List<String> L = new ArrayList<>();
        L.add(hl(String.format(Locale.ROOT, "%9.2f%11s%-20s%-20s", 3.03, "", "OBSERVATION DATA", "M (MIXED)"),
                "RINEX VERSION / TYPE"));
        String now = LocalDateTime.now(ZoneOffset.UTC).format(
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd HHmmss"));
        L.add(hl(pad(hi.program, 20) + pad("", 20) + pad(now + " UTC", 20), "PGM / RUN BY / DATE"));
        if (hi.comment != null) {
            for (String cl : hi.comment.split("\n")) L.add(hl(pad(cl, 60), "COMMENT"));
        }
        L.add(hl(pad(hi.markerName, 60), "MARKER NAME"));
        L.add(hl(pad("NON_GEODETIC", 20), "MARKER TYPE"));
        L.add(hl(pad(hi.observer, 20) + pad(hi.agency, 40), "OBSERVER / AGENCY"));
        L.add(hl(pad("1", 20) + pad(hi.receiverType, 20) + pad(hi.receiverVersion, 20), "REC # / TYPE / VERS"));
        L.add(hl(pad("1", 20) + pad(hi.antennaType, 20), "ANT # / TYPE"));
        double[] xyz = Double.isNaN(hi.lat) ? new double[]{0, 0, 0} : Geo.llhToEcef(hi.lat, hi.lon, hi.h);
        L.add(hl(String.format(Locale.ROOT, "%14.4f%14.4f%14.4f", xyz[0], xyz[1], xyz[2]), "APPROX POSITION XYZ"));
        L.add(hl(String.format(Locale.ROOT, "%14.4f%14.4f%14.4f", 0.0, 0.0, 0.0), "ANTENNA: DELTA H/E/N"));

        Iterable<Character> sysList = systems.isEmpty() ? SLOTS.keySet() : systems;
        for (char sys : sysList) {
            List<String> types = new ArrayList<>();
            for (String slot : SLOTS.get(sys)) for (char k : OBS_KINDS) types.add(k + slot);
            StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "%c  %3d", sys, types.size()));
            for (int i = 0; i < types.size(); i++) {
                if (i > 0 && i % 13 == 0) {
                    L.add(hl(sb.toString(), "SYS / # / OBS TYPES"));
                    sb = new StringBuilder("      ");
                }
                sb.append(' ').append(types.get(i));
            }
            L.add(hl(sb.toString(), "SYS / # / OBS TYPES"));
        }
        L.add(hl(pad("DBHZ", 20), "SIGNAL STRENGTH UNIT"));
        if (minInterval != null) {
            L.add(hl(String.format(Locale.ROOT, "%10.3f", Math.round(minInterval * 1000) / 1000.0), "INTERVAL"));
        }
        if (first != null) {
            L.add(hl(timeLine(first), "TIME OF FIRST OBS"));
            L.add(hl(timeLine(last), "TIME OF LAST OBS"));
        }
        for (char sys : sysList) {
            for (String slot : SLOTS.get(sys)) {
                L.add(hl(String.format(Locale.ROOT, "%c %-3s %8.5f", sys, "L" + slot, 0.0), "SYS / PHASE SHIFT"));
            }
        }
        if (systems.contains('R') || systems.isEmpty()) {
            List<Map.Entry<Integer, Integer>> e = new ArrayList<>(gloChannels.entrySet());
            StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "%3d ", e.size()));
            for (int i = 0; i < e.size(); i++) {
                if (i > 0 && i % 8 == 0) {
                    L.add(hl(sb.toString(), "GLONASS SLOT / FRQ #"));
                    sb = new StringBuilder("    ");
                }
                sb.append(String.format(Locale.ROOT, "R%02d %2d ", e.get(i).getKey(), e.get(i).getValue()));
            }
            L.add(hl(sb.toString(), "GLONASS SLOT / FRQ #"));
            L.add(hl(" C1C    0.000 C1P    0.000 C2C    0.000 C2P    0.000", "GLONASS COD/PHS/BIS"));
        }
        L.add(hl("", "END OF HEADER"));
        StringBuilder out = new StringBuilder();
        for (String s : L) out.append(s).append('\n');
        return out.toString();
    }

    private static String timeLine(Epoch ep) {
        int[] c = ep.calendar();
        return String.format(Locale.ROOT, "%6d%6d%6d%6d%6d%13.7f%5s%3s",
                c[0], c[1], c[2], c[3], c[4], ep.secondsOfMinute(), "", "GPS");
    }

    static String pad(String s, int n) {
        if (s == null) s = "";
        s = s.replaceAll("[^\\x20-\\x7E]", "_"); // RINEX es ASCII
        if (s.length() > n) return s.substring(0, n);
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < n) sb.append(' ');
        return sb.toString();
    }

    static String hl(String content, String label) {
        return pad(content, 60) + pad(label, 20).trim();
    }
}
