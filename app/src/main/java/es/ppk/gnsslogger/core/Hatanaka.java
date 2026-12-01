package es.ppk.gnsslogger.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Writer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Descompresor de Compact RINEX 3 (formato Hatanaka, ficheros .crx) a RINEX 3.
 * Implementado a partir de la descripción del formato (Hatanaka, 2008):
 * <ul>
 *   <li>Línea de época: diferencia de texto respecto a la anterior (' ' = igual,
 *       '&amp;' = espacio); si empieza por '&gt;' es una línea completa. Lleva la
 *       lista de satélites a partir de la columna 42.</li>
 *   <li>Línea de reloj (puede estar vacía) tras cada época normal.</li>
 *   <li>Una línea por satélite: un campo por observable separado por espacios
 *       ("k&amp;valor" inicia un arco con diferencias de orden k; un número es la
 *       diferencia de orden k; vacío = sin dato) y, al final, las banderas
 *       LLI/SSI como diferencia de texto.</li>
 * </ul>
 * Los valores se guardan en milésimas (enteros) para no perder precisión.
 */
public final class Hatanaka {

    private Hatanaka() {}

    private static final int MAX_ORDER = 5;

    private static final class Arc {
        final long[] dy = new long[MAX_ORDER + 1];
        int order, count;
    }

    private static final class SatState {
        Arc[] arcs;
        String flags = "";
    }

    public static void decompress(BufferedReader in, Writer out) throws IOException {
        String l1 = in.readLine();
        if (l1 == null || !l1.contains("CRINEX VERS")) throw new IOException("No es un fichero Compact RINEX");
        if (l1.trim().startsWith("1.")) throw new IOException("Compact RINEX 1 (RINEX 2) no soportado");
        String l2 = in.readLine();
        if (l2 == null) throw new IOException("Cabecera CRINEX incompleta");

        // Cabecera RINEX: se copia tal cual y se leen los tipos de observable
        Map<Character, Integer> ntypes = new HashMap<>();
        char curSys = 0;
        int need = 0, got = 0;
        String line;
        while (true) {
            line = in.readLine();
            if (line == null) throw new IOException("Cabecera RINEX sin END OF HEADER");
            out.write(line);
            out.write('\n');
            String label = line.length() > 60 ? line.substring(60).trim() : "";
            if (label.equals("SYS / # / OBS TYPES")) {
                if (line.charAt(0) != ' ') {
                    curSys = line.charAt(0);
                    need = Integer.parseInt(line.substring(3, 6).trim());
                    ntypes.put(curSys, need);
                    got = 0;
                }
                got += countTypes(line);
            }
            if (label.equals("END OF HEADER")) break;
        }
        if (ntypes.isEmpty()) throw new IOException("La cabecera no tiene SYS / # / OBS TYPES");

        String epoch = "";
        Map<String, SatState> prev = new HashMap<>();
        long nEpoch = 0;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty() && epoch.isEmpty()) continue;
            epoch = line.startsWith(">") ? line : repair(epoch, line);
            if (!epoch.startsWith(">") || epoch.length() < 35) {
                throw new IOException("Línea de época no válida tras " + nEpoch + " épocas: " + line);
            }
            char flag = epoch.charAt(31);
            int nsat = Integer.parseInt(epoch.substring(32, 35).trim());
            String head = rtrim(epoch.substring(0, 35));

            if (flag >= '2' && flag <= '5') {
                // Suceso: le siguen nsat líneas de cabecera literales
                out.write(head);
                out.write('\n');
                for (int i = 0; i < nsat; i++) {
                    String ev = in.readLine();
                    if (ev == null) throw new IOException("Fichero truncado en un suceso");
                    out.write(ev);
                    out.write('\n');
                }
                epoch = "";
                continue;
            }

            String clock = in.readLine(); // reloj del receptor (se ignora)
            if (clock == null) throw new IOException("Fichero truncado (línea de reloj)");

            String list = epoch.length() > 35 ? epoch.substring(35).trim() : "";
            if (list.length() != nsat * 3) {
                throw new IOException("Lista de satélites incoherente en " + head);
            }
            out.write(head);
            out.write('\n');

