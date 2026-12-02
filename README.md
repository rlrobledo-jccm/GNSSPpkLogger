# GNSS PPK Logger

App Android para levantamientos y replanteos con el GNSS **interno** del móvil,
con postproceso diferencial contra una estación base (PPK con fase, o DGNSS por
código si el móvil no entrega fase).

Qué aporta frente a GnssLogger / Geo++ RINEX Logger:

- **Estacionamientos por punto**: nombre, inicio/fin (en GPST) y autoincremento
  P1 → P2 → P3…, con **pitido al alcanzar la duración objetivo**.
- **Diagnóstico en vivo**: satélites, señales con código, **con fase (ADR)**,
  **doble frecuencia L5/E5a**, C/N0 medio y **cortes de seguimiento** (duty
  cycling), con avisos de qué hacer.
- **Seguimiento completo forzado** (Android 12+) sin tocar opciones de desarrollador.
- RINEX 3.03 listo para RTKLIB y **script que promedia cada punto** y da
  coordenadas geográficas + UTM con su dispersión.
- **Proyectos**: cada uno con sus sesiones, estacionamientos, capa y resultados de replanteo.
- **Guardado en la carpeta que elijas** (memoria interna o tarjeta SD).
- **Replanteo** desde KML, KMZ o CSV (geográficas o UTM ETRS89): flecha con
  brújula, incrementos Norte/Este, diana al acercarse, «Marcar replanteado» y
  «Estacionar aquí» para comprobar el punto por PPK.

---

## 1. Compilar e instalar

### Opción A — En GitHub, sin instalar nada

1. Crea una cuenta en github.com y un repositorio nuevo (puede ser privado).
2. *Add file → Upload files* y arrastra **el contenido** de la carpeta
   `GnssPpkLogger` (incluida la carpeta oculta `.github`). Pulsa *Commit changes*.
3. Ve a la pestaña **Actions**: se lanza «Compilar APK» solo (unos 5 minutos).
4. Cuando salga en verde, entra en la ejecución y descarga **GnssPpkLogger-apk**
   (un .zip con `app-debug.apk`).
5. Pasa el APK al móvil e instálalo (Android pedirá permitir «instalar apps de
   origen desconocido» para el gestor de archivos o el navegador).

Cada vez que subas un cambio, GitHub genera un APK nuevo y lo publica como
**Release** (pestaña *Releases* del repositorio, versión 1.0.N).

**Actualizaciones:** la app consulta las Releases al abrirse (una vez al día)
y con el botón **Buscar actualización**. Si hay una versión nueva, la descarga y
abre el instalador; pulsa *Actualizar* y se conservan proyectos y ajustes.
Requisitos: el repositorio debe ser **público**, y la primera vez Android
pedirá permitir que la app instale aplicaciones. Todas las versiones se
firman con la misma clave (`app/ppk-debug.keystore`), por eso se instalan
encima sin desinstalar.

### Opción B — En tu ordenador con Android Studio

1. Instala **Android Studio** (versión reciente).
2. *File → Open…* y elige la carpeta `GnssPpkLogger`. Deja que sincronice Gradle
   (descarga el plugin de Android la primera vez).
3. En el móvil: *Ajustes → Acerca del teléfono → Información de software* → pulsa
   7 veces «Número de compilación» para activar las opciones de desarrollador;
   después activa **Depuración USB**.
4. Conecta el móvil y pulsa ▶ *Run*. También puedes generar el APK con
   *Build → Build APK(s)* e instalarlo a mano.

Requisitos: Android 10 o superior. Sin dependencias externas.

## 2. Preparar el móvil (una vez)

- Opciones de desarrollador → **Forzar mediciones GNSS completas**: activado.
  (En Android 12+ la app ya lo pide por su cuenta, pero no estorba.)
- Ubicación activada en modo de **alta precisión**.
- Desactiva el ahorro de batería durante el trabajo.

## 3. Proyectos y carpeta

