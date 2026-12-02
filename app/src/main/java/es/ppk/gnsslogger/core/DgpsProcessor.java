package es.ppk.gnsslogger.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * DGPS por código (GPS + Galileo, señal L1/E1): corrige cada pseudodistancia del
 * móvil con la de la estación base (posición conocida) y calcula una posición por
 * época. Después promedia (mediana) las épocas de cada estacionamiento.
 *
 * Pensado para móviles sin fase de portadora: la precisión depende sobre todo
 * del entorno (cielo despejado, sin multitrayecto) y del tiempo de estacionamiento.
 */
public final class DgpsProcessor {

    static final double C = 299792458.0;
    static final double OMGE = 7.2921151467e-5;
    static final long WEEK_S = 604800;

    public static double elevationMaskDeg = 15.0;
    public static double baseElevationMaskDeg = 10.0;
    public static double maxResidualM = 15.0;
    public static double trimSeconds = 5.0;
    /**
     * C/N0 mínimo del móvil (dB-Hz). Las señales débiles suelen llegar rebotadas
     * (multitrayecto / sin visión directa) y sesgan la posición decenas de metros.
     * Si una época se queda sin satélites suficientes, se repite con minCn0Fallback.
     */
    public static double minCn0 = 30.0;
    public static double minCn0Fallback = 25.0;

    public interface Progress { void message(String m); }

    /** Resultado de un estacionamiento. */
    public static final class PointResult {
        public String name;
        public double lat, lon, hMark, antenna;
        public int zone;
        public double utmX, utmY;
        public int epochs, epochsTotal;
        public double sdE, sdN, sdH;          // dispersión de las épocas (m)
        public double precH, precV;           // precisión estimada del promedio (m)
        public double meanSats;
    }

    public static final class Result {
        public final List<PointResult> points = new ArrayList<>();
        public int roverEpochs, solvedEpochs;
        public double baseDistanceKm;
        public String baseName;
        /** "DGPS" o "MOVIL" (mediana de la posición del propio móvil). */
        public String method = "DGPS";
    }

    // ================================================================== efemérides

    static final class Eph {
        double af0, af1, af2, crs, dn, m0, cuc, ecc, cus, sqrtA, toe, cic, om0, cis, i0, crc, w, omDot, idot;
    }

    static Map<String, List<Eph>> readNav(File f) throws IOException {
        Map<String, List<Eph>> out = new HashMap<>();
        try (BufferedReader r = reader(f)) {
            String l;
            while ((l = r.readLine()) != null) if (l.contains("END OF HEADER")) break;
            List<String> buf = new ArrayList<>();
            while ((l = r.readLine()) != null) {
                if (l.isEmpty()) continue;
                char s = l.charAt(0);
                if (s == ' ') continue;
                int extra = (s == 'R' || s == 'S') ? 3 : (s == 'G' || s == 'E' || s == 'C' || s == 'J' || s == 'I') ? 7 : 0;
                buf.clear();
                buf.add(l);
                for (int i = 0; i < extra; i++) {
                    String x = r.readLine();
                    if (x == null) break;
                    buf.add(x);
                }
                if ((s != 'G' && s != 'E') || buf.size() < 8) continue;
                double[] v = new double[32];
                int n = 0;
                for (int k = 0; k < 3; k++) v[n++] = num(l, 23 + 19 * k, 42 + 19 * k);
                for (int j = 1; j < 8; j++) for (int k = 0; k < 4; k++) v[n++] = num(buf.get(j), 4 + 19 * k, 23 + 19 * k);
                Eph e = new Eph();
                e.af0 = v[0]; e.af1 = v[1]; e.af2 = v[2]; e.crs = v[4]; e.dn = v[5]; e.m0 = v[6];
                e.cuc = v[7]; e.ecc = v[8]; e.cus = v[9]; e.sqrtA = v[10]; e.toe = v[11]; e.cic = v[12];
                e.om0 = v[13]; e.cis = v[14]; e.i0 = v[15]; e.crc = v[16]; e.w = v[17]; e.omDot = v[18]; e.idot = v[19];
                if (e.sqrtA < 1000) continue;
                out.computeIfAbsent(l.substring(0, 3), k -> new ArrayList<>()).add(e);
            }
        }
        return out;
    }

