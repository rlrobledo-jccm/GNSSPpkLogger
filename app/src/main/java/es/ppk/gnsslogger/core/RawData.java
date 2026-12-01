package es.ppk.gnsslogger.core;

/**
 * Copias "planas" de GnssClock y GnssMeasurement de Android, para que el núcleo
 * no dependa del SDK de Android y se pueda probar en cualquier JVM.
 * Las constantes tienen los mismos valores que en android.location.*.
 */
public final class RawData {
    private RawData() {}

    // GnssStatus.CONSTELLATION_*
    public static final int CONST_GPS = 1, CONST_SBAS = 2, CONST_GLONASS = 3,
            CONST_QZSS = 4, CONST_BEIDOU = 5, CONST_GALILEO = 6, CONST_IRNSS = 7;

    // GnssMeasurement.STATE_*
    public static final int STATE_CODE_LOCK = 1;
    public static final int STATE_TOW_DECODED = 8;
    public static final int STATE_GLO_TOD_DECODED = 128;
    public static final int STATE_GAL_E1C_2ND_CODE_LOCK = 2048;
    public static final int STATE_TOW_KNOWN = 16384;
    public static final int STATE_GLO_TOD_KNOWN = 32768;

    // GnssMeasurement.ADR_STATE_*
    public static final int ADR_STATE_VALID = 1;
    public static final int ADR_STATE_RESET = 2;
    public static final int ADR_STATE_CYCLE_SLIP = 4;
    public static final int ADR_STATE_HALF_CYCLE_RESOLVED = 8;
    public static final int ADR_STATE_HALF_CYCLE_REPORTED = 16;

    public static final class Clock {
        public long timeNanos;
        public boolean hasFullBiasNanos;
        public long fullBiasNanos;
        public boolean hasBiasNanos;
        public double biasNanos;
        /** Contador de discontinuidades del reloj del receptor (cortes de seguimiento). */
        public int hwClockDiscontinuityCount;
    }

    public static final class Measurement {
        public int constellation;
        public int svid;
        public int state;
        public long receivedSvTimeNanos;
        public long receivedSvTimeUncertaintyNanos;
        public double timeOffsetNanos;
        public double cn0DbHz;
        public double pseudorangeRateMps;
        public int adrState;
        public double adrMeters;
        /** NaN si el móvil no informa de la frecuencia portadora. */
        public double carrierFrequencyHz = Double.NaN;
        public String codeType; // puede ser null
    }
}
