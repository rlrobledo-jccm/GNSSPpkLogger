#!/usr/bin/env python3
"""
puntos_ppk.py — Coordenadas de cada punto estacionado a partir de la solución
de RTKLIB (.pos) y del CSV de estacionamientos que genera GNSS PPK Logger.

Uso:
    python3 puntos_ppk.py SOLUCION.pos SESION_puntos.csv [opciones]

Opciones:
    --recorte S     segundos que se descartan al principio y al final de cada
                    estacionamiento (por defecto 5)
    --solo-fix      usar solo épocas con solución fija (Q=1); si un punto no
                    tiene ninguna, se indica y se usa la mejor disponible
    --huso N        huso UTM forzado (por defecto, el que corresponda a cada punto)
    --salida F      CSV de salida (por defecto: <puntos>_coordenadas.csv)
    --geojson F     además, escribe los puntos en GeoJSON
    --kml F         además, escribe los puntos en KML (Google Earth, QGIS…)

Requisitos: solo Python 3 (sin librerías externas).

Configura RTKLIB para que el .pos salga en lat/lon/altura elipsoidal, en
grados decimales y con tiempo GPST en formato aaaa/mm/dd hh:mm:ss.sss
(así vienen los ficheros .conf incluidos).

Las coordenadas quedan en el marco de la estación base. Si usas las
coordenadas oficiales ETRS89 de una estación de la red del IGN o de tu
comunidad, el resultado está en ETRS89 y la proyección UTM es la oficial en
España (ETRS89 / UTM). La altura es elipsoidal y de la MARCA (ya se ha restado la altura de antena
anotada en la app). Para pasarla a ortométrica
resta la ondulación del geoide EGM08-REDNAP en ese punto.
"""
import argparse
import csv
import json
import math
import os
import sys
from datetime import datetime, timedelta

QNAMES = {1: "FIX", 2: "FLOAT", 3: "SBAS", 4: "DGPS", 5: "SINGLE", 6: "PPP"}

# --------------------------------------------------------------- lectura .pos

def read_pos(path):
    sols = []
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            if not line.strip() or line.startswith("%"):
                continue
            p = line.split()
            if len(p) < 7:
                continue
            try:
                t = datetime.strptime(p[0] + " " + p[1], "%Y/%m/%d %H:%M:%S.%f")
            except ValueError:
                sys.exit("El .pos no tiene tiempo en formato aaaa/mm/dd hh:mm:ss.sss "
                         "(opción out-timeform=tmstr en RTKLIB) o no está en lat/lon/h.")
            sols.append({
                "t": t, "lat": float(p[2]), "lon": float(p[3]), "h": float(p[4]),
                "q": int(p[5]), "ns": int(p[6]),
            })
    if not sols:
        sys.exit("No hay soluciones en " + path)
    return sols