    static double num(String s, int a, int b) {
        if (s.length() <= a) return 0;
        String t = s.substring(a, Math.min(b, s.length())).trim().replace('D', 'E');
        return t.isEmpty() ? 0 : Double.parseDouble(t);
    }

    static double dtWeek(double t, double toe) {
        double d = t - toe;
        return d - WEEK_S * Math.rint(d / WEEK_S);
    }

    static Eph best(Map<String, List<Eph>> nav, String sat, double t) {
        List<Eph> l = nav.get(sat);
        if (l == null) return null;
        Eph b = null;
        double bd = 7200;
        for (Eph e : l) {
            double d = Math.abs(dtWeek(t, e.toe));
            if (d < bd) { bd = d; b = e; }
        }
        return b;
    }

    /** Posición ECEF (en el instante de emisión t) y corrección de reloj (s). */
    static double[] satPos(char sys, Eph e, double t) {
        double mu = sys == 'E' ? 3.986004418e14 : 3.986005e14;
        double a = e.sqrtA * e.sqrtA, n = Math.sqrt(mu / (a * a * a)) + e.dn, tk = dtWeek(t, e.toe);
        double m = e.m0 + n * tk, ek = m;
        for (int i = 0; i < 12; i++) ek = m + e.ecc * Math.sin(ek);
        double v = Math.atan2(Math.sqrt(1 - e.ecc * e.ecc) * Math.sin(ek), Math.cos(ek) - e.ecc);
        double u = v + e.w;
        double s2 = Math.sin(2 * u), c2 = Math.cos(2 * u);
        double r = a * (1 - e.ecc * Math.cos(ek)) + e.crs * s2 + e.crc * c2;
        double inc = e.i0 + e.cis * s2 + e.cic * c2 + e.idot * tk;
        u += e.cus * s2 + e.cuc * c2;
        double om = e.om0 + (e.omDot - OMGE) * tk - OMGE * e.toe;
        double x = r * Math.cos(u), y = r * Math.sin(u);
        double dts = e.af0 + e.af1 * tk + e.af2 * tk * tk - 4.442807633e-10 * e.ecc * e.sqrtA * Math.sin(ek);
        return new double[]{x * Math.cos(om) - y * Math.cos(inc) * Math.sin(om),
                x * Math.sin(om) + y * Math.cos(inc) * Math.cos(om), y * Math.sin(inc), dts};
    }

    /** Posición del satélite corregida por rotación terrestre, vista desde rx. */
    static double[] geo(char sys, Eph e, double tRx, double pr, double[] rx) {
        double tt = tRx - pr / C;
        double[] p = satPos(sys, e, tt);
        p = satPos(sys, e, tt - p[3]);
        double rho = Math.sqrt(sq(p[0] - rx[0]) + sq(p[1] - rx[1]) + sq(p[2] - rx[2]));
        double a = OMGE * rho / C;
        double x = p[0] * Math.cos(a) + p[1] * Math.sin(a), y = -p[0] * Math.sin(a) + p[1] * Math.cos(a);
        return new double[]{x, y, p[2], p[3]};
    }

    static double elevation(double[] rx, double[] p) {
        double[] llh = RinexTools.ecefToLlh(rx[0], rx[1], rx[2]);
        double la = Math.toRadians(llh[0]), lo = Math.toRadians(llh[1]);
        double dx = p[0] - rx[0], dy = p[1] - rx[1], dz = p[2] - rx[2];
        double up = Math.cos(la) * Math.cos(lo) * dx + Math.cos(la) * Math.sin(lo) * dy + Math.sin(la) * dz;
        return Math.toDegrees(Math.asin(up / Math.sqrt(dx * dx + dy * dy + dz * dz)));
    }

    // ================================================================ observaciones

