package es.ppk.gnsslogger.core;

import java.util.Collection;

/**
 * Convierte las medidas brutas de Android en observables RINEX
 * (pseudodistancia, fase, Doppler, C/N0).
 *
 * Fórmulas según "Using GNSS Raw Measurements on Android Devices" (GSA, 2017)
 * y el código de GPS Measurement Tools de Google.
 */
public final class ObsBuilder {

    public static final double C = 299_792_458.0;
    static final long SEC = 1_000_000_000L;
    static final long DAY_NS = 86_400L * SEC;
    static final long WEEK_NS = Epoch.WEEK_NS;
    static final long MS100 = 100_000_000L;
    /** Segundos intercalares GPS-UTC vigentes (18 s desde 2017). */
    public static int leapSeconds = 18;
    /** Incertidumbre máxima de tiempo de recepción admitida para el código. */
    public static long maxTimeUncertaintyNs = 500;
    /**
     * Lleva cada época al segundo GPS entero más próximo, corrigiendo código y
     * fase con la velocidad de cambio de la pseudodistancia. Así las épocas del
     * móvil coinciden con las de la estación base (Emlid Studio y RTKLIB exigen
     * que estén casi sincronizadas).
     */
    public static boolean alignToWholeSecond = true;

    private ObsBuilder() {}

    /** Devuelve null si el reloj aún no tiene sesgo completo (sin solución de tiempo). */
    public static Epoch build(RawData.Clock clk, Collection<RawData.Measurement> ms) {
        if (!clk.hasFullBiasNanos) return null;
        long fullTime = clk.timeNanos - clk.fullBiasNanos;   // ns desde época GPS (entero)
        double bias = clk.hasBiasNanos ? clk.biasNanos : 0.0;
        long week = Math.floorDiv(fullTime, WEEK_NS);
        long tow = fullTime - week * WEEK_NS;
        Epoch ep = new Epoch(week, tow, -bias);

        for (RawData.Measurement m : ms) {
            char sys = sysChar(m.constellation);
            if (sys == 0) continue;
            int prn = prn(sys, m.svid);
            if (prn <= 0) continue;
            String slot = slot(sys, m.carrierFrequencyHz);
            if (slot == null) continue;

            String id = String.format(java.util.Locale.ROOT, "%c%02d", sys, prn);
            Epoch.SatObs so = ep.sats.get(id);
            if (so == null) {
                so = new Epoch.SatObs(sys, prn);
            }
            if (so.signals.containsKey(slot)) continue; // ya hay una medida en esa banda
            Epoch.Signal s = new Epoch.Signal();

            double freq = !Double.isNaN(m.carrierFrequencyHz) ? m.carrierFrequencyHz
                    : nominalFrequency(sys, slot);
            s.frequencyHz = freq;

            s.pseudorange = pseudorange(sys, m, fullTime, tow, bias);
            s.rangeRate = m.pseudorangeRateMps;

            if (!Double.isNaN(freq)) {
                double lambda = C / freq;
                s.doppler = -m.pseudorangeRateMps / lambda;
                if ((m.adrState & RawData.ADR_STATE_VALID) != 0 && m.adrMeters != 0.0) {
                    s.phase = m.adrMeters / lambda;
                    if ((m.adrState & (RawData.ADR_STATE_RESET | RawData.ADR_STATE_CYCLE_SLIP)) != 0) {
                        s.lli |= 1;
                    }
                    if ((m.adrState & RawData.ADR_STATE_HALF_CYCLE_REPORTED) != 0
                            && (m.adrState & RawData.ADR_STATE_HALF_CYCLE_RESOLVED) == 0) {
                        s.lli |= 2;
                    }
                }
            }
            if (m.cn0DbHz > 0) s.snr = m.cn0DbHz;

            // Sin código ni fase, no aporta nada
            if (Double.isNaN(s.pseudorange) && Double.isNaN(s.phase)) continue;
            so.signals.put(slot, s);
            ep.sats.put(id, so);
        }
        return alignToWholeSecond ? align(ep) : ep;
    }

    /** Desplaza la época al segundo entero más cercano (|dt| <= 0,5 s). */
    static Epoch align(Epoch ep) {
        long sec = 1_000_000_000L;
        double exactNs = ep.towNanos + ep.fracNanos;          // tiempo real de la época
        long rounded = Math.round(exactNs / sec) * sec;       // segundo entero más próximo
        double dt = (rounded - exactNs) * 1e-9;               // s
        long week = ep.week;
        if (rounded >= Epoch.WEEK_NS) { rounded -= Epoch.WEEK_NS; week++; }
        Epoch out = new Epoch(week, rounded, 0.0);
        for (java.util.Map.Entry<String, Epoch.SatObs> e : ep.sats.entrySet()) {
            for (Epoch.Signal s : e.getValue().signals.values()) {
                if (Double.isNaN(s.rangeRate)) continue;
                if (!Double.isNaN(s.pseudorange)) s.pseudorange += s.rangeRate * dt;
                if (!Double.isNaN(s.phase) && !Double.isNaN(s.frequencyHz)) {
                    s.phase += s.rangeRate * dt / (C / s.frequencyHz);
                }
            }
            out.sats.put(e.getKey(), e.getValue());
        }
        return out;
    }

