package es.ppk.gnsslogger.core;

/** Punto a replantear (WGS84/ETRS89, grados y metros elipsoidales). */
public final class TargetPoint {
    public final String name;
    public final double lat, lon;
    public final double h; // NaN si no viene
    public final String description;

    public TargetPoint(String name, double lat, double lon, double h, String description) {
        this.name = name;
        this.lat = lat;
        this.lon = lon;
        this.h = h;
        this.description = description;
    }
}
