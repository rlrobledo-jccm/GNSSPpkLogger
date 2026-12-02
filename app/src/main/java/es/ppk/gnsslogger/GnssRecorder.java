package es.ppk.gnsslogger;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.GnssClock;
import android.location.GnssMeasurement;
import android.location.GnssMeasurementRequest;
import android.location.GnssMeasurementsEvent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executor;

import es.ppk.gnsslogger.core.Epoch;
import es.ppk.gnsslogger.core.ObsBuilder;
import es.ppk.gnsslogger.core.PointLog;
import es.ppk.gnsslogger.core.RawData;
import es.ppk.gnsslogger.core.RinexObsWriter;

/**
 * Gestiona la sesión de grabación: recibe las medidas GNSS brutas, las escribe
 * en RINEX y lleva el registro de estacionamientos, dentro de la carpeta del proyecto.
 * Todo el trabajo con ficheros ocurre en un hilo propio.
 */
public final class GnssRecorder {

    /** Estadísticas de cada época para mostrar en pantalla. */
    public static final class Stats {
        public int satsTotal;        // satélites con alguna observación escrita
        public int withCode;         // señales con pseudodistancia
        public int withPhase;        // señales con fase válida (ADR)
        public int dualFreq;         // satélites con L5/E5a/B2a
        public double meanCn0;
        public long epochsWritten;
        public long epochsWithPhase; // épocas con al menos una fase
        public int rawMeasurements;  // medidas recibidas de Android (antes de filtrar)
        public String gpst;
        public String pointName;     // estacionamiento abierto (o null)
        public double pointSeconds;
        public int pointEpochs;
        public int trackingBreaks;   // cortes de seguimiento detectados desde el inicio
    }

    public interface Listener {
        void onStats(Stats s);
        void onLocation(Location l);
        void onMessage(String msg);
        void onStopped(List<File> files);
    }

    private final Context ctx;
    private final Listener listener;
    private final LocationManager lm;
    private HandlerThread thread;
    private Handler handler;

    private RinexObsWriter writer;
    private PointLog points;
    private File dir, obsFile, pointsFile, emlidFile;
    private String session;
    private volatile boolean recording;
    private long epochsWithPhase;
    private int lastDiscontinuity = Integer.MIN_VALUE;
    private int trackingBreaks;
    private double sumLat, sumLon, sumH;
    private int nLoc;
    private final List<String> closedPoints = new ArrayList<>();

    public GnssRecorder(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
    }

    public boolean isRecording() { return recording; }

    // ------------------------------------------------------------------ sesión

