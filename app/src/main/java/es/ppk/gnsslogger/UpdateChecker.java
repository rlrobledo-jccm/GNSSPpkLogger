package es.ppk.gnsslogger;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * Busca la última «Release» del repositorio de GitHub donde se compila la app
 * (tag vNN, con NN = número de compilación = versionCode) y, si es más nueva
 * que la instalada, ofrece descargarla e instalarla.
 */
public final class UpdateChecker {

    private static final String PREFS = "actualizaciones";
    private static final String K_LAST = "ultima_comprobacion";
    private static final long DAY_MS = 24L * 3600 * 1000;

    private final Activity act;
    private final Consumer<String> log;
    private final Handler main = new Handler(Looper.getMainLooper());

    public UpdateChecker(Activity act, Consumer<String> log) {
        this.act = act;
        this.log = log;
    }

    /** Comprobación automática: como mucho una vez al día y sin molestar si no hay nada. */
    public void checkDaily() {
        SharedPreferences p = act.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long last = p.getLong(K_LAST, 0);
        if (System.currentTimeMillis() - last < DAY_MS) return;
        p.edit().putLong(K_LAST, System.currentTimeMillis()).apply();
        check(false);
    }

    /** @param verbose true si lo ha pedido el usuario (informa también si no hay nada). */
    public void check(boolean verbose) {
        String repo = act.getString(R.string.update_repo).trim();
        if (repo.isEmpty()) {
            if (verbose) info("Esta versión no se compiló en GitHub, así que no sabe dónde buscar actualizaciones.");
            return;
        }
        long installed = installedVersion();
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(new String(get(
                        "https://api.github.com/repos/" + repo + "/releases/latest"), StandardCharsets.UTF_8));
                String tag = rel.optString("tag_name", "");
                long remote = Long.parseLong(tag.replaceAll("[^0-9]", "").isEmpty() ? "0" : tag.replaceAll("[^0-9]", ""));
                String apkUrl = null;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if (a.optString("name").toLowerCase().endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url");
                            break;
                        }
                    }
                }
                final String url = apkUrl;
                final String name = rel.optString("name", tag);
                main.post(() -> {
                    if (remote > installed && url != null) {
                        offer(name, remote, url);
                    } else if (verbose) {
                        info("Tienes la última versión (1.0." + installed + ").");
                    }
                });
            } catch (IOException e) {
                if (verbose) main.post(() -> info(e.getMessage() != null && e.getMessage().contains("HTTP 404")
                        ? "No se encontraron versiones publicadas. ¿El repositorio es privado o aún no hay ninguna Release?"
                        : "No se pudo comprobar: " + e.getMessage()));
            } catch (Exception e) {
                if (verbose) main.post(() -> info("No se pudo comprobar: " + e.getMessage()));
            }
        }, "update").start();
    }

    private long installedVersion() {
        try {
            PackageInfo pi = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    private void offer(String name, long version, String url) {
        new AlertDialog.Builder(act)
                .setTitle("Hay una versión nueva")
                .setMessage(name + " (instalada: 1.0." + installedVersion() + ").\n\n"
                        + "Se descargará e instalará encima, sin perder tus proyectos.")
                .setPositiveButton("Actualizar", (d, w) -> download(url, version))
                .setNegativeButton("Ahora no", null)
                .show();
    }

    private void download(String url, long version) {
        // Android exige permitir «instalar apps desconocidas» a esta app
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(act)
                    .setMessage("Para actualizar, permite que esta app instale aplicaciones. "
                            + "Activa el permiso y vuelve a pulsar «Buscar actualización».")
                    .setPositiveButton("Abrir ajustes", (d, w) -> act.startActivity(new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + act.getPackageName()))))
                    .setNegativeButton("Cancelar", null)
                    .show();
            return;
        }
        DownloadManager dm = (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
        String file = "GnssPpkLogger-1.0." + version + ".apk";
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url))
                .setTitle("GNSS PPK Logger 1.0." + version)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, file);
        long id;
        try {
            id = dm.enqueue(r);
        } catch (RuntimeException e) {
            openInBrowser(url);
            return;
        }
        log.accept("Descargando actualización 1.0." + version + "…");
        poll(dm, id, url, 0);
    }

    /** Consulta el estado de la descarga cada segundo (sin receptores de difusión). */
    private void poll(DownloadManager dm, long id, String url, int tries) {
        main.postDelayed(() -> {
            int status = -1;
            try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(id))) {
                if (c != null && c.moveToFirst()) {
                    status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                }
            } catch (RuntimeException ignored) { }
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                install(dm.getUriForDownloadedFile(id), url);
            } else if (status == DownloadManager.STATUS_FAILED || tries > 600) {
                log.accept("La descarga de la actualización ha fallado; se abre en el navegador.");
                openInBrowser(url);
            } else {
                poll(dm, id, url, tries + 1);
            }
        }, 1000);
    }

    private void install(Uri apk, String url) {
        if (apk == null) { openInBrowser(url); return; }
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(apk, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            act.startActivity(i);
        } catch (RuntimeException e) {
            openInBrowser(url);
        }
    }

    private void openInBrowser(String url) {
        try {
            act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (RuntimeException e) {
            info("No se pudo abrir la descarga: " + url);
        }
    }

    private void info(String msg) {
        new AlertDialog.Builder(act).setMessage(msg).setPositiveButton("Aceptar", null).show();
    }

    private static byte[] get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "GnssPpkLogger");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }
}