- **Proyecto…**: elige uno o crea uno nuevo. Todo lo que grabes o replantees va a ese proyecto.
- **Carpeta…**: elige una carpeta del dispositivo (p. ej. `Topografia` en la tarjeta SD).
  Si no eliges ninguna, se usa `Descargas/GnssPpk`. Dentro se crea una subcarpeta por proyecto.
- La app trabaja en su memoria interna y **copia al destino** cada vez que terminas
  una sesión, marcas un punto o cargas una capa (solo lo nuevo o modificado).
  Si cambias de carpeta, se vuelve a copiar todo.

Contenido de la carpeta de un proyecto:

| Fichero | Qué es |
|---|---|
| `SESION_aaaammdd_hhmmss.26o` | observaciones RINEX de cada sesión |
| `SESION_..._puntos.csv` | estacionamientos (tiempos GPST, altura de antena) |
| `SESION_..._emlid.csv` | estacionamientos en formato Emlid Flow (para Stop & Go de Emlid Studio) |
| `capa_replanteo.kml/kmz/csv` | copia de la capa cargada |
| `replanteo_resultados.csv` | puntos marcados: posición del móvil, ΔN, ΔE y distancia |

## 4. En campo: grabación y estacionamientos

1. Escribe un nombre de sesión (p. ej. `FINCA1`) y pulsa **Iniciar grabación**
   **al aire libre**. Espera 1-2 minutos a que haya satélites estables.
2. Mira el panel:
   - `Con FASE (ADR) > 0` → tu móvil permite **PPK con fase** (mejor precisión).
   - `Con FASE (ADR) : 0` → solo **DGNSS por código** (≈ 0,5–1,5 m).
   - `Doble frec. L5 > 0` → mejor todavía.
   - `Cortes seguim.` debe quedarse quieto; si sube, hay duty cycling.
3. En cada punto: pon el móvil **quieto y horizontal**, mejor apoyado sobre una
   **placa metálica de 10–20 cm** (hace de plano de tierra y reduce el
   multitrayecto) y sobre un jalón o trípode. Anota la **altura de antena**:
   la distancia vertical de la marca del suelo al móvil (p. ej. la altura del
   jalón). Pulsa **Iniciar estacionamiento**
   y espera al pitido (por defecto 300 s). Pulsa **Terminar estacionamiento**.
4. Al acabar, **Detener grabación**. Los ficheros se copian a la carpeta del proyecto.

Consejos: cielo despejado, lejos de paredes, coches y árboles; la antena del
móvil está normalmente en la parte superior: no la tapes con la mano.

## 5. Replanteo

1. Pestaña **REPLANTEO** → **Cargar capa de puntos**. Formatos admitidos:
   - **KML / KMZ** (Google Earth, QGIS, etc.): se usan los Placemark de tipo
     punto. Si solo hay líneas o polígonos, la app ofrece usar sus vértices.
   - **CSV / TXT** con columnas `nombre, latitud, longitud[, altura]` o
     `nombre, X, Y[, altura]` en **UTM ETRS89** (la app pregunta el huso).
     Separador coma, punto y coma o tabulador; la cabecera es opcional.
2. Elige el punto (la lista se ordena por cercanía) o usa ◀ ▶.
3. Sigue la flecha. Debajo tienes «Ve X m al NORTE y Y m al ESTE», la distancia
   y el rumbo. Si el móvil tiene brújula, la flecha gira con él (calíbrala
   moviendo el móvil en forma de 8). Al acercarte a menos de 3× la tolerancia
   aparece una **diana**: el centro es el punto y el círculo azul eres tú.
4. **Marcar replanteado** guarda la posición en `replanteo_resultados.csv` y
   salta al siguiente punto pendiente más cercano.
5. **Estacionar aquí** (con la grabación en marcha) abre un estacionamiento
   con el nombre del punto. Después, en la oficina, el PPK te dirá con qué
   precisión quedó realmente marcado.

**Precisión del replanteo en vivo** = la del GPS del móvil (2–5 m, la app la
muestra). Con un **receptor RTK externo** (ArduSimple, Emlid, Holybro F9P
Helical…) conectado mediante una app que ofrezca *ubicación simulada*
(SW Maps, Lefebure NTRIP Client) y elegida en Opciones de desarrollador →
«Seleccionar aplicación de ubicación simulada», esta app recibe la posición RTK
y **el replanteo pasa a ser centimétrico** sin cambiar nada. (Las grabaciones
RINEX siguen viniendo del chip interno del móvil.)