    static final class ObsFile {
        double[] xyz;
        /** C/N0 por época y satélite (solo si el fichero tiene S1C). */
        final Map<Long, Map<String, Double>> snr = new HashMap<>();
        /** Clave: segundo GPS de la semana redondeado (s); valor: satélite -> C1C. */
        final TreeMap<Long, Map<String, Double>> epochs = new TreeMap<>();
        final Map<Long, Double> exactTime = new HashMap<>();
    }

    /** Lee C1C de GPS y Galileo. Si only != null, solo guarda esas épocas. */
    static ObsFile readObs(File f, Set<Long> only) throws IOException {
        ObsFile o = new ObsFile();
        Map<Character, List<String>> types = new HashMap<>();
        try (BufferedReader r = reader(f)) {
            String l;
            char cur = 0;
            while ((l = r.readLine()) != null) {
                String lab = l.length() > 60 ? l.substring(60).trim() : "";
                if (lab.equals("SYS / # / OBS TYPES")) {
                    if (l.charAt(0) != ' ') { cur = l.charAt(0); types.put(cur, new ArrayList<>()); }
                    types.get(cur).addAll(Arrays.asList(l.substring(7, Math.min(60, l.length())).trim().split("\\s+")));
                } else if (lab.equals("APPROX POSITION XYZ")) {
                    o.xyz = new double[]{num(l, 0, 14), num(l, 14, 28), num(l, 28, 42)};
                } else if (lab.equals("END OF HEADER")) break;
            }
            int[] idx = new int[128], sidx = new int[128];
            Arrays.fill(idx, -1);
            Arrays.fill(sidx, -1);
            for (char s : new char[]{'G', 'E'}) {
                List<String> t = types.get(s);
                if (t != null) { idx[s] = t.indexOf("C1C"); sidx[s] = t.indexOf("S1C"); }
            }
            Map<String, Double> curEp = null, curSnr = null;
            while ((l = r.readLine()) != null) {
                if (l.startsWith(">")) {
                    curEp = null;
                    if (l.length() < 29) continue;
                    int y = Integer.parseInt(l.substring(2, 6).trim()), mo = Integer.parseInt(l.substring(7, 9).trim()),
                            d = Integer.parseInt(l.substring(10, 12).trim()), h = Integer.parseInt(l.substring(13, 15).trim()),
                            mi = Integer.parseInt(l.substring(16, 18).trim());
                    double s = Double.parseDouble(l.substring(18, 29).trim());
                    long secs = Duration.between(LocalDateTime.of(1980, 1, 6, 0, 0), LocalDateTime.of(y, mo, d, h, mi)).getSeconds();
                    double sow = Math.floorMod(secs, WEEK_S) + s;
                    long key = Math.round(sow);
                    if (only != null && !only.contains(key)) continue;
                    curEp = new HashMap<>();
                    curSnr = new HashMap<>();
                    o.epochs.put(key, curEp);
                    o.snr.put(key, curSnr);
                    o.exactTime.put(key, sow);
                } else if (curEp != null && l.length() > 3) {
                    char s = l.charAt(0);
                    if (s >= 128 || idx[s] < 0) continue;
                    int a = 3 + 16 * idx[s];
                    if (l.length() < a + 14) continue;
                    String v = l.substring(a, a + 14).trim();
                    if (v.isEmpty()) continue;
                    curEp.put(l.substring(0, 3), Double.parseDouble(v));
                    if (sidx[s] >= 0) {
                        int b = 3 + 16 * sidx[s];
                        String sn = l.length() >= b + 14 ? l.substring(b, b + 14).trim() : "";
                        if (!sn.isEmpty()) curSnr.put(l.substring(0, 3), Double.parseDouble(sn));
                    }
                }
            }
        }
        return o;
    }

    // ===================================================================== cálculo