    static double pseudorange(char sys, RawData.Measurement m, long fullTime, long tow, double bias) {
        if (m.receivedSvTimeUncertaintyNanos > maxTimeUncertaintyNs) return Double.NaN;
        boolean towOk = (m.state & (RawData.STATE_TOW_DECODED | RawData.STATE_TOW_KNOWN)) != 0;
        long tRx, period;
        switch (sys) {
            case 'G':
            case 'J':
                if (!towOk) return Double.NaN;
                tRx = tow; period = WEEK_NS;
                break;
            case 'E':
                if (towOk) {
                    tRx = tow; period = WEEK_NS;
                } else if ((m.state & RawData.STATE_GAL_E1C_2ND_CODE_LOCK) != 0) {
                    tRx = Math.floorMod(tow, MS100); period = MS100;
                } else return Double.NaN;
                break;
            case 'C':
                if (!towOk) return Double.NaN;
                tRx = Math.floorMod(tow - 14L * SEC, WEEK_NS); period = WEEK_NS; // BDT = GPST - 14 s
                break;
            case 'R':
                if ((m.state & (RawData.STATE_GLO_TOD_DECODED | RawData.STATE_GLO_TOD_KNOWN)) == 0)
                    return Double.NaN;
                long dayNs = Math.floorMod(fullTime, DAY_NS);
                tRx = Math.floorMod(dayNs + 3L * 3600L * SEC - leapSeconds * SEC, DAY_NS); // hora de Moscú (UTC+3)
                period = DAY_NS;
                break;
            default:
                return Double.NaN;
        }
        long diff = Math.floorMod(tRx - m.receivedSvTimeNanos, period);
        double prNs = diff + (m.timeOffsetNanos - bias);
        double pr = prNs * 1e-9 * C;
        if (pr < 1.0e7 || pr > 5.0e7) return Double.NaN; // fuera de rango físico
        return pr;
    }

    public static char sysChar(int constellation) {
        switch (constellation) {
            case RawData.CONST_GPS: return 'G';
            case RawData.CONST_GLONASS: return 'R';
            case RawData.CONST_GALILEO: return 'E';
            case RawData.CONST_BEIDOU: return 'C';
            case RawData.CONST_QZSS: return 'J';
            default: return 0; // SBAS e IRNSS no se registran
        }
    }

    static int prn(char sys, int svid) {
        switch (sys) {
            case 'J': return (svid >= 193 && svid <= 202) ? svid - 192 : -1;
            case 'R': return (svid >= 1 && svid <= 24) ? svid : -1; // 93-106 = canal sin número orbital
            default: return (svid >= 1 && svid <= 63) ? svid : -1;
        }
    }

    static boolean near(double f, double ref) {
        return Math.abs(f - ref) < 1.0e6;
    }

    /** Ranura RINEX (banda + atributo) a partir de la frecuencia portadora. */
    public static String slot(char sys, double f) {
        boolean noF = Double.isNaN(f);
        switch (sys) {
            case 'G':
            case 'J':
                if (noF || near(f, 1575.42e6)) return "1C";
                if (near(f, 1176.45e6)) return "5Q";
                return null;
            case 'E':
                if (noF || near(f, 1575.42e6)) return "1C";
                if (near(f, 1176.45e6)) return "5Q";
                return null;
            case 'C':
                if (noF || near(f, 1561.098e6)) return "2I";
                if (near(f, 1575.42e6)) return "1P";
                if (near(f, 1176.45e6)) return "5P";
                return null;
            case 'R':
                if (noF || (f > 1597e6 && f < 1607e6)) return "1C";
                return null;
            default:
                return null;
        }
    }

    static double nominalFrequency(char sys, String slot) {
        switch (slot) {
            case "1C": return sys == 'R' ? Double.NaN : 1575.42e6; // GLONASS FDMA sin canal: desconocida
            case "1P": return 1575.42e6;
            case "5Q":
            case "5P": return 1176.45e6;
            case "2I": return 1561.098e6;
            default: return Double.NaN;
        }
    }

    /** Número de canal de frecuencia GLONASS (k) a partir de la portadora G1. */
    public static Integer glonassChannel(double f) {
        if (Double.isNaN(f)) return null;
        long k = Math.round((f - 1602.0e6) / 562_500.0);
        if (k < -7 || k > 6) return null;
        return (int) k;
    }
}