## 6. Datos de la estación base

### Automático desde la app (recomendado)

Pestaña GRABACIÓN → **Descargar base IGN (estación más cercana)**:

1. Elige la sesión (si hay varias).
2. La app calcula las estaciones ERGNSS del IGN más cercanas a donde grabaste
   y te las muestra con su distancia. Elige una (normalmente la primera).
3. Descarga las horas que cubren la sesión (a 1 s si existen; si no, a 30 s),
   las descomprime (gzip + Hatanaka) y las une en dos ficheros del proyecto:
   - `BASE_<ESTACIÓN>_<sesión>.26o` → observación de la base
   - `BASE_<ESTACIÓN>_<sesión>.26p` → navegación mixta
4. Si una estación no tiene datos de esas horas, prueba con la siguiente.

Requiere conexión a internet. El IGN publica cada fichero horario unos minutos
después de terminar la hora: si acabas de grabar, espera un rato. Los datos a
1 s solo se conservan unos meses; para sesiones antiguas se usan los de 30 s.

Si la descompresión fallase, la app guarda en el proyecto el fichero original
(`.crx.gz`) para que lo conviertas con CRX2RNX en el ordenador.

### Manual

Descarga el RINEX de observación (y el de navegación) de la estación más
cercana (idealmente < 10–20 km) **para las mismas horas**, a la mayor
frecuencia disponible (1 s si existe):

- Red **ERGNSS del IGN** (datos de geodesia del IGN, descarga gratuita).
- Redes autonómicas: ICGC (Cataluña), ITACyL (Castilla y León), RAP (Andalucía),
  Red GNSS de la Comunitat Valenciana, etc.

Comprueba que las coordenadas de la cabecera del RINEX de la base son las
oficiales ETRS89 (si no, ponlas a mano en RTKLIB: *Options → Positions → Base*).

## 7. Coordenadas directamente en la app

Pestaña GRABACIÓN → **Calcular coordenadas de los puntos**. La app mira la sesión
y elige el método sola:

- **Móvil sin fase ni doble frecuencia** (p. ej. Samsung XCover6 Pro): usa la
  posición del propio GPS del móvil, mediana de todo el estacionamiento, con la
  precisión que indica Android. No hace falta descargar la base. Las pruebas
  demostraron que, sin fase, la corrección con la base no mejora esta posición:
  el error de estos móviles viene de su antena (rebotes), y eso la base no lo corrige.
- **Móvil con fase (ADR) o doble frecuencia (L5/E5a)**: corrige cada época con la
  estación base del IGN (DGPS por código, GPS + Galileo) y promedia cada
  estacionamiento (mediana, descartando 5 s al principio y al final). Si aún no
  hay base, la app ofrece descargarla. Para precisión submétrica con fase, usa
  además Emlid Studio o RTKLIB (apartados siguientes).

Resultado, guardado en el proyecto:
- `SESION_coordenadas.csv`: UTM, altura elipsoidal de la marca, precisión y método
  (`MOVIL` o `DGPS`).
- `SESION_puntos.kml`: para Google Earth, QGIS, etc.

## 7 bis. Postproceso con Emlid Studio (móviles con fase)

Emlid Studio es gratuito (Windows y macOS) y admite RINEX de cualquier receptor.

1. Instala Emlid Studio desde la web de Emlid.
2. Elige el modo **Stop & Go with Emlid Flow**.
3. Arrastra a sus casillas:
   - **Rover**: el `.26o` del móvil.
   - **Base**: el `BASE_..._.26o` descargado por la app.
   - **Navigation**: el `BASE_..._.26p` descargado por la app.
   - **Project CSV**: el `SESION_..._emlid.csv` de la app.
