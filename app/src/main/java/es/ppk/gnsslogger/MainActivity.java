package es.ppk.gnsslogger;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import es.ppk.gnsslogger.core.DgpsProcessor;
import es.ppk.gnsslogger.core.IgnDownloader;
import es.ppk.gnsslogger.core.IgnStations;
import es.ppk.gnsslogger.core.ObsBuilder;
import es.ppk.gnsslogger.core.PointsImporter;
import es.ppk.gnsslogger.core.RinexTools;
import es.ppk.gnsslogger.core.StakeMath;
import es.ppk.gnsslogger.core.TargetPoint;

public class MainActivity extends Activity implements GnssRecorder.Listener, SensorEventListener {

    private static final int REQ_LOCATION = 1;
    private static final int REQ_TREE = 2;
    private static final int REQ_IMPORT = 3;
    /** Épocas sin ninguna fase tras las que se avisa. */
    private static final int NO_PHASE_WARN_EPOCHS = 30;

    private GnssRecorder recorder;
    private ProjectStore store;

    // Grabación
    private EditText session, pointName, targetSeconds, antennaHeight;
    private Button btnRecord, btnPoint;
    private TextView status, warning, pointStatus, log;
    private boolean pointOpen, stopping, targetReached;
    private ToneGenerator tone;

    // Proyecto
    private TextView projectLabel, destLabel;

    // Replanteo
    private View panelRec, panelStake;
    private Button tabRec, tabStake, btnTarget;
    private TextView layerLabel, stakeInfo;
    private EditText tolerance;
    private StakeoutView stakeView;
    private final List<TargetPoint> targets = new ArrayList<>();
    private final Set<String> staked = new HashSet<>();
    private int targetIdx = -1;
    private Location lastLoc;
    private LocationManager lm;
    private SensorManager sm;
    private Sensor rotation;
    private double headingSin, headingCos, declination;
    private boolean hasHeading;
    private long lastHeadingDraw;
    private byte[] pendingImport;
    private String pendingImportName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        session = findViewById(R.id.session);
        pointName = findViewById(R.id.pointName);
        targetSeconds = findViewById(R.id.targetSeconds);
        antennaHeight = findViewById(R.id.antennaHeight);
        btnRecord = findViewById(R.id.btnRecord);
        btnPoint = findViewById(R.id.btnPoint);
        status = findViewById(R.id.status);
        warning = findViewById(R.id.warning);
        pointStatus = findViewById(R.id.pointStatus);
        log = findViewById(R.id.log);
        projectLabel = findViewById(R.id.projectLabel);
        destLabel = findViewById(R.id.destLabel);
        panelRec = findViewById(R.id.panelRec);
        panelStake = findViewById(R.id.panelStake);
        tabRec = findViewById(R.id.tabRec);
        tabStake = findViewById(R.id.tabStake);
        btnTarget = findViewById(R.id.btnTarget);
        layerLabel = findViewById(R.id.layerLabel);
        stakeInfo = findViewById(R.id.stakeInfo);
        tolerance = findViewById(R.id.tolerance);
        stakeView = findViewById(R.id.stakeView);