    /** Posición de una época. corr: corrección diferencial por satélite (null = sin base). */
    static double[] solve(Map<String, List<Eph>> nav, double t, Map<String, Double> obs,
                          Map<String, Double> corr, double[] x0) {
        double[] x = {x0[0], x0[1], x0[2], 0, 0};
        Set<String> excluded = new HashSet<>();
        for (int round = 0; round < 6; round++) {
            List<String> sats = new ArrayList<>();
            List<double[]> rows = new ArrayList<>();
            List<Double> res = new ArrayList<>();
            for (int it = 0; it < 10; it++) {
                sats.clear(); rows.clear(); res.clear();
                for (Map.Entry<String, Double> en : obs.entrySet()) {
                    String sat = en.getKey();
                    if (excluded.contains(sat)) continue;
                    if (corr != null && !corr.containsKey(sat)) continue;
                    Eph e = best(nav, sat, t);
                    if (e == null) continue;
                    double[] p = geo(sat.charAt(0), e, t, en.getValue(), x);
                    if (it > 0 && elevation(x, p) < elevationMaskDeg) continue;
                    double rho = Math.sqrt(sq(p[0] - x[0]) + sq(p[1] - x[1]) + sq(p[2] - x[2]));
                    double pc = corr != null ? en.getValue() - corr.get(sat) : en.getValue() + C * p[3];
                    boolean gal = sat.charAt(0) == 'E';
                    rows.add(new double[]{(x[0] - p[0]) / rho, (x[1] - p[1]) / rho, (x[2] - p[2]) / rho, gal ? 0 : 1, gal ? 1 : 0});
                    res.add(pc - (rho + x[gal ? 4 : 3]));
                    sats.add(sat);
                }
                double[] dx = lsq(rows, res);
                if (dx == null) return null;
                for (int k = 0; k < 5; k++) x[k] += dx[k];
                if (Math.sqrt(dx[0] * dx[0] + dx[1] * dx[1] + dx[2] * dx[2]) < 1e-3) break;
            }
            // residuos finales y rechazo del peor
            double worst = 0, ss = 0;
            int wi = -1;
            for (int i = 0; i < rows.size(); i++) {
                double[] h = rows.get(i);
                double v = res.get(i);
                ss += v * v;
                if (Math.abs(v) > worst) { worst = Math.abs(v); wi = i; }
            }
            if (worst > maxResidualM && rows.size() > 6) { excluded.add(sats.get(wi)); continue; }
            if (rows.size() < 5) return null;
            return new double[]{x[0], x[1], x[2], rows.size(), Math.sqrt(ss / rows.size())};
        }
        return null;
    }