    @SuppressLint("MissingPermission") // el permiso se comprueba en MainActivity
    public void start(File outDir, String sessionName) throws IOException {
        if (recording) return;
        session = sanitize(sessionName.isEmpty() ? "PPK" : sessionName);
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        String stamp = f.format(new Date());
        String yy = stamp.substring(2, 4);

        dir = outDir;
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("No se pudo crear " + dir);
        String base = session + "_" + stamp;
        obsFile = new File(dir, base + "." + yy + "o");
        pointsFile = new File(dir, base + "_puntos.csv");
        emlidFile = new File(dir, base + "_emlid.csv");
        writer = new RinexObsWriter(new File(dir, base + ".body.tmp"));
        points = new PointLog(pointsFile, emlidFile);
        epochsWithPhase = 0;
        lastDiscontinuity = Integer.MIN_VALUE;
        trackingBreaks = 0;
        sumLat = sumLon = sumH = 0; nLoc = 0;
        closedPoints.clear();

        thread = new HandlerThread("gnss-rec");
        thread.start();
        handler = new Handler(thread.getLooper());

        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, thread.getLooper());
        if (Build.VERSION.SDK_INT >= 31) {
            // Seguimiento completo: desactiva el duty cycling sin tocar las opciones de desarrollador
            GnssMeasurementRequest req = new GnssMeasurementRequest.Builder()
                    .setFullTracking(true).build();
            Executor ex = handler::post;
            lm.registerGnssMeasurementsCallback(req, ex, measCallback);
        } else {
            lm.registerGnssMeasurementsCallback(measCallback, handler);
        }
        recording = true;
        listener.onMessage("Grabando: " + obsFile.getName());
    }

    /**
     * Detiene la grabación. El cierre de ficheros se hace en segundo plano; al
     * terminar se llama a {@link Listener#onStopped}.
     */
    public void stop() {
        if (!recording) return;
        recording = false;
        lm.unregisterGnssMeasurementsCallback(measCallback);
        lm.removeUpdates(locListener);
        final HandlerThread t = thread;
        handler.post(() -> {
            List<File> files = new ArrayList<>();
            try {
                points.finish();
                RinexObsWriter.HeaderInfo hi = new RinexObsWriter.HeaderInfo();
                hi.markerName = session;
                hi.receiverType = Build.MANUFACTURER + " " + Build.MODEL;
                hi.receiverVersion = "Android " + Build.VERSION.RELEASE;
                hi.antennaType = Build.MODEL + " INTERNAL";
                hi.comment = "Grabado con GnssPpkLogger\nAntena interna del movil, sin calibrar";
                if (nLoc > 0) {
                    hi.lat = sumLat / nLoc; hi.lon = sumLon / nLoc; hi.h = sumH / nLoc;
                }
                writer.finish(obsFile, hi);
                files.add(obsFile);
                files.add(pointsFile);
                files.add(emlidFile);
            } catch (IOException e) {
                listener.onMessage("Error al cerrar: " + e.getMessage()
                        + ". Los ficheros siguen en " + dir.getAbsolutePath());
            }
            listener.onStopped(files);
            t.quitSafely();
        });
    }

    // ---------------------------------------------------------- estacionamiento

    public void openPoint(String name, double antennaHeightM) {
        handler.post(() -> {
            if (points.isOpen()) closePointInternal();
            points.open(name, antennaHeightM);
        });
    }

    public void closePoint() {
        handler.post(this::closePointInternal);
    }

    private void closePointInternal() {
        try {
            String r = points.close();
            if (r != null) {
                closedPoints.add(r);
                listener.onMessage("Punto guardado — " + r);
            }
        } catch (IOException e) {
            listener.onMessage("Error al guardar punto: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------- callbacks

    private final GnssMeasurementsEvent.Callback measCallback = new GnssMeasurementsEvent.Callback() {
        @Override
        public void onGnssMeasurementsReceived(GnssMeasurementsEvent event) {
            if (!recording) return;
            GnssClock c = event.getClock();
            RawData.Clock clk = new RawData.Clock();
            clk.timeNanos = c.getTimeNanos();
            clk.hasFullBiasNanos = c.hasFullBiasNanos();
            if (clk.hasFullBiasNanos) clk.fullBiasNanos = c.getFullBiasNanos();
            clk.hasBiasNanos = c.hasBiasNanos();
            if (clk.hasBiasNanos) clk.biasNanos = c.getBiasNanos();
            clk.hwClockDiscontinuityCount = c.getHardwareClockDiscontinuityCount();
            if (lastDiscontinuity != Integer.MIN_VALUE && clk.hwClockDiscontinuityCount != lastDiscontinuity) {
                trackingBreaks++; // el chip ha cortado el seguimiento: la fase se reinicia
            }
            lastDiscontinuity = clk.hwClockDiscontinuityCount;

            List<RawData.Measurement> list = new ArrayList<>();
            for (GnssMeasurement m : event.getMeasurements()) {
                RawData.Measurement r = new RawData.Measurement();
                r.constellation = m.getConstellationType();
                r.svid = m.getSvid();
                r.state = m.getState();
                r.receivedSvTimeNanos = m.getReceivedSvTimeNanos();
                r.receivedSvTimeUncertaintyNanos = m.getReceivedSvTimeUncertaintyNanos();
                r.timeOffsetNanos = m.getTimeOffsetNanos();
                r.cn0DbHz = m.getCn0DbHz();
                r.pseudorangeRateMps = m.getPseudorangeRateMetersPerSecond();
                r.adrState = m.getAccumulatedDeltaRangeState();
                r.adrMeters = m.getAccumulatedDeltaRangeMeters();
                if (m.hasCarrierFrequencyHz()) r.carrierFrequencyHz = m.getCarrierFrequencyHz();
                if (m.hasCodeType()) r.codeType = m.getCodeType();
                list.add(r);

                if (r.constellation == RawData.CONST_GLONASS && r.svid >= 1 && r.svid <= 24) {
                    Integer k = ObsBuilder.glonassChannel(r.carrierFrequencyHz);
                    if (k != null) writer.noteGlonassChannel(r.svid, k);
                }
            }

            Epoch ep = ObsBuilder.build(clk, list);
            if (ep == null || ep.sats.isEmpty()) return;
            try {
                writer.writeEpoch(ep);
            } catch (IOException e) {
                listener.onMessage("Error de escritura: " + e.getMessage());
                return;
            }
            points.onEpoch(ep);
            listener.onStats(stats(ep, list.size()));
        }

        @Override
        public void onStatusChanged(int status) {
            switch (status) {
                case GnssMeasurementsEvent.Callback.STATUS_NOT_SUPPORTED:
                    listener.onMessage("Este móvil no ofrece medidas GNSS brutas.");
                    break;
                case GnssMeasurementsEvent.Callback.STATUS_LOCATION_DISABLED:
                    listener.onMessage("La ubicación está desactivada. Actívala en Ajustes.");
                    break;
                case GnssMeasurementsEvent.Callback.STATUS_NOT_ALLOWED:
                    listener.onMessage("Permiso de ubicación precisa denegado.");
                    break;
                default:
                    break;
            }
        }
    };

    private Stats stats(Epoch ep, int raw) {
        Stats s = new Stats();
        s.rawMeasurements = raw;
        s.satsTotal = ep.sats.size();
        double cn0 = 0;
        int ncn0 = 0;
        boolean anyPhase = false;
        for (Epoch.SatObs so : ep.sats.values()) {
            boolean dual = false;
            for (java.util.Map.Entry<String, Epoch.Signal> e : so.signals.entrySet()) {
                Epoch.Signal sg = e.getValue();
                if (!Double.isNaN(sg.pseudorange)) s.withCode++;
                if (!Double.isNaN(sg.phase)) { s.withPhase++; anyPhase = true; }
                if (!Double.isNaN(sg.snr)) { cn0 += sg.snr; ncn0++; }
                if (e.getKey().startsWith("5")) dual = true;
            }
            if (dual) s.dualFreq++;
        }
        if (anyPhase) epochsWithPhase++;
        s.meanCn0 = ncn0 > 0 ? cn0 / ncn0 : 0;
        s.epochsWritten = writer.getEpochCount();
        s.epochsWithPhase = epochsWithPhase;
        s.gpst = ep.gpstString();
        s.pointName = points.currentName();
        s.pointSeconds = points.currentDurationS();
        s.pointEpochs = points.currentEpochs();
        s.trackingBreaks = trackingBreaks;
        return s;
    }

    private final LocationListener locListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location l) {
            if (l.hasAltitude()) {
                sumLat += l.getLatitude(); sumLon += l.getLongitude(); sumH += l.getAltitude(); nLoc++;
            }
            if (points != null && l.hasAltitude()) {
                double accH = l.hasAccuracy() ? l.getAccuracy() : Double.NaN;
                double accV = l.hasVerticalAccuracy() ? l.getVerticalAccuracyMeters() : Double.NaN;
                points.onLocation(l.getLatitude(), l.getLongitude(), l.getAltitude(), accH, accV);
            }
            listener.onLocation(l);
        }
        // En Android 10 estos métodos aún son abstractos: hay que implementarlos.
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {
            listener.onMessage("GPS desactivado.");
        }
    };

    private static String sanitize(String s) {
        return s.trim().replaceAll("[^A-Za-z0-9_-]", "_");
    }
}