def read_points(path):
    pts = []
    with open(path, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            pts.append({
                "nombre": r["punto"],
                "ini": datetime.strptime(r["inicio_gpst"], "%Y/%m/%d %H:%M:%S.%f"),
                "fin": datetime.strptime(r["fin_gpst"], "%Y/%m/%d %H:%M:%S.%f"),
                "antena": float(r.get("antena_m") or 0.0),
            })
    return pts

# ---------------------------------------------------------------- geodesia

A = 6378137.0
F = 1 / 298.257222101  # GRS80 (ETRS89)
E2 = F * (2 - F)


def local_enu_std(rows, lat0, lon0, h0):
    """Desviación típica (m) en Este, Norte y Altura alrededor de la media."""
    phi = math.radians(lat0)
    n = A / math.sqrt(1 - E2 * math.sin(phi) ** 2)
    m = A * (1 - E2) / (1 - E2 * math.sin(phi) ** 2) ** 1.5
    de = [math.radians(r["lon"] - lon0) * n * math.cos(phi) for r in rows]
    dn = [math.radians(r["lat"] - lat0) * m for r in rows]
    du = [r["h"] - h0 for r in rows]

    def sd(v):
        return math.sqrt(sum(x * x for x in v) / (len(v) - 1)) if len(v) > 1 else float("nan")
    return sd(de), sd(dn), sd(du)


def utm(lat, lon, zone=None):
    """Geográficas GRS80 -> UTM (serie de Krüger hasta n^6, error < 1 mm)."""
    if zone is None:
        zone = int((lon + 180) // 6) + 1
    lon0 = math.radians((zone - 1) * 6 - 180 + 3)
    k0, fe = 0.9996, 500000.0
    fn = 0.0 if lat >= 0 else 10000000.0
    n = F / (2 - F)
    a_ = A / (1 + n) * (1 + n**2 / 4 + n**4 / 64 + n**6 / 256)
    alpha = [
        n / 2 - 2 * n**2 / 3 + 5 * n**3 / 16 + 41 * n**4 / 180 - 127 * n**5 / 288 + 7891 * n**6 / 37800,
        13 * n**2 / 48 - 3 * n**3 / 5 + 557 * n**4 / 1440 + 281 * n**5 / 630 - 1983433 * n**6 / 1935360,
        61 * n**3 / 240 - 103 * n**4 / 140 + 15061 * n**5 / 26880 + 167603 * n**6 / 181440,
        49561 * n**4 / 161280 - 179 * n**5 / 168 + 6601661 * n**6 / 7257600,
        34729 * n**5 / 80640 - 3418889 * n**6 / 1995840,
        212378941 * n**6 / 319334400,
    ]
    phi = math.radians(lat)
    lam = math.radians(lon) - lon0
    e = math.sqrt(E2)
    t = math.sinh(math.atanh(math.sin(phi)) - e * math.atanh(e * math.sin(phi)))
    xi_p = math.atan2(t, math.cos(lam))
    eta_p = math.atanh(math.sin(lam) / math.sqrt(1 + t * t))
    xi, eta = xi_p, eta_p
    for j, aj in enumerate(alpha, start=1):
        xi += aj * math.sin(2 * j * xi_p) * math.cosh(2 * j * eta_p)
        eta += aj * math.cos(2 * j * xi_p) * math.sinh(2 * j * eta_p)
    return zone, fe + k0 * a_ * eta, fn + k0 * a_ * xi

# --------------------------------------------------------------------- KML

def write_kml(path, results):
    from xml.sax.saxutils import escape
    pm = []
    for r in results:
        desc = (f"Calidad {r['calidad']} · {r['epocas_usadas']} épocas · "
                f"sdE {r['sd_e']:.2f} m · sdN {r['sd_n']:.2f} m · sdH {r['sd_h']:.2f} m<br/>"
                f"UTM {r['huso']}N: {r['utm_x']:.3f} / {r['utm_y']:.3f} · h elip {r['h_elip']:.3f} m")
        pm.append(f"""  <Placemark>
    <name>{escape(r['punto'])}</name>
    <description><![CDATA[{desc}]]></description>
    <Point><coordinates>{r['lon']:.9f},{r['lat']:.9f},{r['h_elip']:.3f}</coordinates></Point>
  </Placemark>""")
    with open(path, "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="UTF-8"?>\n<kml xmlns="http://www.opengis.net/kml/2.2">\n<Document>\n'
                + "\n".join(pm) + "\n</Document>\n</kml>\n")

# --------------------------------------------------------------- principal

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("pos")
    ap.add_argument("puntos")
    ap.add_argument("--recorte", type=float, default=5.0)
    ap.add_argument("--solo-fix", action="store_true")
    ap.add_argument("--huso", type=int, default=None)
    ap.add_argument("--salida", default=None)
    ap.add_argument("--geojson", default=None)
    ap.add_argument("--kml", default=None)
    a = ap.parse_args()

    sols = read_pos(a.pos)
    pts = read_points(a.puntos)
    out_path = a.salida or os.path.splitext(a.puntos)[0] + "_coordenadas.csv"
    trim = timedelta(seconds=a.recorte)

    results = []
    for p in pts:
        ini, fin = p["ini"] + trim, p["fin"] - trim
        if fin <= ini:  # estacionamiento demasiado corto para recortar
            ini, fin = p["ini"], p["fin"]
        rows = [s for s in sols if ini <= s["t"] <= fin]
        if not rows:
            print(f"  {p['nombre']}: sin soluciones en el .pos para ese intervalo", file=sys.stderr)
            continue
        n_fix = sum(1 for r in rows if r["q"] == 1)
        if a.solo_fix and n_fix:
            used = [r for r in rows if r["q"] == 1]
        else:
            best_q = min(r["q"] for r in rows)
            used = [r for r in rows if r["q"] == best_q]
            if a.solo_fix:
                print(f"  {p['nombre']}: sin épocas FIX, se usa {QNAMES.get(best_q, best_q)}", file=sys.stderr)
        q_used = min(r["q"] for r in used)
        lat = sum(r["lat"] for r in used) / len(used)
        lon = sum(r["lon"] for r in used) / len(used)
        h = sum(r["h"] for r in used) / len(used) - p["antena"]  # altura de la marca
        sde, sdn, sdu = local_enu_std(used, lat, lon, h + p["antena"])
        zone, x, y = utm(lat, lon, a.huso)
        results.append({
            "punto": p["nombre"], "lat": lat, "lon": lon, "h_elip": h, "antena": p["antena"],
            "huso": zone, "utm_x": x, "utm_y": y,
            "sd_e": sde, "sd_n": sdn, "sd_h": sdu,
            "epocas_usadas": len(used), "epocas_total": len(rows),
            "pct_fix": 100.0 * n_fix / len(rows), "calidad": QNAMES.get(q_used, str(q_used)),
            "sats_medio": sum(r["ns"] for r in used) / len(used),
        })

    if not results:
        sys.exit("Ningún punto coincide con el .pos. ¿Es el mismo día/sesión? ¿Tiempo en GPST?")

    with open(out_path, "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["punto", "lat", "lon", "h_elip_marca", "antena_m", "huso", "utm_x", "utm_y",
                    "sd_e_m", "sd_n_m", "sd_h_m", "epocas_usadas", "epocas_total",
                    "pct_fix", "calidad", "sats_medio"])
        for r in results:
            w.writerow([r["punto"], f"{r['lat']:.9f}", f"{r['lon']:.9f}", f"{r['h_elip']:.3f}",
                        f"{r['antena']:.3f}", r["huso"], f"{r['utm_x']:.3f}", f"{r['utm_y']:.3f}",
                        f"{r['sd_e']:.3f}", f"{r['sd_n']:.3f}", f"{r['sd_h']:.3f}",
                        r["epocas_usadas"], r["epocas_total"], f"{r['pct_fix']:.0f}",
                        r["calidad"], f"{r['sats_medio']:.1f}"])

    if a.geojson:
        fc = {"type": "FeatureCollection", "features": [{
            "type": "Feature",
            "geometry": {"type": "Point", "coordinates": [r["lon"], r["lat"], r["h_elip"]]},
            "properties": {k: v for k, v in r.items() if k not in ("lat", "lon")},
        } for r in results]}
        with open(a.geojson, "w", encoding="utf-8") as f:
            json.dump(fc, f, ensure_ascii=False, indent=1)

    if a.kml:
        write_kml(a.kml, results)

    print(f"{'Punto':<10}{'UTM X':>13}{'UTM Y':>14}{'h elip':>10}  {'sdE':>6}{'sdN':>6}{'sdH':>6}  {'Calidad':<7}{'%FIX':>5}{'N':>6}")
    for r in results:
        print(f"{r['punto']:<10}{r['utm_x']:>13.3f}{r['utm_y']:>14.3f}{r['h_elip']:>10.3f}  "
              f"{r['sd_e']:>6.2f}{r['sd_n']:>6.2f}{r['sd_h']:>6.2f}  {r['calidad']:<7}{r['pct_fix']:>5.0f}{r['epocas_usadas']:>6}")
    extra = [x for x in (a.geojson, a.kml) if x]
    print(f"\nGuardado en {out_path}" + (" y " + ", ".join(extra) if extra else ""))
    print("Nota: sd = dispersión interna del estacionamiento; la exactitud real suele ser peor.")


if __name__ == "__main__":
    main()