    static Map<String, Double> filterCn0(Map<String, Double> obs, Map<String, Double> snr, double min) {
        if (snr == null || snr.isEmpty() || min <= 0) return obs;
        Map<String, Double> out = new HashMap<>();
        for (Map.Entry<String, Double> e : obs.entrySet()) {
            Double c = snr.get(e.getKey());
            if (c == null || c >= min) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** Mínimos cuadrados con las columnas que tienen datos (reloj GPS / Galileo). */
    static double[] lsq(List<double[]> rows, List<Double> res) {
        boolean[] use = new boolean[5];
        for (double[] r : rows) for (int k = 0; k < 5; k++) if (r[k] != 0) use[k] = true;
        int[] cols = new int[5];
        int m = 0;
        for (int k = 0; k < 5; k++) if (use[k]) cols[m++] = k;
        if (rows.size() < m + 1 || m < 4) return null;
        double[][] a = new double[m][m + 1];
        for (int i = 0; i < rows.size(); i++) {
            double[] r = rows.get(i);
            for (int p = 0; p < m; p++) {
                for (int q = 0; q < m; q++) a[p][q] += r[cols[p]] * r[cols[q]];
                a[p][m] += r[cols[p]] * res.get(i);
            }
        }
        for (int p = 0; p < m; p++) {                // Gauss con pivote parcial
            int piv = p;
            for (int q = p + 1; q < m; q++) if (Math.abs(a[q][p]) > Math.abs(a[piv][p])) piv = q;
            double[] tmp = a[p]; a[p] = a[piv]; a[piv] = tmp;
            if (Math.abs(a[p][p]) < 1e-12) return null;
            for (int q = p + 1; q < m; q++) {
                double f = a[q][p] / a[p][p];
                for (int k = p; k <= m; k++) a[q][k] -= f * a[p][k];
            }
        }
        double[] sol = new double[m];
        for (int p = m - 1; p >= 0; p--) {
            double s = a[p][m];
            for (int k = p + 1; k < m; k++) s -= a[p][k] * sol[k];
            sol[p] = s / a[p][p];
        }
        double[] out = new double[5];
        for (int p = 0; p < m; p++) out[cols[p]] = sol[p];
        return out;
    }

    /** Correcciones de la base para una época: pr_base - distancia geométrica. */
    static Map<String, Double> baseCorrections(Map<String, List<Eph>> nav, double t, Map<String, Double> ob, double[] xb) {
        Map<String, Double> c = new HashMap<>();
        for (Map.Entry<String, Double> en : ob.entrySet()) {
            Eph e = best(nav, en.getKey(), t);
            if (e == null) continue;
            double[] p = geo(en.getKey().charAt(0), e, t, en.getValue(), xb);
            if (elevation(xb, p) < baseElevationMaskDeg) continue;
            c.put(en.getKey(), en.getValue() - Math.sqrt(sq(p[0] - xb[0]) + sq(p[1] - xb[1]) + sq(p[2] - xb[2])));
        }
        return c;
    }

    // ====================================================================== flujo

    /**
     * @param rover   RINEX del móvil (alineado o no)
     * @param base    RINEX de la base (con su posición en la cabecera)
     * @param nav     navegación RINEX 3 (GPS y Galileo)
     * @param points  CSV de estacionamientos de la app (*_puntos.csv)
     */
    public static Result process(File rover, File base, File nav, File points, Progress p) throws IOException {
        Result res = new Result();
        res.baseName = base.getName();
        p.message("Leyendo navegación…");
        Map<String, List<Eph>> eph = readNav(nav);
        if (eph.isEmpty()) throw new IOException("El fichero de navegación no tiene efemérides GPS ni Galileo");
        p.message("Leyendo observaciones del móvil…");
        ObsFile rov = readObs(rover, null);
        res.roverEpochs = rov.epochs.size();
        p.message("Leyendo observaciones de la base…");
        ObsFile bas = readObs(base, rov.epochs.keySet());
        if (bas.xyz == null || (bas.xyz[0] == 0 && bas.xyz[1] == 0)) throw new IOException("La base no tiene posición en su cabecera");
        if (bas.epochs.isEmpty()) throw new IOException("La base no tiene datos de las horas de la sesión");

        double[] x0 = rov.xyz != null && rov.xyz[0] != 0 ? rov.xyz : bas.xyz;
        res.baseDistanceKm = Math.sqrt(sq(x0[0] - bas.xyz[0]) + sq(x0[1] - bas.xyz[1]) + sq(x0[2] - bas.xyz[2])) / 1000;

        p.message("Calculando " + rov.epochs.size() + " épocas…");
        TreeMap<Long, double[]> sol = new TreeMap<>();
        for (Map.Entry<Long, Map<String, Double>> en : rov.epochs.entrySet()) {
            Map<String, Double> bo = bas.epochs.get(en.getKey());
            if (bo == null) continue;
            double t = rov.exactTime.get(en.getKey());
            Map<String, Double> corr = baseCorrections(eph, en.getKey(), bo, bas.xyz);
            Map<String, Double> sn = rov.snr.get(en.getKey());
            double[] s = solve(eph, t, filterCn0(en.getValue(), sn, minCn0), corr, x0);
            if (s == null && minCn0Fallback < minCn0) {
                s = solve(eph, t, filterCn0(en.getValue(), sn, minCn0Fallback), corr, x0);
            }
            if (s != null) { sol.put(en.getKey(), s); x0 = new double[]{s[0], s[1], s[2]}; }
        }
        res.solvedEpochs = sol.size();
        if (sol.isEmpty()) throw new IOException("Ninguna época con solución DGPS (¿base y móvil sin satélites comunes?)");

        // estacionamientos
        for (String[] pt : readPoints(points)) {
            long a = gpstToSow(pt[1]), b = gpstToSow(pt[2]);
            long a2 = a + Math.round(trimSeconds), b2 = b - Math.round(trimSeconds);
            if (b2 <= a2) { a2 = a; b2 = b; }
            List<double[]> sel = new ArrayList<>();
            int total = 0;
            for (long k = a2; k <= b2; k++) {
                total++;
                double[] s = sol.get(k);
                if (s != null) sel.add(s);
            }
            if (sel.size() < 3) { p.message(pt[0] + ": sin épocas suficientes con solución"); continue; }
            res.points.add(summarize(pt[0], sel, total, Double.parseDouble(pt[3])));
        }
        return res;
    }

    static PointResult summarize(String name, List<double[]> sel, int total, double antenna) {
        int n = sel.size();
        double[] med = new double[3];
        for (int k = 0; k < 3; k++) {
            double[] v = new double[n];
            for (int i = 0; i < n; i++) v[i] = sel.get(i)[k];
            Arrays.sort(v);
            med[k] = v[n / 2];
        }
        double[] llh = RinexTools.ecefToLlh(med[0], med[1], med[2]);
        double la = Math.toRadians(llh[0]), lo = Math.toRadians(llh[1]);
        double[] e = new double[n], nn = new double[n], u = new double[n];
        double sats = 0;
        for (int i = 0; i < n; i++) {
            double dx = sel.get(i)[0] - med[0], dy = sel.get(i)[1] - med[1], dz = sel.get(i)[2] - med[2];
            e[i] = -Math.sin(lo) * dx + Math.cos(lo) * dy;
            nn[i] = -Math.sin(la) * Math.cos(lo) * dx - Math.sin(la) * Math.sin(lo) * dy + Math.cos(la) * dz;
            u[i] = Math.cos(la) * Math.cos(lo) * dx + Math.cos(la) * Math.sin(lo) * dy + Math.sin(la) * dz;
            sats += sel.get(i)[3];
        }
        PointResult r = new PointResult();
        r.name = name;
        r.lat = llh[0]; r.lon = llh[1]; r.antenna = antenna; r.hMark = llh[2] - antenna;
        double[] utm = Utm.fromLatLon(r.lat, r.lon, 0);
        r.zone = (int) utm[0]; r.utmX = utm[1]; r.utmY = utm[2];
        r.epochs = n; r.epochsTotal = total; r.meanSats = sats / n;
        r.sdE = robustSd(e); r.sdN = robustSd(nn); r.sdH = robustSd(u);
        // Las épocas están muy correladas (multitrayecto lento): se cuenta ~1 muestra independiente por minuto.
        double indep = Math.max(1, n / 60.0);
        r.precH = Math.hypot(r.sdE, r.sdN) / Math.sqrt(indep);
        r.precV = r.sdH / Math.sqrt(indep);
        return r;
    }

    /** 1,4826 × mediana de desviaciones absolutas (resistente a épocas malas). */
    static double robustSd(double[] v) {
        double[] a = new double[v.length];
        for (int i = 0; i < v.length; i++) a[i] = Math.abs(v[i]);
        Arrays.sort(a);
        return 1.4826 * a[a.length / 2];
    }

    static final DateTimeFormatter GPST = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss.SSS");

    static long gpstToSow(String s) {
        LocalDateTime t = LocalDateTime.parse(s.trim(), GPST);
        Duration d = Duration.between(LocalDateTime.of(1980, 1, 6, 0, 0), t);
        return Math.floorMod(Math.round(d.toMillis() / 1000.0), WEEK_S);
    }

    /** punto, inicio, fin, antena */
    static List<String[]> readPoints(File f) throws IOException {
        List<String[]> out = new ArrayList<>();
        try (BufferedReader r = reader(f)) {
            String head = r.readLine();
            if (head == null) return out;
            List<String> h = Arrays.asList(head.split(","));
            int iA = h.indexOf("antena_m");
            String l;
            while ((l = r.readLine()) != null) {
                String[] c = l.split(",", -1);
                if (c.length < 3 || c[0].isEmpty()) continue;
                String ant = iA >= 0 && iA < c.length && !c[iA].isEmpty() ? c[iA] : "0";
                out.add(new String[]{c[0], c[1], c[2], ant});
            }
        }
        return out;
    }

    // ============================================================ capacidad del móvil

    /**
     * true si la sesión tiene fase portadora (ADR) o segunda frecuencia (L5/E5a/B2a).
     * Solo entonces la corrección con la base mejora al GPS del propio móvil.
     */
    public static boolean hasCarrierOrDualFreq(File rover) throws IOException {
        Map<Character, List<String>> types = new HashMap<>();
        try (BufferedReader r = reader(rover)) {
            String l; char cur = ' ';
            while ((l = r.readLine()) != null) {
                String lab = l.length() > 60 ? l.substring(60).trim() : "";
                if (lab.equals("SYS / # / OBS TYPES")) {
                    if (l.charAt(0) != ' ') cur = l.charAt(0);
                    List<String> all = types.computeIfAbsent(cur, k -> new ArrayList<>());
                    for (String ty : l.substring(7, Math.min(60, l.length())).trim().split("\\s+"))
                        if (ty.length() == 3) all.add(ty);
                } else if (lab.equals("END OF HEADER")) break;
            }
            // columnas de fase (L*) o de código en 2.ª frecuencia (C5*, C7*)
            Map<Character, List<Integer>> idx = new HashMap<>();
            for (Map.Entry<Character, List<String>> e : types.entrySet()) {
                List<Integer> ii = new ArrayList<>();
                for (int k = 0; k < e.getValue().size(); k++) {
                    String ty = e.getValue().get(k);
                    if (ty.charAt(0) == 'L' || (ty.charAt(0) == 'C' && (ty.charAt(1) == '5' || ty.charAt(1) == '7'))) ii.add(k);
                }
                idx.put(e.getKey(), ii);
            }
            int n = 0;
            while ((l = r.readLine()) != null && n++ < 200_000) {
                if (l.isEmpty() || l.charAt(0) == '>') continue;
                List<Integer> ii = idx.get(l.charAt(0));
                if (ii == null) continue;
                for (int k : ii) {
                    int a = 3 + 16 * k;
                    if (a >= l.length()) continue;
                    String v = l.substring(a, Math.min(a + 14, l.length())).trim();
                    if (v.isEmpty()) continue;
                    try { if (Double.parseDouble(v) != 0) return true; } catch (NumberFormatException ignored) { }
                }
            }
        }
        return false;
    }

    /** Coordenadas a partir de la mediana de la posición del propio móvil (*_puntos.csv). */
    public static Result fromPhoneFixes(File points) throws IOException {
        Result res = new Result();
        res.method = "MOVIL";
        res.baseName = "";
        try (BufferedReader r = reader(points)) {
            String head = r.readLine();
            if (head == null) return res;
            List<String> h = Arrays.asList(head.split(","));
            int iA = h.indexOf("antena_m"), iLa = h.indexOf("lat_movil"), iLo = h.indexOf("lon_movil"),
                    iH = h.indexOf("h_movil"), iN = h.indexOf("n_movil"), iE = h.indexOf("epocas"),
                    iPh = h.indexOf("precision_h_movil_m"), iPv = h.indexOf("precision_v_movil_m");
            String l;
            while ((l = r.readLine()) != null) {
                String[] c = l.split(",", -1);
                if (c.length < 3 || c[0].isEmpty()) continue;
                double lat = num(c, iLa), lon = num(c, iLo), hh = num(c, iH);
                if (Double.isNaN(lat) || Double.isNaN(lon)) continue;
                PointResult p = new PointResult();
                p.name = c[0];
                p.antenna = Double.isNaN(num(c, iA)) ? 0 : num(c, iA);
                p.lat = lat; p.lon = lon;
                p.hMark = Double.isNaN(hh) ? Double.NaN : hh - p.antenna;
                double[] utm = Utm.fromLatLon(lat, lon, 0);
                p.zone = (int) utm[0]; p.utmX = utm[1]; p.utmY = utm[2];
                p.precH = num(c, iPh); p.precV = num(c, iPv);
                p.sdE = p.sdN = p.sdH = Double.NaN;
                double ne = num(c, iN);
                p.epochs = Double.isNaN(ne) ? (int) Math.max(0, num(c, iE)) : (int) ne;
                p.epochsTotal = Double.isNaN(num(c, iE)) ? p.epochs : (int) num(c, iE);
                p.meanSats = Double.NaN;
                res.points.add(p);
            }
        }
        res.roverEpochs = res.solvedEpochs = 0;
        return res;
    }

    private static double num(String[] c, int i) {
        if (i < 0 || i >= c.length || c[i].trim().isEmpty()) return Double.NaN;
        try { return Double.parseDouble(c[i].trim()); } catch (NumberFormatException e) { return Double.NaN; }
    }

    private static String fm(String fmt, double v) { return Double.isNaN(v) ? "" : String.format(Locale.ROOT, fmt, v); }

    // ===================================================================== salida

    public static void writeCsv(Result r, File f) throws IOException {
        StringBuilder sb = new StringBuilder("punto,lat,lon,h_elip_marca,antena_m,huso,utm_x,utm_y,"
                + "precision_h_m,precision_v_m,sd_e_m,sd_n_m,sd_h_m,epocas,epocas_total,sats_medio,metodo,base\n");
        for (PointResult p : r.points) {
            sb.append(String.join(",", p.name, fm("%.9f", p.lat), fm("%.9f", p.lon), fm("%.3f", p.hMark),
                    fm("%.3f", p.antenna), String.valueOf(p.zone), fm("%.3f", p.utmX), fm("%.3f", p.utmY),
                    fm("%.2f", p.precH), fm("%.2f", p.precV), fm("%.2f", p.sdE), fm("%.2f", p.sdN), fm("%.2f", p.sdH),
                    String.valueOf(p.epochs), String.valueOf(p.epochsTotal), fm("%.1f", p.meanSats),
                    r.method, r.baseName == null ? "" : r.baseName)).append('\n');
        }
        java.nio.file.Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static void writeKml(Result r, File f) throws IOException {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n");
        for (PointResult p : r.points) {
            String desc = "MOVIL".equals(r.method)
                    ? "GPS del móvil (mediana del estacionamiento)" + (Double.isNaN(p.precH) ? ""
                        : String.format(Locale.ROOT, " · precisión Android ±%.1f m (H)", p.precH)
                          + (Double.isNaN(p.precV) ? "" : String.format(Locale.ROOT, " ±%.1f m (V)", p.precV)))
                    : String.format(Locale.ROOT, "DGPS · precisión estimada ±%.1f m (H) ±%.1f m (V) · %d épocas · %.1f satélites · base %s",
                        p.precH, p.precV, p.epochs, p.meanSats, r.baseName);
            double hz = Double.isNaN(p.hMark) ? 0 : p.hMark;
            sb.append(String.format(Locale.ROOT, "  <Placemark>\n    <name>%s</name>\n    <description><![CDATA["
                            + "%s<br/>UTM %dN: %.3f / %.3f · h elip marca %s m]]></description>\n"
                            + "    <Point><coordinates>%.9f,%.9f,%.3f</coordinates></Point>\n  </Placemark>\n",
                    xml(p.name), xml(desc), p.zone, p.utmX, p.utmY, fm("%.3f", p.hMark), p.lon, p.lat, hz));
        }
        sb.append("</Document>\n</kml>\n");
        java.nio.file.Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static double sq(double v) { return v * v; }

    static BufferedReader reader(File f) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.US_ASCII), 1 << 16);
    }
}
