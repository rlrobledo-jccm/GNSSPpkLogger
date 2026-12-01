package es.ppk.gnsslogger;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Proyectos: cada proyecto es una carpeta de trabajo interna de la app
 * (Android/data/es.ppk.gnsslogger/files/proyectos/NOMBRE) que se copia
 * ("sincroniza") a la carpeta que elija el usuario, o a Descargas/GnssPpk si no
 * ha elegido ninguna. Solo se copian los ficheros nuevos o modificados.
 */
public final class ProjectStore {

    public static final String STAKE_LAYER_PREFIX = "capa_replanteo.";
    public static final String STAKE_RESULTS = "replanteo_resultados.csv";

    private static final String PREFS = "proyectos";
    private static final String K_CURRENT = "actual";
    private static final String K_TREE = "carpeta";
    private static final String DEFAULT_PROJECT = "GENERAL";

    private final Context ctx;
    private final SharedPreferences prefs;
    private final File root;

    public ProjectStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.root = new File(this.ctx.getExternalFilesDir(null), "proyectos");
        //noinspection ResultOfMethodCallIgnored
        root.mkdirs();
        if (list().isEmpty()) create(DEFAULT_PROJECT);
    }

    // ------------------------------------------------------------- proyectos

    public List<String> list() {
        List<String> out = new ArrayList<>();
        File[] fs = root.listFiles(File::isDirectory);
        if (fs != null) for (File f : fs) out.add(f.getName());
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    public String current() {
        String c = prefs.getString(K_CURRENT, null);
        if (c == null || !new File(root, c).isDirectory()) {
            List<String> l = list();
            c = l.isEmpty() ? create(DEFAULT_PROJECT) : l.get(0);
            setCurrent(c);
        }
        return c;
    }

    public void setCurrent(String name) {
        prefs.edit().putString(K_CURRENT, name).apply();
    }

    /** Crea (si no existe) y devuelve el nombre normalizado. */
    public String create(String name) {
        String n = sanitize(name);
        if (n.isEmpty()) n = DEFAULT_PROJECT;
        //noinspection ResultOfMethodCallIgnored
        new File(root, n).mkdirs();
        return n;
    }

    public File dir(String project) {
        File d = new File(root, project);
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    public File currentDir() {
        return dir(current());
    }

    /** Capa de replanteo guardada en el proyecto (o null). */
    public File stakeLayer(String project) {
        File[] fs = dir(project).listFiles((d, n) -> n.startsWith(STAKE_LAYER_PREFIX));
        if (fs == null || fs.length == 0) return null;
        Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return fs[0];
    }

    /** Guarda una copia de la capa importada en el proyecto (sustituye a la anterior). */
    public File saveStakeLayer(String project, byte[] data, String originalName) throws IOException {
        File[] old = dir(project).listFiles((d, n) -> n.startsWith(STAKE_LAYER_PREFIX));
        if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
            f.delete();
        String ext = "kml";
        String lower = originalName == null ? "" : originalName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot >= 0 && dot < lower.length() - 1) ext = lower.substring(dot + 1);
        File f = new File(dir(project), STAKE_LAYER_PREFIX + ext);
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
        return f;
    }

    public int utmZone(String project) {
        return prefs.getInt("huso:" + project, 0);
    }

    public void setUtmZone(String project, int zone) {
        prefs.edit().putInt("huso:" + project, zone).apply();
    }

    // --------------------------------------------------------------- destino

    public Uri tree() {
        String s = prefs.getString(K_TREE, null);
        return s == null ? null : Uri.parse(s);
    }

    /** Guarda la carpeta elegida con ACTION_OPEN_DOCUMENT_TREE y conserva el permiso. */
    public void setTree(Uri tree) {
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        ctx.getContentResolver().takePersistableUriPermission(tree, flags);
        prefs.edit().putString(K_TREE, tree.toString()).apply();
        clearSyncMarks();
    }

    public void clearTree() {
        prefs.edit().remove(K_TREE).apply();
        clearSyncMarks();
    }

    public String destinationLabel() {
        Uri t = tree();
        if (t == null) return "Descargas/GnssPpk";
        String id = DocumentsContract.getTreeDocumentId(t); // p.ej. "primary:Topografia/Obras"
        int c = id.indexOf(':');
        String vol = c > 0 ? id.substring(0, c) : "";
        String path = c >= 0 ? id.substring(c + 1) : id;
        return ("primary".equals(vol) ? "Memoria interna" : "Tarjeta " + vol) + "/" + path;
    }

    // ---------------------------------------------------------- sincronizar

    /**
     * Copia al destino los ficheros del proyecto que sean nuevos o hayan cambiado.
     * Bloqueante: llamar fuera del hilo principal. Devuelve los nombres copiados.
     */
    public List<String> sync(String project) throws IOException {
        List<String> copied = new ArrayList<>();
        File[] files = dir(project).listFiles(f -> f.isFile() && !f.getName().endsWith(".tmp"));
        if (files == null) return copied;
        Uri tree = tree();
        String projDocId = null;
        if (tree != null) projDocId = ensureDir(tree, DocumentsContract.getTreeDocumentId(tree), project);

        for (File f : files) {
            String key = "sync:" + (tree == null ? "dl" : tree.toString()) + ":" + project + "/" + f.getName();
            String stamp = f.lastModified() + ":" + f.length();
            if (stamp.equals(prefs.getString(key, null))) continue;
            if (tree != null) copyToTree(tree, projDocId, f);
            else copyToDownloads(project, f);
            prefs.edit().putString(key, stamp).apply();
            copied.add(f.getName());
        }
        return copied;
    }

    private void clearSyncMarks() {
        SharedPreferences.Editor e = prefs.edit();
        for (String k : prefs.getAll().keySet()) if (k.startsWith("sync:")) e.remove(k);
        e.apply();
    }

    // SAF ------------------------------------------------------------------

    private String ensureDir(Uri tree, String parentId, String name) throws IOException {
        String id = findChild(tree, parentId, name);
        if (id != null) return id;
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId);
        Uri created = DocumentsContract.createDocument(ctx.getContentResolver(), parent,
                DocumentsContract.Document.MIME_TYPE_DIR, name);
        if (created == null) throw new IOException("No se pudo crear la carpeta " + name);
        return DocumentsContract.getDocumentId(created);
    }

    private String findChild(Uri tree, String parentId, String name) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        String[] proj = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        try (Cursor c = ctx.getContentResolver().query(children, proj, null, null, null)) {
            if (c == null) return null;
            while (c.moveToNext()) {
                if (name.equals(c.getString(1))) return c.getString(0);
            }
        }
        return null;
    }

    private void copyToTree(Uri tree, String dirId, File f) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        String id = findChild(tree, dirId, f.getName());
        Uri uri;
        if (id != null) {
            uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        } else {
            // octet-stream: así Android no añade extensiones al nombre
            uri = DocumentsContract.createDocument(cr,
                    DocumentsContract.buildDocumentUriUsingTree(tree, dirId),
                    "application/octet-stream", f.getName());
            if (uri == null) throw new IOException("No se pudo crear " + f.getName());
        }
        write(cr, uri, f);
    }

    // MediaStore (Descargas) ---------------------------------------------

    private void copyToDownloads(String project, File f) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        String rel = Environment.DIRECTORY_DOWNLOADS + "/GnssPpk/" + project + "/";
        Uri uri = null;
        String[] proj = {MediaStore.MediaColumns._ID};
        String sel = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                + MediaStore.MediaColumns.RELATIVE_PATH + "=?";
        try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel,
                new String[]{f.getName(), rel}, null)) {
            if (c != null && c.moveToFirst()) {
                uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
            }
        }
        if (uri == null) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.getName());
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
            uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("No se pudo crear " + f.getName() + " en Descargas");
        }
        write(cr, uri, f);
    }

    private static void write(ContentResolver cr, Uri uri, File f) throws IOException {
        try (OutputStream os = cr.openOutputStream(uri, "wt"); InputStream is = new FileInputStream(f)) {
            if (os == null) throw new IOException("No se pudo abrir " + uri);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    static String sanitize(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_-]", "_");
    }
}
