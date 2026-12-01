package es.ppk.gnsslogger.core;

/** UTM <-> geográficas sobre GRS80 (ETRS89). Series de Krüger hasta n^6 (error < 1 mm). */
public final class Utm {
    private Utm() {}

    private static final double A = 6378137.0;
    private static final double F = 1.0 / 298.257222101;
    private static final double K0 = 0.9996;

    /** Devuelve {lat, lon} en grados. Hemisferio norte. */
    public static double[] toLatLon(int zone, double x, double y) {
        double n = F / (2 - F);
        double n2 = n * n, n3 = n2 * n, n4 = n3 * n, n5 = n4 * n, n6 = n5 * n;
        double a = A / (1 + n) * (1 + n2 / 4 + n4 / 64 + n6 / 256);
        double[] beta = {
                n / 2 - 2 * n2 / 3 + 37 * n3 / 96 - n4 / 360 - 81 * n5 / 512 + 96199 * n6 / 604800,
                n2 / 48 + n3 / 15 - 437 * n4 / 1440 + 46 * n5 / 105 - 1118711 * n6 / 3870720,
                17 * n3 / 480 - 37 * n4 / 840 - 209 * n5 / 4480 + 5569 * n6 / 90720,
                4397 * n4 / 161280 - 11 * n5 / 504 - 830251 * n6 / 7257600,
                4583 * n5 / 161280 - 108847 * n6 / 3991680,
                20648693 * n6 / 638668800
        };
        double xi = y / (K0 * a);
        double eta = (x - 500000.0) / (K0 * a);
        double xiP = xi, etaP = eta;
        for (int j = 1; j <= 6; j++) {
            xiP -= beta[j - 1] * Math.sin(2 * j * xi) * Math.cosh(2 * j * eta);
            etaP -= beta[j - 1] * Math.cos(2 * j * xi) * Math.sinh(2 * j * eta);
        }
        double tauP = Math.sin(xiP) / Math.sqrt(Math.sinh(etaP) * Math.sinh(etaP) + Math.cos(xiP) * Math.cos(xiP));
        double lam = Math.atan2(Math.sinh(etaP), Math.cos(xiP));
        // tau a partir de tau' (iteración de Newton, Karney 2011)
        double e2 = F * (2 - F), e = Math.sqrt(e2);
        double tau = tauP;
        for (int i = 0; i < 6; i++) {
            double sigma = Math.sinh(e * atanh(e * tau / Math.sqrt(1 + tau * tau)));
            double tauI = tau * Math.sqrt(1 + sigma * sigma) - sigma * Math.sqrt(1 + tau * tau);
            double d = (tauP - tauI) / Math.sqrt(1 + tauI * tauI)
                    * (1 + (1 - e2) * tau * tau) / ((1 - e2) * Math.sqrt(1 + tau * tau));
            tau += d;
            if (Math.abs(d) < 1e-14) break;
        }
        double lat = Math.toDegrees(Math.atan(tau));
        double lon0 = (zone - 1) * 6 - 180 + 3;
        return new double[]{lat, lon0 + Math.toDegrees(lam)};
    }

    /** Geográficas → {huso, X, Y} (hemisferio norte; huso automático si zone <= 0). */
    public static double[] fromLatLon(double lat, double lon, int zone) {
        if (zone <= 0) zone = (int) Math.floor((lon + 180) / 6) + 1;
        double n = F / (2 - F);
        double n2 = n * n, n3 = n2 * n, n4 = n3 * n, n5 = n4 * n, n6 = n5 * n;
        double a = A / (1 + n) * (1 + n2 / 4 + n4 / 64 + n6 / 256);
        double[] alpha = {
                n / 2 - 2 * n2 / 3 + 5 * n3 / 16 + 41 * n4 / 180 - 127 * n5 / 288 + 7891 * n6 / 37800,
                13 * n2 / 48 - 3 * n3 / 5 + 557 * n4 / 1440 + 281 * n5 / 630 - 1983433 * n6 / 1935360,
                61 * n3 / 240 - 103 * n4 / 140 + 15061 * n5 / 26880 + 167603 * n6 / 181440,
                49561 * n4 / 161280 - 179 * n5 / 168 + 6601661 * n6 / 7257600,
                34729 * n5 / 80640 - 3418889 * n6 / 1995840,
                212378941 * n6 / 319334400
        };
        double e = Math.sqrt(F * (2 - F));
        double phi = Math.toRadians(lat);
        double lam = Math.toRadians(lon - ((zone - 1) * 6 - 180 + 3));
        double t = Math.sinh(atanh(Math.sin(phi)) - e * atanh(e * Math.sin(phi)));
        double xiP = Math.atan2(t, Math.cos(lam));
        double etaP = atanh(Math.sin(lam) / Math.sqrt(1 + t * t));
        double xi = xiP, eta = etaP;
        for (int j = 1; j <= 6; j++) {
            xi += alpha[j - 1] * Math.sin(2 * j * xiP) * Math.cosh(2 * j * etaP);
            eta += alpha[j - 1] * Math.cos(2 * j * xiP) * Math.sinh(2 * j * etaP);
        }
        return new double[]{zone, 500000.0 + K0 * a * eta, K0 * a * xi};
    }

    private static double atanh(double v) {
        return 0.5 * Math.log((1 + v) / (1 - v));
    }

    /** ¿Parecen coordenadas UTM (X entre 100 y 900 km, Y entre 1000 y 10 000 km)? */
    public static boolean looksUtm(double x, double y) {
        return x > 100_000 && x < 900_000 && y > 1_000_000 && y < 10_000_000; // norte > ~9°
    }
}
