package es.ppk.gnsslogger.core;

/** Utilidades geodésicas mínimas (WGS84 / GRS80, diferencia despreciable aquí). */
public final class Geo {
    private Geo() {}

    private static final double A = 6378137.0;
    private static final double F = 1.0 / 298.257223563;
    private static final double E2 = F * (2 - F);

    public static double[] llhToEcef(double latDeg, double lonDeg, double h) {
        double lat = Math.toRadians(latDeg), lon = Math.toRadians(lonDeg);
        double sl = Math.sin(lat), cl = Math.cos(lat);
        double n = A / Math.sqrt(1 - E2 * sl * sl);
        return new double[]{
                (n + h) * cl * Math.cos(lon),
                (n + h) * cl * Math.sin(lon),
                (n * (1 - E2) + h) * sl
        };
    }
}