            Map<String, SatState> cur = new LinkedHashMap<>();
            for (int s = 0; s < nsat; s++) {
                String sat = list.substring(s * 3, s * 3 + 3);
                Integer nt = ntypes.get(sat.charAt(0));
                if (nt == null) throw new IOException("Sistema sin tipos de observable: " + sat);
                String data = in.readLine();
                if (data == null) throw new IOException("Fichero truncado en " + head);

                SatState old = prev.get(sat);
                SatState st = new SatState();
                st.arcs = new Arc[nt];

                int pos = 0, len = data.length();
                StringBuilder sb = new StringBuilder(sat);
                long[] values = new long[nt];
                boolean[] has = new boolean[nt];
                for (int k = 0; k < nt; k++) {
                    String field;
                    if (pos > len) {
                        field = "";
                    } else {
                        int sp = data.indexOf(' ', pos);
                        if (sp < 0) sp = len;
                        field = data.substring(pos, sp);
                        pos = sp + 1;
                    }
                    if (field.isEmpty()) continue; // sin dato: el arco se reinicia
                    Arc arc;
                    int amp = field.indexOf('&');
                    if (amp >= 0) {
                        arc = new Arc();
                        arc.order = Integer.parseInt(field.substring(0, amp));
                        if (arc.order < 0 || arc.order > MAX_ORDER) throw new IOException("Orden no válido: " + field);
                        arc.count = 0;
                        arc.dy[0] = Long.parseLong(field.substring(amp + 1));
                    } else {
                        Arc o = (old == null || old.arcs == null || k >= old.arcs.length) ? null : old.arcs[k];
                        if (o == null) throw new IOException("Diferencia sin arco previo en " + sat + " " + head);
                        arc = o;
                        if (arc.count < arc.order) arc.count++;
                        arc.dy[arc.count] = Long.parseLong(field);
                        for (int j = arc.count - 1; j >= 0; j--) arc.dy[j] += arc.dy[j + 1];
                    }
                    st.arcs[k] = arc;
                    values[k] = arc.dy[0];
                    has[k] = true;
                }
                String flagDiff = pos <= len ? data.substring(pos) : "";
                st.flags = repair(old == null ? "" : old.flags, flagDiff);

                for (int k = 0; k < nt; k++) {
                    if (!has[k]) {
                        sb.append("                ");
                        continue;
                    }
                    sb.append(fmt(values[k]));
                    sb.append(charAt(st.flags, 2 * k));
                    sb.append(charAt(st.flags, 2 * k + 1));
                }
                out.write(rtrim(sb.toString()));
                out.write('\n');
                cur.put(sat, st);
            }
            prev = cur;
            nEpoch++;
        }
        out.flush();
    }

    /** Aplica una diferencia de texto: ' ' conserva, '&' pone espacio, otro carácter sustituye. */
    static String repair(String old, String diff) {
        StringBuilder sb = new StringBuilder(old);
        for (int i = 0; i < diff.length(); i++) {
            char c = diff.charAt(i);
            if (i >= sb.length()) sb.append(' ');
            if (c == ' ') continue;
            sb.setCharAt(i, c == '&' ? ' ' : c);
        }
        return rtrim(sb.toString());
    }

    private static char charAt(String s, int i) {
        return i < s.length() ? s.charAt(i) : ' ';
    }

    /** Milésimas → F14.3 exacto, sin pasar por double. */
    static String fmt(long v) {
        boolean neg = v < 0;
        long a = Math.abs(v);
        String s = (neg ? "-" : "") + (a / 1000) + "." + String.format(java.util.Locale.ROOT, "%03d", a % 1000);
        if (s.length() >= 14) return s.substring(s.length() - 14);
        StringBuilder sb = new StringBuilder();
        for (int i = s.length(); i < 14; i++) sb.append(' ');
        return sb.append(s).toString();
    }

    private static int countTypes(String line) {
        String t = line.substring(7, Math.min(60, line.length())).trim();
        return t.isEmpty() ? 0 : t.split("\\s+").length;
    }

    static String rtrim(String s) {
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == ' ') e--;
        return s.substring(0, e);
    }
}
