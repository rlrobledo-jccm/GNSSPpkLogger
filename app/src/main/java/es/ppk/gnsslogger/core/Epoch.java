package es.ppk.gnsslogger.core;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.TreeMap;

/** Una época de observación ya convertida a observables RINEX. */
public final class Epoch {

    public static final long WEEK_NS = 604800L * 1_000_000_000L;
    private static final LocalDateTime GPS_EPOCH = LocalDateTime.of(1980, 1, 6, 0, 0, 0);

    /** Semana GPS. */
    public final long week;
    /** Nanosegundos (enteros) dentro de la semana. */
    public final long towNanos;
    /** Fracción de nanosegundo (puede ser negativa), se suma a towNanos. */
    public final double fracNanos;

    /** Clave: "G05", "E11", ... ordenadas alfabéticamente. */
    public final Map<String, SatObs> sats = new TreeMap<>();

    public Epoch(long week, long towNanos, double fracNanos) {
        this.week = week;
        this.towNanos = towNanos;
        this.fracNanos = fracNanos;
    }

    /** Segundos de semana GPS (para calcular intervalos). */
    public double towSeconds() {
        return towNanos * 1e-9 + fracNanos * 1e-9;
    }

    /** Tiempo GPS continuo en segundos desde 1980-01-06. */
    public double gpsSeconds() {
        return week * 604800.0 + towSeconds();
    }

    /** Fecha/hora GPS de calendario; segundos con fracción aparte. */
    public int[] calendar() {
        long wholeSec = Math.floorDiv(towNanos, 1_000_000_000L);
        LocalDateTime t = GPS_EPOCH.plusDays(week * 7).plusSeconds(wholeSec);
        return new int[]{t.getYear(), t.getMonthValue(), t.getDayOfMonth(),
                t.getHour(), t.getMinute(), t.getSecond()};
    }

    /** Segundos del minuto con decimales (p.ej. 12.3456789). */
    public double secondsOfMinute() {
        int[] c = calendar();
        long subNs = Math.floorMod(towNanos, 1_000_000_000L);
        return c[5] + (subNs + fracNanos) * 1e-9;
    }

    /** "2026/12/01 12:00:00.000" (formato de tiempo de RTKLIB, escala GPST). */
    public String gpstString() {
        double s = secondsOfMinute();
        int[] c = calendar();
        // Redondeo a milisegundos sin desbordar a 60.000
        long ms = Math.round(s * 1000.0);
        if (ms >= 60000) ms = 59999;
        return String.format(java.util.Locale.ROOT, "%04d/%02d/%02d %02d:%02d:%02d.%03d",
                c[0], c[1], c[2], c[3], c[4], ms / 1000, ms % 1000);
    }

    /**
     * Hora UTC en el formato de Emlid Flow / Emlid Studio:
     * "2026-12-01 12:00:00.3 UTC+00:00" (GPST - segundos intercalares).
     */
    public String utcEmlidString(int leapSeconds) {
        long ns = towNanos - leapSeconds * 1_000_000_000L + Math.round(fracNanos);
        long wholeSec = Math.floorDiv(ns, 1_000_000_000L);
        long tenths = Math.floorMod(ns, 1_000_000_000L) / 100_000_000L;
        LocalDateTime t = GPS_EPOCH.plusDays(week * 7).plusSeconds(wholeSec);
        return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d.%d UTC+00:00",
                t.getYear(), t.getMonthValue(), t.getDayOfMonth(), t.getHour(), t.getMinute(),
                t.getSecond(), tenths);
    }

    /** Observables de un satélite. Clave: ranura de señal ("1C", "5Q", "2I"...). */
    public static final class SatObs {
        public final char sys;
        public final int prn;
        public final Map<String, Signal> signals = new TreeMap<>();

        public SatObs(char sys, int prn) {
            this.sys = sys;
            this.prn = prn;
        }

        public String id() {
            return String.format(java.util.Locale.ROOT, "%c%02d", sys, prn);
        }
    }

    public static final class Signal {
        public double pseudorange = Double.NaN; // m
        public double phase = Double.NaN;       // ciclos
        public double doppler = Double.NaN;     // Hz
        public double snr = Double.NaN;         // dB-Hz
        public int lli;                         // bit0 pérdida de enganche, bit1 medio ciclo
        public double frequencyHz = Double.NaN;
        /** Velocidad de cambio de la pseudodistancia (m/s), para alinear épocas. */
        public double rangeRate = Double.NaN;
    }
}