        store = new ProjectStore(this);
        recorder = new GnssRecorder(this, this);
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        rotation = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);

        btnRecord.setOnClickListener(v -> toggleRecording());
        btnPoint.setOnClickListener(v -> togglePoint());
        findViewById(R.id.btnProject).setOnClickListener(v -> chooseProject());
        findViewById(R.id.btnFolder).setOnClickListener(v -> chooseFolder());
        tabRec.setOnClickListener(v -> showTab(false));
        tabStake.setOnClickListener(v -> showTab(true));
        findViewById(R.id.btnImport).setOnClickListener(v -> pickLayer());
        btnTarget.setOnClickListener(v -> chooseTarget());
        findViewById(R.id.btnPrev).setOnClickListener(v -> stepTarget(-1));
        findViewById(R.id.btnNext).setOnClickListener(v -> stepTarget(+1));
        findViewById(R.id.btnMark).setOnClickListener(v -> markStaked());
        findViewById(R.id.btnOccupy).setOnClickListener(v -> occupyHere());
        findViewById(R.id.btnIgn).setOnClickListener(v -> chooseSessionForBase());
        findViewById(R.id.btnDgps).setOnClickListener(v -> chooseSessionForDgps());

        UpdateChecker updater = new UpdateChecker(this, this::appendLog);
        findViewById(R.id.btnUpdate).setOnClickListener(v -> updater.check(true));
        try {
            ((TextView) findViewById(R.id.versionLabel)).setText("Versión " + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName);
        } catch (PackageManager.NameNotFoundException ignored) { }
        updater.checkDaily();

        showTab(false);
        loadProject();
        if (!hasLocationPermission()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startLocation();
        if (rotation != null) sm.registerListener(this, rotation, SensorManager.SENSOR_DELAY_UI);
    }

    @Override
    protected void onPause() {
        super.onPause();
        lm.removeUpdates(stakeLocListener);
        if (rotation != null) sm.unregisterListener(this);
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressWarnings("MissingPermission")
    private void startLocation() {
        if (!hasLocationPermission()) return;
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, stakeLocListener, Looper.getMainLooper());
        } catch (RuntimeException e) {
            appendLog("No se pudo activar el GPS: " + e.getMessage());
        }
    }

    private void showTab(boolean stake) {
        panelRec.setVisibility(stake ? View.GONE : View.VISIBLE);
        panelStake.setVisibility(stake ? View.VISIBLE : View.GONE);
        tabRec.setEnabled(stake);
        tabStake.setEnabled(!stake);
    }

    // ============================================================ proyectos

    private void loadProject() {
        String p = store.current();
        projectLabel.setText("Proyecto: " + p);
        destLabel.setText("Destino: " + store.destinationLabel() + "/" + p);
        targets.clear();
        targetIdx = -1;
        staked.clear();
        File layer = store.stakeLayer(p);
        if (layer != null) {
            try (InputStream in = new FileInputStream(layer)) {
                targets.addAll(PointsImporter.read(in, layer.getName(), false, store.utmZone(p)));
            } catch (IOException e) {
                appendLog("No se pudo leer la capa del proyecto: " + e.getMessage());
            }
        }
        readStakedNames(p);
        layerLabel.setText(targets.isEmpty() ? "Sin capa de replanteo en este proyecto."
                : targets.size() + " puntos en la capa · " + staked.size() + " replanteados");
        if (!targets.isEmpty()) selectTarget(firstPending());
        else { btnTarget.setText("Elegir punto ▾"); stakeView.clear(); stakeInfo.setText(""); }
    }

    private void chooseProject() {
        if (recorder.isRecording()) { toast("Detén la grabación para cambiar de proyecto."); return; }
        List<String> projects = store.list();
        String cur = store.current();
        String[] items = new String[projects.size() + 1];
        for (int i = 0; i < projects.size(); i++) {
            items[i] = (projects.get(i).equals(cur) ? "● " : "   ") + projects.get(i);
        }
        items[projects.size()] = "＋ Nuevo proyecto…";
        new AlertDialog.Builder(this)
                .setTitle("Proyectos")
                .setItems(items, (d, which) -> {
                    if (which == projects.size()) newProjectDialog();
                    else { store.setCurrent(projects.get(which)); loadProject(); }
                })
                .show();
    }

    private void newProjectDialog() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        et.setHint("Nombre (p.ej. FINCA_LOS_ROBLES)");
        new AlertDialog.Builder(this)
                .setTitle("Nuevo proyecto")
                .setView(et)
                .setPositiveButton("Crear", (d, w) -> {
                    String n = store.create(et.getText().toString());
                    store.setCurrent(n);
                    loadProject();
                    syncAsync();
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void chooseFolder() {
        String[] items = {"Elegir carpeta del dispositivo…", "Usar Descargas/GnssPpk"};
        new AlertDialog.Builder(this)
                .setTitle("Dónde guardar los proyectos")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        startActivityForResult(i, REQ_TREE);
                    } else {
                        store.clearTree();
                        loadProject();
                        syncAsync();
                    }
                })
                .show();
    }

    /** Copia en segundo plano los ficheros nuevos/modificados del proyecto actual al destino. */
    private void syncAsync() {
        final String p = store.current();
        new Thread(() -> {
            try {
                List<String> copied = store.sync(p);
                if (!copied.isEmpty()) {
                    runOnUiThread(() -> appendLog("Guardado en " + store.destinationLabel() + "/" + p
                            + ": " + String.join(", ", copied)));
                }
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> appendLog("Error al guardar en el destino: " + e.getMessage()
                        + " (los ficheros siguen en la memoria de la app)"));
            }
        }, "sync").start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_TREE) {
            try {
                store.setTree(uri);
                loadProject();
                syncAsync();
            } catch (RuntimeException e) {
                toast("No se pudo usar esa carpeta: " + e.getMessage());
            }
        } else if (requestCode == REQ_IMPORT) {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("no se pudo abrir");
                pendingImport = readAll(in);
                pendingImportName = displayName(uri);
                importLayer(store.utmZone(store.current()));
            } catch (IOException e) {
                toast("Error al leer el fichero: " + e.getMessage());
            }
        }
    }

    // ============================================================ replanteo

    private void pickLayer() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_IMPORT);
    }

    private void importLayer(int zone) {
        try {
            List<TargetPoint> pts = PointsImporter.read(new ByteArrayInputStream(pendingImport),
                    pendingImportName, false, zone);
            if (pts.isEmpty()) {
                // Quizá sea un KML solo con líneas/polígonos: ofrecer sus vértices
                List<TargetPoint> v = PointsImporter.read(new ByteArrayInputStream(pendingImport),
                        pendingImportName, true, zone);
                if (v.isEmpty()) { toast("No se han encontrado puntos en el fichero."); return; }
                new AlertDialog.Builder(this)
                        .setMessage("El fichero no tiene puntos, pero sí " + v.size()
                                + " vértices de líneas/polígonos. ¿Usarlos como puntos de replanteo?")
                        .setPositiveButton("Sí", (d, w) -> acceptLayer(v, zone))
                        .setNegativeButton("No", null).show();
                return;
            }
            acceptLayer(pts, zone);
        } catch (PointsImporter.NeedsUtmZoneException e) {
            askUtmZone();
        } catch (IOException e) {
            toast(e.getMessage());
        }
    }

    private void askUtmZone() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setText("30");
        new AlertDialog.Builder(this)
                .setTitle("Coordenadas UTM (ETRS89)")
                .setMessage("Indica el huso: 29 (Galicia y oeste), 30 (centro), 31 (Cataluña, Baleares y este), 28 (Canarias).")
                .setView(et)
                .setPositiveButton("Aceptar", (d, w) -> {
                    int z;
                    try { z = Integer.parseInt(et.getText().toString().trim()); } catch (NumberFormatException ex) { z = 0; }
                    if (z < 1 || z > 60) { toast("Huso no válido"); return; }
                    importLayer(z);
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void acceptLayer(List<TargetPoint> pts, int zone) {
        String p = store.current();
        try {
            store.saveStakeLayer(p, pendingImport, pendingImportName);
            if (zone > 0) store.setUtmZone(p, zone);
        } catch (IOException e) {
            appendLog("No se pudo guardar la capa en el proyecto: " + e.getMessage());
        }
        targets.clear();
        targets.addAll(pts);
        layerLabel.setText(pendingImportName + " · " + pts.size() + " puntos · " + staked.size() + " replanteados");
        appendLog("Capa cargada: " + pts.size() + " puntos de " + pendingImportName);
        pendingImport = null;
        selectTarget(lastLoc != null ? nearestIndex() : firstPending());
        syncAsync();
    }

    private void chooseTarget() {
        if (targets.isEmpty()) { toast("Carga primero una capa de puntos."); return; }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) order.add(i);
        if (lastLoc != null) {
            order.sort((a, b) -> Double.compare(distTo(targets.get(a)), distTo(targets.get(b))));
        }
        String[] items = new String[order.size()];
        for (int k = 0; k < order.size(); k++) {
            TargetPoint t = targets.get(order.get(k));
            String d = lastLoc != null ? " · " + StakeoutView.fmtDist(distTo(t)) : "";
            items[k] = (staked.contains(t.name) ? "✓ " : "   ") + t.name + d;
        }
        new AlertDialog.Builder(this)
                .setTitle(lastLoc != null ? "Puntos (más cercanos primero)" : "Puntos")
                .setItems(items, (dlg, which) -> selectTarget(order.get(which)))
                .show();
    }

    private void stepTarget(int delta) {
        if (targets.isEmpty()) return;
        int n = targets.size();
        selectTarget(((targetIdx < 0 ? 0 : targetIdx + delta) % n + n) % n);
    }

    private void selectTarget(int idx) {
        if (idx < 0 || idx >= targets.size()) return;
        targetIdx = idx;
        TargetPoint t = targets.get(idx);
        btnTarget.setText((staked.contains(t.name) ? "✓ " : "") + t.name + " ▾");
        updateStake();
    }

    private int firstPending() {
        for (int i = 0; i < targets.size(); i++) if (!staked.contains(targets.get(i).name)) return i;
        return targets.isEmpty() ? -1 : 0;
    }

    private int nearestIndex() {
        int best = -1;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < targets.size(); i++) {
            if (staked.contains(targets.get(i).name)) continue;
            double d = distTo(targets.get(i));
            if (d < bd) { bd = d; best = i; }
        }
        return best >= 0 ? best : firstPending();
    }

    private double distTo(TargetPoint t) {
        return StakeMath.offset(lastLoc.getLatitude(), lastLoc.getLongitude(), t.lat, t.lon).distance;
    }

    private double tol() {
        try {
            double v = Double.parseDouble(tolerance.getText().toString().replace(',', '.'));
            return v > 0 ? v : 1;
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private double heading() {
        if (!hasHeading) return Double.NaN;
        double h = Math.toDegrees(Math.atan2(headingSin, headingCos)) + declination;
        return (h % 360 + 360) % 360;
    }

    private void updateStake() {
        if (targetIdx < 0 || targetIdx >= targets.size()) { stakeView.clear(); return; }
        TargetPoint t = targets.get(targetIdx);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "%s  (%d/%d)%s%n", t.name, targetIdx + 1, targets.size(),
                staked.contains(t.name) ? "  ✓ replanteado" : ""));
        if (lastLoc == null) {
            sb.append("Esperando posición GPS…");
            stakeView.clear();
            stakeInfo.setText(sb.toString());
            return;
        }
        StakeMath.Offset o = StakeMath.offset(lastLoc.getLatitude(), lastLoc.getLongitude(), t.lat, t.lon);
        double hd = heading();
        stakeView.update(o.distance, o.bearingDeg, o.dNorth, o.dEast, hd, lastLoc.getAccuracy(), tol());
        sb.append(String.format(Locale.ROOT, "Ve %s %s y %s %s%n",
                fmt(Math.abs(o.dNorth)), o.dNorth >= 0 ? "al NORTE" : "al SUR",
                fmt(Math.abs(o.dEast)), o.dEast >= 0 ? "al ESTE" : "al OESTE"));
        sb.append(String.format(Locale.ROOT, "Distancia %s · rumbo %.0f° (%s)%n",
                StakeoutView.fmtDist(o.distance), o.bearingDeg, StakeMath.compassName(o.bearingDeg)));
        if (!Double.isNaN(hd)) {
            double rel = StakeMath.relativeAngle(o.bearingDeg, hd);
            sb.append(String.format(Locale.ROOT, "Gira %.0f° a la %s%n", Math.abs(rel), rel >= 0 ? "derecha" : "izquierda"));
        } else {
            sb.append("Sin brújula: usa el rumbo respecto al norte\n");
        }
        sb.append(String.format(Locale.ROOT, "Precisión GPS del móvil: ±%.1f m", lastLoc.getAccuracy()));
        stakeInfo.setText(sb.toString());
    }

    private static String fmt(double m) {
        return String.format(Locale.ROOT, m >= 10 ? "%.1f m" : "%.2f m", m);
    }

    private void markStaked() {
        if (targetIdx < 0) { toast("Elige un punto."); return; }
        if (lastLoc == null) { toast("Aún no hay posición GPS."); return; }
        TargetPoint t = targets.get(targetIdx);
        StakeMath.Offset o = StakeMath.offset(lastLoc.getLatitude(), lastLoc.getLongitude(), t.lat, t.lon);
        File f = new File(store.currentDir(), ProjectStore.STAKE_RESULTS);
        boolean isNew = !f.exists();
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        df.setTimeZone(TimeZone.getTimeZone("UTC"));
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8)) {
            if (isNew) w.write("punto,fecha_utc,lat_obj,lon_obj,lat_movil,lon_movil,precision_movil_m,dN_m,dE_m,dist_m\n");
            w.write(String.format(Locale.ROOT, "%s,%s,%.9f,%.9f,%.9f,%.9f,%.1f,%.3f,%.3f,%.3f%n",
                    t.name.replace(',', '_'), df.format(new Date()), t.lat, t.lon,
                    lastLoc.getLatitude(), lastLoc.getLongitude(), lastLoc.getAccuracy(),
                    o.dNorth, o.dEast, o.distance));
        } catch (IOException e) {
            toast("No se pudo guardar: " + e.getMessage());
            return;
        }
        staked.add(t.name);
        appendLog(String.format(Locale.ROOT, "Replanteado %s (a %.2f m, ±%.1f m)", t.name, o.distance, lastLoc.getAccuracy()));
        layerLabel.setText(targets.size() + " puntos en la capa · " + staked.size() + " replanteados");
        beep();
        syncAsync();
        int next = nearestIndex();
        selectTarget(next >= 0 ? next : targetIdx);
    }

    private void readStakedNames(String project) {
        File f = new File(store.dir(project), ProjectStore.STAKE_RESULTS);
        if (!f.exists()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = r.readLine(); // cabecera
            while ((line = r.readLine()) != null) {
                int c = line.indexOf(',');
                if (c > 0) staked.add(line.substring(0, c));
            }
        } catch (IOException ignored) { }
    }

    /** Abre un estacionamiento con el nombre del punto de replanteo (para comprobarlo por PPK). */
    private void occupyHere() {
        if (targetIdx < 0) { toast("Elige un punto."); return; }
        if (!recorder.isRecording()) {
            toast("Primero inicia la grabación (pestaña GRABACIÓN) y espera 1-2 minutos.");
            return;
        }
        if (pointOpen) togglePoint(); // cierra el anterior
        pointName.setText(targets.get(targetIdx).name);
        togglePoint();
    }

    private final LocationListener stakeLocListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location l) {
            lastLoc = l;
            GeomagneticField g = new GeomagneticField((float) l.getLatitude(), (float) l.getLongitude(),
                    (float) l.getAltitude(), System.currentTimeMillis());
            declination = g.getDeclination();
            updateStake();
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    // Brújula (vector de rotación → acimut magnético; se suma la declinación)
    private final float[] rotM = new float[9];
    private final float[] orient = new float[3];

    @Override
    public void onSensorChanged(SensorEvent e) {
        SensorManager.getRotationMatrixFromVector(rotM, e.values);
        SensorManager.getOrientation(rotM, orient);
        double az = orient[0];
        if (!hasHeading) {
            headingSin = Math.sin(az); headingCos = Math.cos(az); hasHeading = true;
        } else { // filtro paso bajo sobre el círculo
            headingSin = 0.85 * headingSin + 0.15 * Math.sin(az);
            headingCos = 0.85 * headingCos + 0.15 * Math.cos(az);
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastHeadingDraw > 150 && panelStake.getVisibility() == View.VISIBLE) {
            lastHeadingDraw = now;
            updateStake();
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
            appendLog("Brújula poco fiable: mueve el móvil en forma de 8 para calibrarla.");
        }
    }

    // ============================================================ base IGN

    private boolean downloading;

    /** Paso 1: elegir la sesión (RINEX del móvil) para la que se quiere la base. */
    private void chooseSessionForBase() {
        if (downloading) { toast("Ya hay una descarga en curso."); return; }
        File[] fs = store.currentDir().listFiles((d, n) -> n.matches(".*\\.\\d\\do$") && !n.startsWith("BASE_"));
        if (fs == null || fs.length == 0) { toast("No hay sesiones grabadas en este proyecto."); return; }
        java.util.Arrays.sort(fs, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        if (fs.length == 1) { chooseStation(fs[0]); return; }
        String[] names = new String[fs.length];
        for (int i = 0; i < fs.length; i++) names[i] = fs[i].getName();
        new AlertDialog.Builder(this)
                .setTitle("¿Para qué sesión?")
                .setItems(names, (d, w) -> chooseStation(fs[w]))
                .show();
    }

    /** Paso 2: elegir estación entre las más cercanas a la posición de la sesión. */
    private void chooseStation(File session) {
        RinexTools.ObsInfo oi;
        try {
            oi = RinexTools.readObsInfo(session);
        } catch (IOException | RuntimeException e) {
            toast("No se pudo leer la sesión: " + e.getMessage());
            return;
        }
        if (oi.x == 0 && oi.y == 0 && oi.z == 0) {
            toast("La sesión no tiene posición aproximada (¿se grabó sin cobertura GPS?).");
            return;
        }
        double[] llh = RinexTools.ecefToLlh(oi.x, oi.y, oi.z);
        List<IgnStations.Station> near = IgnStations.nearest(llh[0], llh[1], llh[2], 6);
        String[] items = new String[near.size()];
        for (int i = 0; i < near.size(); i++) {
            items[i] = String.format(Locale.ROOT, "%s · %.1f km%s", near.get(i).code, near.get(i).distanceKm,
                    i == 0 ? "  (la más cercana)" : "");
        }
        List<java.time.LocalDateTime> hours = IgnDownloader.hoursUtc(oi.first, oi.last, ObsBuilder.leapSeconds);
        java.time.LocalDateTime lastHourEnd = hours.get(hours.size() - 1).plusHours(1);
        boolean tooSoon = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).isBefore(lastHourEnd.plusMinutes(20));
        new AlertDialog.Builder(this)
                .setTitle("Estación ERGNSS del IGN")
                .setItems(items, (d, w) -> {
                    if (tooSoon) {
                        new AlertDialog.Builder(this)
                                .setMessage("El IGN publica cada hora unos minutos después de que termine. "
                                        + "Puede que la última hora de la sesión aún no esté disponible. ¿Intentarlo igualmente?")
                                .setPositiveButton("Sí", (d2, w2) -> startIgnDownload(session, near.get(w).code, hours))
                                .setNegativeButton("Más tarde", null).show();
                    } else {
                        startIgnDownload(session, near.get(w).code, hours);
                    }
                })
                .show();
    }

    /** Paso 3: descarga, descompresión y unión en segundo plano. */
    private void startIgnDownload(File session, String code, List<java.time.LocalDateTime> hours) {
        downloading = true;
        String stem = session.getName().replaceAll("\\.\\d\\do$", "");
        String baseName = "BASE_" + code + "_" + stem;
        File dir = store.currentDir();
        appendLog("Descargando datos de " + code + " (" + hours.size() + " h)…");
        new Thread(() -> {
            try {
                IgnDownloader.Result r = IgnDownloader.download(code, hours, dir, baseName,
                        msg -> runOnUiThread(() -> appendLog(msg)));
                runOnUiThread(() -> {
                    appendLog("Base lista: " + r.obs.getName() + " (" + r.interval + ")"
                            + (r.nav != null ? " + " + r.nav.getName() : " — sin fichero de navegación"));
                    if (!r.missingHours.isEmpty()) {
                        appendLog("Atención: faltan horas " + r.missingHours + ". Repite la descarga más tarde.");
                        new AlertDialog.Builder(this).setTitle("Base incompleta")
                                .setMessage("Faltan datos de: " + String.join(", ", r.missingHours) + ".\n\n"
                                        + "El IGN publica cada hora unos minutos después de que termine (en hora UTC; "
                                        + "en invierno, la hora de Madrid menos 1). Vuelve a descargar más tarde: "
                                        + "sin esas horas, parte de la sesión no se podrá corregir.")
                                .setPositiveButton("Entendido", null).show();
                    }
                    toast("Base " + code + " descargada");
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    appendLog("Error en la descarga de " + code + ": " + e.getMessage());
                    toast("No se pudo descargar " + code + ". Prueba con la siguiente estación.");
                });
            } finally {
                runOnUiThread(() -> { downloading = false; syncAsync(); });
            }
        }, "ign").start();
    }

    // ============================================================ cálculo DGPS

    private boolean computing;

    private File[] sessions() {
        File[] fs = store.currentDir().listFiles((d, n) -> n.matches(".*\\.\\d\\do$") && !n.startsWith("BASE_"));
        if (fs != null) java.util.Arrays.sort(fs, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        return fs;
    }

    private void chooseSessionForDgps() {
        if (computing) { toast("Ya hay un cálculo en curso."); return; }
        File[] fs = sessions();
        if (fs == null || fs.length == 0) { toast("No hay sesiones grabadas en este proyecto."); return; }
        if (fs.length == 1) { startCompute(fs[0]); return; }
        String[] names = new String[fs.length];
        for (int i = 0; i < fs.length; i++) names[i] = fs[i].getName();
        new AlertDialog.Builder(this).setTitle("¿Qué sesión calculo?")
                .setItems(names, (d, w) -> startCompute(fs[w])).show();
    }

    /**
     * Elige el método: con fase portadora o doble frecuencia se corrige con la base (DGPS);
     * sin ellas la corrección no mejora al GPS del móvil y se usa directamente su posición.
     */
    private void startCompute(File session) {
        computing = true;
        new Thread(() -> {
            boolean capable;
            try { capable = DgpsProcessor.hasCarrierOrDualFreq(session); }
            catch (IOException e) { capable = false; }
            final boolean dgps = capable;
            runOnUiThread(() -> {
                computing = false;
                if (dgps) startDgps(session); else startDirect(session);
            });
        }, "capacidad").start();
    }

    private void startDirect(File session) {
        String stem = session.getName().replaceAll("\\.\\d\\do$", "");
        File dir = store.currentDir();
        File points = new File(dir, stem + "_puntos.csv");
        if (!points.exists()) { toast("No encuentro " + points.getName()); return; }
        appendLog("Sin fase ni doble frecuencia: coordenadas directas del GPS del móvil.");
        try {
            DgpsProcessor.Result r = DgpsProcessor.fromPhoneFixes(points);
            File csv = new File(dir, stem + "_coordenadas.csv");
            File kml = new File(dir, stem + "_puntos.kml");
            DgpsProcessor.writeCsv(r, csv);
            DgpsProcessor.writeKml(r, kml);
            showDgps(r, csv, kml);
            syncAsync();
        } catch (IOException | RuntimeException e) {
            appendLog("Error en el cálculo: " + e.getMessage());
        }
    }

    private void startDgps(File session) {
        String stem = session.getName().replaceAll("\\.\\d\\do$", "");
        File dir = store.currentDir();
        File points = new File(dir, stem + "_puntos.csv");
        File[] bases = dir.listFiles((d, n) -> n.startsWith("BASE_") && n.contains("_" + stem + ".") && n.matches(".*\\.\\d\\do$"));
        if (bases == null || bases.length == 0) {
            new AlertDialog.Builder(this)
                    .setMessage("Esta sesión no tiene todavía datos de la estación base. ¿Los descargo ahora?")
                    .setPositiveButton("Descargar", (d, w) -> chooseStation(session))
                    .setNegativeButton("Cancelar", null).show();
            return;
        }
        if (!points.exists()) { toast("No encuentro " + points.getName()); return; }
        java.util.Arrays.sort(bases, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        File base = bases[0];
        File nav = new File(dir, base.getName().replaceAll("o$", "p"));
        if (!nav.exists()) { toast("Falta el fichero de navegación " + nav.getName()); return; }
        computing = true;
        appendLog("Calculando DGPS de " + session.getName() + " con " + base.getName() + "…");
        new Thread(() -> {
            try {
                DgpsProcessor.Result r = DgpsProcessor.process(session, base, nav, points,
                        m -> runOnUiThread(() -> appendLog(m)));
                File csv = new File(dir, stem + "_coordenadas.csv");
                File kml = new File(dir, stem + "_puntos.kml");
                DgpsProcessor.writeCsv(r, csv);
                DgpsProcessor.writeKml(r, kml);
                runOnUiThread(() -> showDgps(r, csv, kml));
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> appendLog("Error en el cálculo: " + e.getMessage()));
            } finally {
                runOnUiThread(() -> { computing = false; syncAsync(); });
            }
        }, "dgps").start();
    }

    private void showDgps(DgpsProcessor.Result r, File csv, File kml) {
        boolean movil = "MOVIL".equals(r.method);
        StringBuilder sb = new StringBuilder();
        if (movil) sb.append("Este móvil no registra fase ni doble frecuencia: la corrección con la base no "
                + "mejora su posición, así que se usa la del propio GPS (mediana del estacionamiento).\n\n");
        else sb.append(String.format(Locale.ROOT, "Épocas con solución: %d de %d · base a %.1f km%n%n",
                r.solvedEpochs, r.roverEpochs, r.baseDistanceKm));
        if (r.points.isEmpty()) sb.append(movil ? "Ningún estacionamiento tiene posición del móvil."
                : "Ningún estacionamiento con datos suficientes.");
        for (DgpsProcessor.PointResult p : r.points) {
            sb.append(String.format(Locale.ROOT, "%s%n  UTM %dN  X %.2f  Y %.2f%n", p.name, p.zone, p.utmX, p.utmY));
            sb.append(Double.isNaN(p.hMark) ? "  h elip (marca) no disponible\n"
                    : String.format(Locale.ROOT, "  h elip (marca) %.2f m%n", p.hMark));
            if (movil) {
                sb.append(Double.isNaN(p.precH) ? "  precisión: no disponible (sesión antigua)\n"
                        : String.format(Locale.ROOT, "  precisión Android ±%.1f m (H)%s%n", p.precH,
                            Double.isNaN(p.precV) ? "" : String.format(Locale.ROOT, "  ±%.1f m (V)", p.precV)));
                sb.append(String.format(Locale.ROOT, "  %d posiciones%n%n", p.epochs));
            } else {
                sb.append(String.format(Locale.ROOT, "  precisión estimada ±%.1f m (H)  ±%.1f m (V)%n  %d épocas · %.1f satélites%n%n",
                        p.precH, p.precV, p.epochs, p.meanSats));
            }
        }
        sb.append("Guardado en ").append(csv.getName()).append(" y ").append(kml.getName());
        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextIsSelectable(true);
        tv.setPadding(48, 24, 48, 0);
        new AlertDialog.Builder(this).setTitle(movil ? "Coordenadas (GPS del móvil)" : "Coordenadas DGPS").setView(tv)
                .setPositiveButton("Aceptar", null).show();
        appendLog("Coordenadas: " + csv.getName() + ", " + kml.getName());
    }

    // ============================================================ grabación

    private void toggleRecording() {
        if (stopping) return;
        if (recorder.isRecording()) {
            if (pointOpen) togglePoint();
            stopping = true;
            btnRecord.setEnabled(false);
            btnRecord.setText("Guardando…");
            btnPoint.setEnabled(false);
            recorder.stop();
            return;
        }
        if (!hasLocationPermission()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION);
            return;
        }
        try {
            recorder.start(store.currentDir(), session.getText().toString());
        } catch (IOException | RuntimeException e) {
            toast("No se pudo iniciar: " + e.getMessage());
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        btnRecord.setText("Detener grabación");
        btnPoint.setEnabled(true);
        session.setEnabled(false);
        warning.setVisibility(View.GONE);
        status.setText("Esperando medidas GNSS…\n(la primera solución de tiempo puede tardar 30-60 s)");
    }

    private void togglePoint() {
        if (!recorder.isRecording()) return;
        if (!pointOpen) {
            String name = pointName.getText().toString().trim();
            if (name.isEmpty()) name = "P" + System.currentTimeMillis() / 1000;
            recorder.openPoint(name, antennaH());
            pointOpen = true;
            targetReached = false;
            btnPoint.setText("Terminar estacionamiento");
            pointName.setEnabled(false);
            pointStatus.setText("Estacionando en " + name + "… ¡no muevas el móvil!");
        } else {
            recorder.closePoint();
            pointOpen = false;
            btnPoint.setText("Iniciar estacionamiento");
            pointName.setEnabled(true);
            pointName.setText(nextName(pointName.getText().toString()));
            pointStatus.setText("");
        }
    }

    /** P1 -> P2, BASE09 -> BASE10, etc. */
    static String nextName(String s) {
        Matcher m = Pattern.compile("^(.*?)(\\d+)$").matcher(s.trim());
        if (!m.matches()) return s.trim() + "2";
        String num = m.group(2);
        String next = String.valueOf(Long.parseLong(num) + 1);
        while (next.length() < num.length()) next = "0" + next;
        return m.group(1) + next;
    }

    @Override
    public void onStats(GnssRecorder.Stats s) {
        runOnUiThread(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.ROOT, "GPST  %s%n", s.gpst));
            sb.append(String.format(Locale.ROOT, "Medidas Android : %d%n", s.rawMeasurements));
            sb.append(String.format(Locale.ROOT, "Satélites       : %d%n", s.satsTotal));
            sb.append(String.format(Locale.ROOT, "Con código      : %d señales%n", s.withCode));
            sb.append(String.format(Locale.ROOT, "Con FASE (ADR)  : %d señales%n", s.withPhase));
            sb.append(String.format(Locale.ROOT, "Doble frec. L5  : %d satélites%n", s.dualFreq));
            sb.append(String.format(Locale.ROOT, "C/N0 medio      : %.1f dB-Hz%n", s.meanCn0));
            sb.append(String.format(Locale.ROOT, "Épocas grabadas : %d (con fase %d)%n", s.epochsWritten, s.epochsWithPhase));
            sb.append(String.format(Locale.ROOT, "Cortes seguim.  : %d", s.trackingBreaks));
            if (lastLoc != null) {
                sb.append(String.format(Locale.ROOT, "%nMóvil: %.6f, %.6f ±%.0f m",
                        lastLoc.getLatitude(), lastLoc.getLongitude(), lastLoc.getAccuracy()));
            }
            status.setText(sb.toString());

            if (s.epochsWritten >= NO_PHASE_WARN_EPOCHS && s.epochsWithPhase == 0) {
                warning.setText("Sin fase de portadora: este móvil (o su configuración) no entrega ADR. "
                        + "Prueba a activar Opciones de desarrollador → «Forzar mediciones GNSS completas». "
                        + "Si sigue igual, solo será posible el postproceso por código (DGNSS, ~0,5-1,5 m).");
                warning.setVisibility(View.VISIBLE);
            } else if (s.withPhase > 0 && s.trackingBreaks > 2) {
                warning.setText("El receptor está cortando el seguimiento (duty cycling): la fase se reinicia "
                        + "y empeora el PPK. Activa Opciones de desarrollador → «Forzar mediciones GNSS completas» "
                        + "y desactiva el ahorro de batería.");
                warning.setVisibility(View.VISIBLE);
            } else if (s.withPhase > 0) {
                warning.setVisibility(View.GONE);
            }
            if (s.pointName != null) {
                int target = parseTarget();
                String extra = "";
                if (target > 0) {
                    if (s.pointSeconds >= target) {
                        extra = "  ✓ objetivo alcanzado";
                        if (!targetReached) { targetReached = true; beep(); }
                    } else {
                        extra = String.format(Locale.ROOT, "  (faltan %.0f s)", target - s.pointSeconds);
                    }
                }
                pointStatus.setText(String.format(Locale.ROOT, "Estacionando en %s: %.0f s, %d épocas%s",
                        s.pointName, s.pointSeconds, s.pointEpochs, extra));
            }
        });
    }

    @Override
    public void onLocation(Location l) {
        // La posición para el replanteo llega por stakeLocListener (hilo principal).
    }

    @Override
    public void onMessage(String msg) {
        runOnUiThread(() -> appendLog(msg));
    }

    @Override
    public void onStopped(List<File> files) {
        runOnUiThread(() -> {
            stopping = false;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            btnRecord.setEnabled(true);
            btnRecord.setText("Iniciar grabación");
            session.setEnabled(true);
            pointStatus.setText("");
            for (File f : files) appendLog("Sesión cerrada: " + f.getName());
            syncAsync();
        });
    }

    // ============================================================ utilidades

    /** Altura de antena (m) del campo de texto; 0 si está vacío o no es válido. */
    private double antennaH() {
        try {
            double v = Double.parseDouble(antennaHeight.getText().toString().trim().replace(',', '.'));
            return (v >= 0 && v < 10) ? v : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private int parseTarget() {
        try { return Integer.parseInt(targetSeconds.getText().toString().trim()); }
        catch (NumberFormatException e) { return 0; }
    }

    private void beep() {
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100);
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 600);
        } catch (RuntimeException ignored) { }
    }

    private void appendLog(String msg) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        log.setText(t + "  " + msg + "\n" + log.getText());
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (RuntimeException ignored) { }
        String s = uri.getLastPathSegment();
        return s == null ? "capa" : s;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 14];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startLocation();
            } else {
                toast("Hace falta el permiso de ubicación precisa.");
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (recorder.isRecording()) {
            toast("Detén la grabación antes de salir.");
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (recorder.isRecording()) recorder.stop();
        if (tone != null) tone.release();
        super.onDestroy();
    }
}