4. En los ajustes de proceso:
   - Móvil **sin fase** (p. ej. Samsung con Snapdragon): modo de posicionamiento
     **DGPS** (o *Code*), solución *Forward*.
   - Móvil **con fase**: **Kinematic**, solución *Combined*.
   - Máscara de elevación 15°, y desactiva GLONASS en la resolución de ambigüedades.
   - Desmarca «Fix only» (con móvil casi nunca hay FIX).
5. **Process**. Emlid Studio genera un CSV con las coordenadas corregidas de cada
   punto, ya con la altura de antena descontada.

Las horas del `_emlid.csv` van en UTC, como espera Emlid Studio. Cada punto
tiene al menos 1 s de duración para que no salga el error «zero points found».

## 8. Postproceso con RTKLIB (alternativa)

Usa **RTKLIB demo5** (rtklibexplorer, versión b34 o posterior).

- Móvil **con fase** → `postproceso/ppk_fase.conf`
- Móvil **sin fase** → `postproceso/dgnss_codigo.conf`

Con la interfaz (RTKPOST): *Options → Load* el `.conf`, y pon como Rover el `.26o`
del móvil, Base el RINEX de la estación y Nav el fichero de navegación de la base.

Por línea de comandos:

```
rnx2rtkp -k ppk_fase.conf -o FINCA1.pos FINCA1_xxx.26o BASE.26o BASE.26n BASE.26g BASE.26l
```

(usa los ficheros de navegación que tengas: mixto `.rnx`/`.26p`, o por sistema).

## 9. Coordenadas de cada punto (con RTKLIB)

```
python3 postproceso/puntos_ppk.py FINCA1.pos FINCA1_xxx_puntos.csv --geojson FINCA1.geojson
```

Salida (pantalla y `..._coordenadas.csv`): latitud, longitud, altura elipsoidal,
UTM (huso automático; `--huso 30` para forzarlo), desviaciones típicas E/N/H,
% de épocas FIX y calidad usada. Opciones: `--recorte 5` (s descartados al
principio y final de cada punto) y `--solo-fix`.

Las coordenadas quedan en el sistema de la base (ETRS89 si la base lo está).
La altura es la **de la marca** (se descuenta la altura de antena anotada) y
es **elipsoidal**: para ortométrica resta la ondulación del geoide
EGM08-REDNAP.

## 10. Precisión esperable (orientativa, cielo abierto)

| Caso | Horizontal |
|---|---|
| GPS del móvil sin corregir | 2–5 m |
| DGNSS por código, estacionamiento 5 min | 0,5–1,5 m |
| PPK con fase, estacionamiento 5–10 min | 0,05–0,3 m (casi siempre FLOAT) |
| PPK con fase en movimiento | 0,3–1 m |
| Replanteo en vivo con el GPS del móvil | 2–5 m |
| Replanteo con receptor RTK externo (ubicación simulada) | 0,01–0,03 m |

La «sd» del script mide la dispersión interna, no la exactitud: valida tu
método midiendo algún vértice o punto de coordenadas conocidas.

## Estructura

```
app/src/main/java/es/ppk/gnsslogger/
  MainActivity.java        interfaz (grabación, proyectos, replanteo)
  GnssRecorder.java        medidas Android → RINEX y estacionamientos
  ProjectStore.java        proyectos y copia a la carpeta elegida / Descargas
  StakeoutView.java        flecha y diana de replanteo
  core/PointsImporter.java KML / KMZ / CSV (geográficas o UTM)
  core/StakeMath.java      incrementos N/E, distancia, rumbo
  core/Utm.java            UTM ETRS89 ↔ geográficas
  core/IgnStations.java    estaciones ERGNSS del IGN (coordenadas)
  core/IgnDownloader.java  descarga de datos horarios del IGN
  core/Hatanaka.java       descompresor Compact RINEX 3 (.crx)
  core/RinexTools.java     unión de ficheros RINEX y lectura de cabeceras
  core/ObsBuilder.java     pseudodistancia, fase, Doppler (Java puro)
  core/RinexObsWriter.java RINEX 3.03
  core/PointLog.java       CSV de estacionamientos
postproceso/
  ppk_fase.conf, dgnss_codigo.conf, puntos_ppk.py
```
