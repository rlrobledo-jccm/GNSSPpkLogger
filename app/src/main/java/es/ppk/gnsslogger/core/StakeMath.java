package es.ppk.gnsslogger.core;

/** Cálculos de replanteo: incrementos Norte/Este, distancia y rumbo. */
public final class StakeMath {
    private StakeMath() {}

    private static final double A = 6378137.0;
    private static final double F = 1.0 / 298.257222101;
    private static final double E2 = F * (2 - F);

    public static final class Offset {
        public double dNorth, dEast, distance, bearingDeg; // rumbo 0-360 desde el norte geográfico
    }

    /**
     * Incrementos del punto actual al objetivo. Usa los radios del elipsoide en la
     * latitud media: error < 1 mm a 1 km y < 0,1 % a 50 km, más que suficiente
     * para replanteo.
     */
    public static Offset offset(double latFrom, double lonFrom, double latTo, double lonTo) {
        double phi = Math.toRadians((latFrom + latTo) / 2);
        double s2 = Math.sin(phi) * Math.sin(phi);
        double n = A / Math.sqrt(1 - E2 * s2);
        double m = A * (1 - E2) / Math.pow(1 - E2 * s2, 1.5);
        Offset o = new Offset();
        o.dNorth = Math.toRadians(latTo - latFrom) * m;
        double dLon = lonTo - lonFrom;
        if (dLon > 180) dLon -= 360;
        if (dLon < -180) dLon += 360;
        o.dEast = Math.toRadians(dLon) * n * Math.cos(phi);
        o.distance = Math.hypot(o.dNorth, o.dEast);
        double b = Math.toDegrees(Math.atan2(o.dEast, o.dNorth));
        o.bearingDeg = b < 0 ? b + 360 : b;
        return o;
    }

    /** Ángulo -180..180 que hay que girar desde el rumbo actual para encarar el objetivo. */
    public static double relativeAngle(double bearingToTarget, double heading) {
        double r = (bearingToTarget - heading) % 360;
        if (r > 180) r -= 360;
        if (r < -180) r += 360;
        return r;
    }

    /** "N 23°" estilo brújula de 8 rumbos para mostrar. */
    public static String compassName(double deg) {
        String[] n = {"N", "NE", "E", "SE", "S", "SO", "O", "NO"};
        return n[(int) Math.round(((deg % 360) + 360) % 360 / 45.0) % 8];
    }
}
