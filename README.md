# Proveedor Latinos

Extensiones de [CloudStream](https://github.com/recloudstream/cloudstream) para
catálogos de streaming en español latino.

> **Este README es el estado del proyecto.** Describe qué hay, cómo está
> construido, qué está verificado, qué está pendiente y con qué reglas se
> publica. Está pensado para que otra persona (o otra IA) pueda continuar el
> trabajo sin tener que reconstruir el contexto.
>
> **Última actualización: 14 de diciembre de 2026.**

---

## 1. Resumen rápido

| Dato | Valor |
|---|---|
| Extensiones | **14** (12 proveedores de contenido + 2 utilidades) |
| Versión publicada | la rama `builds` va por la **64**; esta entrega publica una versión **superior** (la número de ejecución del workflow, que nunca retrocede) |
| Suite funcional en vivo | **93/93 comprobaciones correctas** en la última ejecución (el total oscila entre 91 y 101 según cuántos mirrors responden) + 2 omitidas (Cloudflare) |
| Puertos de la suite | `animeonline`, `cinecalidad`, `flixcorn`, `flixlatam`, `gnula`, `gnulaone`, `latanime`, `pelisplushd`, `serieslan`, `sololatino`, `verpeliculasultra` (11 de 14) |
| Flujo de publicación | gate local → PR → check `validate` obligatorio → protección de rama → merge → rama `builds` |
| Manifiesto | `https://raw.githubusercontent.com/Anonimo-00/MiPlugin/builds/plugins.json` |
| Repositorio para la app | `https://raw.githubusercontent.com/Anonimo-00/MiPlugin/builds/repo.json` |

Las 14 extensiones:

| Extensión | Sitio | Contenido | Tipo |
|---|---|---|---|
| `SoloLatinoProvider` | [sololatino.net](https://sololatino.net) | Películas, series, animes y doramas | es |
| `FlixLatamProvider` | [flixlatam.com](https://flixlatam.com) | Películas, series y animes | es |
| `PelisPlusHDProvider` | [pelisplushd1.ws](https://pelisplushd1.ws) | Películas, series y animes | es |
| `GnulaProvider` | [gnula.la](https://gnula.la) | Películas, series y animes | es |
| `VerGnulaProvider` | [ver.gnula.one](https://ver.gnula.one) | Películas | es |
| `CinecalidadProvider` | [cinecalidad.org](https://cinecalidad.org) | Películas, series y animes | es |
| `VerPeliculasUltraProvider` | [verpeliculasultra.com](https://verpeliculasultra.com) | Películas | es |
| `FlixCornProvider` | [flixcorn.net](https://www.flixcorn.net) | Series y animes | es |
| `AnimeOnlineProvider` | [www.veranime.ninja](https://www.veranime.ninja) + [9anime.qpon](https://9anime.qpon) | Animes | es |
| `LatanimeProvider` | [latanime.org](https://latanime.org) | Animes | es |
| `SeriesLanProvider` | [serieslan.live](https://serieslan.live) | Series y animes | es |
| `HdfullProvider` | [hdfull.org](https://hdfull.org) | Películas y series (**necesita cuenta**) | es |
| `DlnaCasterPlugin` | — | Emisor DLNA para el TV | es |
| `TimeFixPlugin` | — | Corrección de tiempos de reproducción | es |

> **Nota:** este repositorio se ha desarrollado **con ayuda de IA** (asistente
> de programación). El código se verifica contra los sitios reales con
> `tools/verify.mjs`, pero los reproductores cambian con frecuencia: algún
> proveedor puede dejar de funcionar sin aviso. Si notas uno roto, corrígelo y
> publica con `publicar.ps1`; la versión se genera sola, no se edita a mano.

---

## 2. Estado actual por proveedor

Estado **a 14/12/2026**, con la última ejecución de `node tools/verify.mjs`
(93/93 correctas, 2 omitidas).

| Proveedor | Catálogo | Búsqueda | Ficha | Reproducción verificada | Cómo llega el vídeo |
|---|---|---|---|---|---|
| SoloLatino | ⛔ omitido (Cloudflare) | ⛔ omitido | ⛔ omitido | ✅ **HLS 1280×720** | `player.pelisserieshoy.com` + `embed69.org` (LAT/SUB) |
| FlixLatam | ✅ | ✅ 23/24 relevantes | ✅ | ✅ **HLS 1920×1080** | `embed69.org/f/<id>` → `dataLink` → vidhide/voe/streamwish |
| PelisPlusHD | ✅ | ✅ 30/40 relevantes | ✅ | ✅ **HLS** | `li[data-url]` → `nupload.my` (3 servidores, fallback) |
| Gnula | ✅ 5819 entradas | ✅ 24/24 | ✅ | ✅ **HLS 640×266** | `/wp-api/v1/player` → vimeos |
| Cinecalidad | ✅ 8432 entradas | ✅ 24/24 | ✅ | ✅ **HLS 640×266** | `/wp-api/v1/player` → voe + vimeos |
| AnimeOnline | ✅ 58 + 25 | ✅ | ✅ 25 + 9 epis. | ✅ **HLS 852×480** y **1920×1080** | DooPlay → `darkanimes.com` → 16 hosters; film → megaplay |
| Gnula (.one) | ✅ 42 | ✅ 8/8 | ✅ 5 servidores | ✅ **HLS 1920×1040** | vidara (`/api/stream`), streamwish, vidhide |
| VerPeliculasUltra | ✅ 24 | ✅ 13/20 | ✅ 24 | ✅ **HLS 1328×720** | hgcloud.to → audinifer.com; ok.ru (CDN no accesible desde la red de pruebas) |
| FlixCorn | ✅ 24 | ✅ 37/38 | ✅ 5 servidores | ✅ **HLS 1920×1080** | `/external/<id>` → vidara / voe / bysejikuar / rapidgator |
| Latanime | ✅ 30 | ✅ 28/30 | ✅ 7 servidores | ✅ **MP4 directo** | hexload, mixdrop, mp4upload (base64 `data-player`) |
| SeriesLan | ✅ 197 series | ✅ | ✅ 15 Epis. | ✅ **HLS 852×480** | `/api/rest/v1/episodes` → `player.serieslan.live` → vimeos con JWT |
| HDFull | ⚠️ requiere cuenta | ⚠️ | ⚠️ | ⚠️ no verificable sin credenciales | login → cookie `PHPSESSID` → tabla de servidores |
| DlnaCaster / TimeFix | — | — | — | — | utilidades, sin contenido remoto |

### Lo que está verificado y lo que no

**Verificado contra los sitios reales** (HTTP en vivo, sin caché):

- Catálogo, búsqueda con **relevancia** y paginación.
- Lectura de la ficha: título, año, póster, sinopsis, temporadas y episodios.
- Que el enlace resuelto devuelve **vídeo reproducible**, no solo una URL con
  forma correcta: el master HLS tiene que traer variantes, la variante tiene
  que traer segmentos y el primer segmento tiene que entregar bytes de vídeo.
- Que hay **fallback entre servidores**: si un CDN está caído, el título sigue
  siendo bueno porque otro servidor entrega el vídeo.

**No verificado (y por qué):**

| Elemento | Motivo |
|---|---|
| Catálogo/búsqueda/ficha de **SoloLatino** desde Node | Cloudflare bloquea al cliente HTTP (`403`). El proveedor usa un **WebView real** dentro de la app, que sí pasa. El reproductor EMBED69 y el HLS sí se verifican. |
| **HDFull** de punta a punta | El sitio es privado: hace falta usuario y contraseña. |
| **ok.ru** | Su CDN (`ok6-1.vkuser.net`, URLs firmadas) no contesta desde la red de pruebas. Se registra como *info*, no como fallo, porque el servidor no es del proveedor. |
| Algunos mirrors de **embed69** (`*.acek-cdn.com`) | Ocasionalmente inalcanzables. El verificador pasa al siguiente mirror. |
| Reproducción **dentro de la app** | En esta iteración **no se ha usado emulador ni ADB** (decisión del propietario). La comprobación en dispositivo la hace la persona que instala la extensión. |

---

## 3. Cómo está construido

```
.
├── build.gradle.kts              # Configuración raíz + mapa de verificadores
├── settings.gradle.kts           # Incluye automáticamente cada módulo
├── repo.json                     # Manifiesto del repositorio (URL para la app)
├── publicar.ps1                  # Gate local → commit → push → PR → checks → merge
├── tools/
│   ├── verify.mjs                # Suite funcional en vivo (11 proveedores)
│   ├── changed-modules.mjs       # Selecciona módulos/proveedores modificados
│   ├── prepare-build.mjs         # Prepara .cs3 + manifiesto con hashes reales
│   ├── pin-build.mjs             # Fija las URLs a un commit inmutable
│   ├── validate-build.mjs        # Valida el conjunto publicable
│   ├── validar-local.ps1         # Gate local: suite + compilación + hashes + tests
│   └── proteger-rama.ps1         # Exige PR y check validate en master/main
├── shared/
│   ├── src/main/kotlin/com/anonimo00/shared/
│   │   ├── Embed69.kt            # Reproductor EMBED69 + solver de Anubis
│   │   ├── Vimeos.kt             # Reproductor vimeos (P.A.C.K.E.R + pg_challenge)
│   │   ├── PackedPlayer.kt       # Reproductores con el HLS empaquetado (JS)
│   │   ├── FastApiProvider.kt    # Base para las APIs de WordPress FastAPI
│   │   └── SearchHelper.kt       # Búsqueda con títulos alternativos (TMDB + alias)
│   └── src/test/kotlin/.../ProviderTest.kt   # Test funcional compartido
├── <13 módulos de proveedor>/
└── .github/workflows/
    ├── validate-pr.yml           # CI obligatorio de cada PR (check `validate`)
    └── build.yml                 # Valida y publica en `builds` desde master/main
```

`shared/` se incrusta en cada `.cs3` con
`sourceSets["main"].java.srcDir("../shared/src/main/kotlin")`, así que los
reproductores comunes no se duplican. El `ProviderTest.kt` de `shared/src/test`
se comparte igual: cada módulo ejecuta la misma prueba funcional.

### Flujo de datos de un proveedor

1. **Catálogo / búsqueda** → HTML (o API) → `SearchResponse`.
2. **Ficha** → `MovieLoadResponse` / `TvSeriesLoadResponse` con poster, año,
   sinopsis y lista de episodios.
3. **Enlaces** → `loadLinks` devuelve `ExtractorLink`:
   - si el reproductor es conocido por CloudStream, se delega en `loadExtractor`;
   - si no, se resuelve a mano (`Vimeos`, `PackedPlayer`, API de vidara, nupload,
     hgcloud, ok.ru, megaplay…) y se entrega **el HLS ya resuelto** con su
     `Referer` y sus cabeceras.
4. **Reproducción** → la app reproduce el M3U8 con las cabeceras indicadas.

Regla de oro del proyecto: **un extractor puede "casar" con la URL y no
entregar ningún enlace**. Por eso todos los `loadLinks` cuentan los enlaces
realmente entregados y, si son cero, tiran de la reserva (`PackedPlayer`).
Un mirror caído no puede invalidar al proveedor.

---

## 4. Referencia técnica por familia de reproductor

Este es el conocimiento duro: lo que hay que saber para volver a arreglar
cada sitio cuando cambia.

### vimeos.net — `shared/Vimeos.kt`

- La playlist va **empaquetada con el packer de Dean Edwards** (base 36) y se
  desempaqueta con el `getAndUnpack` de CloudStream; de ahí salen el m3u8 y los
  subtítulos (`.vtt`).
- Formato actual: el reproductor publica un reto **`pg_challenge`** (`form#playback`)
  y luego una credencial en `XVSPlaybackGuard.create(...)`. El HLS **solo** se
  puede pedir con la cabecera **`X-XVS-Playback`**.
- El CDN **rechaza el user-agent móvil de Android** (403) aunque la credencial
  sea correcta: hay que usar un **UA de escritorio**
  (`Vimeos.DESKTOP_USER_AGENT`).
- En Gnula/Cinecalidad el reproductor puede venir envuelto en una página
  `videoapp.zip`: hay que leer su `iframe[src]` primero.

### EMBED69 — `shared/Embed69.kt`

- `dataLink` en claro con los servidores por idioma; cada enlace va cifrado con
  **AES-256-CBC** y la clave es `SHA-256(LINK_CHALLENGE + LINK_SALT)`.
- `embed69.org` está protegido por **Anubis** (proof of work): `Embed69.kt`
  resuelve el reto, saca las cookies y descifra los enlaces.
- **No se traducen los dominios**: `morencius.com`, `dhtpre.com`, `hglink.to`
  son mirrors reales. Traducirlos a `vidhidepro.com`/`streamwish.to` entrega
  404. `fixHost` solo se usa para una lista corta de mirrors de streamwish que
  sí están caídos (`swdyu`, `cybervynx`, `dumbalag`).

### VidHide / mirrors rotados — `shared/PackedPlayer.kt`

CloudStream no tiene extractores para `morencius.com`, `vibuxer.com`,
`hglink.to`, `bysejikuar.com`… pero sus páginas siguen publicando la playlist
dentro de un bloque JavaScript comprimido con el packer de Dean Edwards.
`PackedPlayer` reproduce el algoritmo del `JsUnpacker` de CloudStream (radix 36
y mayor, tabla de símbolos sustituida palabra a palabra), saca las claves
`hls2`/`hls3`/`hls4`, `file`, `player.src` y `wurl` y devuelve **todas** las
fuentes, no solo la primera.

Se usa como reserva en AnimeOnline, Latanime, VerGnula y VerPeliculasUltra, y
de forma directa en FlixLatam (donde el reproductor de embed69 es siempre de
esa familia).

El reproductor de FlixLatam resuelve con **`links.hls4 || links.hls3 ||
links.hls2`**, así que `hls4` —que sirve el propio mirror— va primero y el CDN
externo (`*.acek-cdn.com`, que se cae a menudo) después. Cada mirror se
resuelve **aislado**: si uno falla, se sigue con los demás, y si el JavaScript
no se puede leer se entrega **el enlace original** para que lo resuelvan los
extractores de CloudStream. Solo se ofrecen las playlists `.m3u8`: el mismo
JavaScript publica ficheros `.txt` y `.mp4` que no reproducen.

### Vidara — `vidara.to` / `vidaraa.cc`

- La página publica un espejo en la variable `MIRROR`; la API se llama en ese
  espejo, porque el dominio principal empieza a responder **429**.
- API: `POST <origen>/api/stream` con
  `{"filecode":"<code>","device":"web","codecs":[]}` → devuelve `streaming_url`.
- El verificador y los proveedores **reintentan con espera creciente** cuando
  la API devuelve 429 y **cachean** las playlists ya resueltas.

### hgcloud.to (rotador de dominio)

`main.js` salta a uno de los dominios principales (`audinifer.com`,
`hanerix.com`, `vibuxer.com`); en el dominio bueno ya viene la playlist
empaquetada (`links.hls4`). Se resuelve con `resolveHgCloud` y, si falla, con
`PackedPlayer`.

### nupload.my (PelisPlusHD)

El dominio real tiene **una sola "u"**. `resolveNupload`/`unwrapNupload`
desempaquetan la respuesta y hay que mandar `Origin: https://nupload.my` y la
clave de sesión al pedir los segmentos.

### ok.ru (VerPeliculasUltra)

Las fuentes vienen en `data-options`. Se replica el extractor upstream
(`OdnoklassnikiExtractor`): cabeceras concretas y como mucho 3 calidades. Su
CDN (`ok6-1.vkuser.net`) usa URLs firmadas que desde algunas redes no
responden; el verificador lo detecta, lo anota y salta al siguiente servidor.

### StreamWish, MixDrop, Mp4Upload, Hexload, Uqload

Se replican los extractores upstream de CloudStream: `links.hls2` para
StreamWish, `wurl` para MixDrop, `player.src` para Mp4Upload, `POST /download`
para Hexload. Cuando el hoster solo publica MP4, se acepta **medio directo**
comprobado con `Range` y su cookie de sesión (no se puede exigir HLS).

### FastAPI de WordPress (Gnula, Cinecalidad)

`/wp-api/v1/listing/{tipo}`, `/search`, `/single/{tipo}`,
`/single/episodes/list` y `/player`. Ojo: el tramo `/listing/{x}` no filtra
nada, el filtro real es el parámetro `postType`, así que hay que enviar los
dos.

### DooPlay + film (AnimeOnline)

- **`www.veranime.ninja` (DooPlay, fuente primaria)** — responde sin reto de
  Cloudflare y trae el mismo catálogo en español. Tarjetas `article.item` y
  `article.w_item_a`, búsqueda por la **API REST**
  (`/wp-json/wp/v2/{tvshows,movies}?search=…`), episodios en
  `#seasons ul.episodios li` (`.numerando` = "temporada - episodio") y
  reproductores en `#playeroptionsul li[data-post][data-nume]`. Esos `li` se
  resuelven con un `POST /wp-admin/admin-ajax.php?action=doo_player_ajax`, que
  devuelve un iframe de **darkanimes.com**: su página trae
  `<script id="msp-data">` con la clave `pk` y los servidores en `url` =
  **base64 xor** con `pk`.
- Los hosts antiguos (`ver2.animeonline.ninja`, `animeonline.one`,
  `animeonline.ninja`, `ww3`, `ww4`) ya **no existen** (NXDOMAIN).
- **Plantilla film** (9anime.qpon): `.flw-item`, `.server-item a.btn[data-hash]`
  (base64) → url interna `/stream/<id>/sub` → iframe de **megaplay.buzz**, que
  exige el `Referer` del sitio que lo embebe y devuelve `tracks` (subtítulos
  `.vtt`) y `enc`, un payload **AES-256-CBC** con la clave/iv fijos de su
  javascript que contiene el `master.m3u8`.

### Others

- **Latanime**: `a.play-video[data-player]` en base64 (sin cifrar) → hosters
  (hexload, mixdrop, mp4upload, savefiles, mega, voe).
- **SeriesLan**: `/api/rest/v1/episodes` → `player.serieslan.live` → vimeos con
  JWT; en la ficha, `div.Video iframe[src]` es la URL del reproductor.
- **FlixCorn**: `/external/<id>` **solo responde JSON si se pide como AJAX**;
  el servidor sale de `div.cap-server-row` → `a.cap-btn--direct[href^=/external/]`.
- **VerGnula**: `a.gn-srv[href]` → página intermedia → `div.Video iframe[src]`;
  la búsqueda usa el endpoint de sugerencias `/wp-json/gnula/v1/suggest?q=`.
- **VerPeliculasUltra**: `div.play-btn-cont[data-src]` (hgcloud, ok.ru, powvideo).
- **SoloLatino**: **WebView real** (el sitio cierra el cliente HTTP). El
  `User-Agent` y los *Client Hints* deben **coherentes entre sí**: se declara
  Chrome en ambos (`Sec-CH-UA: "Google Chrome"`). Antes se declaraba Brave en
  los Client Hints y el sitio respondía *"App no autorizada"*.
- **HDFull**: login con usuario/contraseña → cookie `PHPSESSID` guardada en
  preferencias y reutilizada; tabla de servidores y cifrado `ad`.

---

## 5. Verificación

### `tools/verify.mjs`

Reproduce la lógica de los proveedores Kotlin (mismos selectores) contra los
sitios reales. Por proveedor comprueba:

1. que el catálogo devuelve contenido,
2. que el buscador devuelve resultados **relevantes** para la consulta,
3. que la página 2 del buscador trae resultados distintos (paginación),
4. que la ficha se lee bien (título, año, póster, episodios),
5. que los enlaces resueltos devuelven **vídeo reproducible**:
   - **HLS**: el master debe traer variantes o una pista multimedia; se baja la
     variante, se exige que traiga segmentos y el primer segmento debe entregar
     bytes que no sean HTML (esto último evitó falsos positivos),
   - **MP4 directo** (hexload, mixdrop, mp4upload): medio directo con `Range`,
     comprobando tipo de contenido y tamaño mínimo.

El verificador **no se queda con el primer servidor que responde**: prueba
todos los mirrors y extractores de cada película (nupload, hgcloud, vidara,
embed69, ok.ru, streamwish, hosters de multiserver…) y da el título por bueno
cuando alguno entrega vídeo reproducible. Es el mismo criterio que usa la app.

```bash
node tools/verify.mjs              # todos
node tools/verify.mjs gnula        # solo uno
node tools/verify.mjs flixlatam animeonline
```

Detalles de red que evitan falsos negativos:

- `fetch` siempre con `AbortSignal.timeout(20000)` (la señal sigue viva
  durante la lectura del cuerpo).
- Reintentos: 2 por petición, 3 dentro de `checkPlaylist` cuando procede.
- Hosts que no contestan se memorizan (`unreachableHosts`) y el CDN de ok.ru
  tiene un aviso propio (`okRuCdnBlocked`): no se vuelve a esperar lo mismo en
  cada película del catálogo.
- El tiempo de espera total de una comprobación es de 10 minutos
  (`ProviderTest.kt`).

### Red bloqueada: `SKIP` no es `FAIL`

El runner de GitHub Actions y algunas redes domésticas **no llegan** a ciertos
sitios: Cloudflare responde con el reto gestionado o con *"you have been
blocked"*, algunos CDN cortan la conexión y otros no contestan nunca. Eso no
significa que el proveedor esté roto: significa que **desde aquí no se puede
comprobar**.

El verificador distingue los dos casos:

| Situación | Resultado |
|---|---|
| El sitio entrega el catálogo con contenido | se comprueba todo |
| El catálogo viene bloqueado (403/429/503, reto de Cloudflare, cuerpo vacío, conexión rechazada, timeout) | **SKIP** del proveedor con el motivo: *«el sitio no es accesible desde esta red»* |
| El catálogo llega normal pero **sin tarjetas** | **FAIL**: eso sí es un fallo del sitio o del selector |

Reglas para que el gate siga valiendo:

- Cada proveedor se omite **por separado**: un sitio caído no oculta a los
  demás.
- Si en la suite completa se omiten **más de un tercio** de los proveedores, el
  verificador **falla**: una red que no llega a casi nada no puede validar una
  publicación.
- En CI, cada omisión sale como `::warning::` en el log.
- El log de un test fallido imprime **toda la salida del verificador**, para
  que se vea qué comprobación falló y no solo el código de salida.

> El runner de GitHub **no puede** comprobar `flixcorn.net`: Cloudflare le
> bloquea la IP. Desde la red de trabajo sí se comprueba (24 tarjetas, HLS
> 1920×1080). El CI lo marca como omitido, no como roto.

### `ProviderTest.kt`

Cada módulo ejecuta el mismo test JVM: lanza `node tools/verify.mjs <puerto>`
con el proveedor del módulo y **falla la compilación** si el verificador
devuelve código distinto de cero. Mapeo en `build.gradle.kts`
(`verifierByModule`): 11 de los 14 módulos tienen verificador; HDFull
(requiere cuenta), DlnaCaster y TimeFix (utilidades) no.

### Red de seguridad del CI

- `validate-pr.yml` (obligatorio en cada PR): tests Gradle de los módulos
  modificados → suite funcional completa → compilación → manifiesto y hashes.
  Los pasos de red tienen reintentos (suite: 3 intentos; Gradle: 5 intentos).
- `build.yml` (tras el merge): repite todo y además **publica** en `builds`.

---

## 6. Publicación

```powershell
winget install --id GitHub.cli -e   # una sola vez
gh auth login

.\publicar.ps1 -Mensaje "fix(proveedores): corregir reproductor de PelisPlusHD"
```

`publicar.ps1` hace todo el recorrido y **no se salta ningún control**:

1. `tools/validar-local.ps1`:
   `node --check` de los scripts → suite funcional completa → `gradlew clean make
   makePluginsJson` → `prepare-build.mjs` → `validate-build.mjs` →
   `ProviderTest` de los 14 módulos → `git diff --check`.
   **Si algo falla, no se crea commit, no se sube nada.**
2. Commit con mensaje convencional en español (`tools/commit-message.mjs` lo
   deriva de los archivos modificados si no se pasa `-Mensaje`).
3. Push a una rama `automation/...`. **Nunca hay push directo a `master`.**
4. Abre el PR (o reutiliza el abierto) y **espera al check `validate`** emitido
   por GitHub Actions (`app_id=15368`). No hay *bootstrap* del check.
5. `tools/proteger-rama.ps1` aplica la protección de `master` **antes** de
   fusionar: exige PR, exige el check `validate`, prohíbe force-push, borrados y
   push directos.
6. Fusiona el PR (`--squash`), espera el `build.yml` y sincroniza `master`.

### Qué publica `build.yml`

1. Calcula la **versión**: `max(nº de ejecución, versión publicada + 1)`. La
   versión nunca retrocede, aunque la publicación anterior se hiciera a mano y
   el contador del workflow quedara desincronizado (`tools/next-version.mjs`).
   El número llega a Gradle por `PLUGIN_VERSION` (las variables `GITHUB_*` son
   reservadas y no se pueden sobreescribir de forma fiable).
2. Compila con esa versión común (así la app detecta la actualización sin
   tocar ningún `version` a mano).
3. `prepare-build.mjs` recalcula `fileHash` (SHA-256) y `fileSize` **desde los
   bytes finales**.
4. `validate-build.mjs` comprueba que el conjunto de `.cs3` coincide
   exactamente con el manifiesto, que los hashes y tamaños son correctos, que
   las URL identifican los bytes de forma segura y que `repo.json` es válido.
5. Se sube un **primer commit** a `builds` solo con los `.cs3` y un **segundo**
   con `plugins.json`/`repo.json` apuntando a ese commit
   (`tools/pin-build.mjs`). Las URL quedan **inmutables**:
   `raw.githubusercontent.com/…/<sha-de-40>/<Plugin>.cs3`.
6. Al final se **comprueba por HTTP** que cada URL pública devuelve
   exactamente el SHA-256 y el tamaño del manifiesto.

Motivo de las URL inmutables: si el manifiesto se cachea y los `.cs3` no (o al
revés), CloudStream acaba con *"Extension hash mismatch"* y falla la
instalación de todas las extensiones a la vez.

---

## 7. Problemas conocidos y bloqueos

| # | Tema | Estado | Qué hacer |
|---|---|---|---|
| 1 | **SoloLatino** responde *"App no autorizada"* en algunos WebView | Parcial | Se declara Chrome de forma coherente en UA y Client Hints. Falta validar en un dispositivo real qué combinación exacta lo supera. |
| 2 | Cloudflare bloquea el cliente HTTP de **SoloLatino** | Workaround | El proveedor usa WebView real; el verificador omite catálogo/búsqueda/ficha de ese sitio. |
| 3 | **HDFull** sin credenciales | Bloqueado | La validación de vídeo real necesita usuario y contraseña. |
| 4 | CDN de **ok.ru** no contesta desde la red de pruebas | Informativo | Se anota y se pasa al siguiente servidor; no invalida al proveedor. |
| 5 | Mirrors de **embed69** (`*.acek-cdn.com`) a veces fuera de servicio | Workaround | Fallback al siguiente mirror; en la app se ofrecen todas las fuentes. |
| 6 | API de **vidara** devuelve 429 | Resuelto | Reintentos con espera creciente + caché de playlists. |
| 7 | Verificación **en dispositivo** | Pendiente | En esta iteración no se ha usado emulador ni ADB (decisión del propietario). La hace quien instala la extensión. |
| 8 | **HLS directo** en hosters que solo dan MP4 | Documentado | Se acepta medio directo con `Range`; no se puede exigir HLS ahí. |
| 9 | Cloudflare bloquea la IP del **runner de GitHub** (`flixcorn.net` entre otros) | Workaround | El verificador omite el proveedor con el motivo; si se omite más de un tercio de los proveedores, la suite falla. |

---

## 8. Qué falta y qué sigue

### Pendiente inmediato

1. **Probar la última versión publicada en un dispositivo real**: añadir el repositorio
   `https://raw.githubusercontent.com/Anonimo-00/MiPlugin/builds/repo.json` en
   CloudStream → *Ajustes → Extensiones → Añadir repositorio*, instalar las 14
   extensiones y comprobar catálogo, búsqueda, ficha y reproducción de al menos
   un título por proveedor. Revisar `logcat` en busca de `ApiError`,
   `DigestException`, `Mismatched digest` o `No se obtuvo ningun enlace`.
2. **Cerrar el punto 1 de la tabla de bloqueos**: encontrar la combinación
   UA/Client Hints que hace que SoloLatino deje de responder *"App no
   autorizada"*.
3. **Validar HDFull** con credenciales de prueba.

### Backlog técnico

- Convertir la reproducción de **Latanime** a HLS cuando el hoster lo ofrezca
  (hoy se sirve MP4 directo, que funciona).
- Añadir **múltiples mirrors de vidara** como lista configurable, no fija en el
  código.
- Revisar periódicamente los extractores upstream de CloudStream (Voe,
  StreamWish, MixDrop, Mp4Upload, Hexload, Uqload, VidHidePro, Vidara,
  OkRu) para que `PackedPlayer` siga siendo solo la **reserva**.
- Considerar una caché local de `SmartSearch` (TMDB) para no repetir llamadas
  en cada búsqueda.
- Posible proveedor nuevo: revisar los sitios descartados de la tabla de la
  sección 9 por si han cambiado de motor.

### Sitios ya revisados (no añadir sin comprobar)

| Sitio | Estado |
|---|---|
| `pelisplushd.mx` | Hecho: el sitio real es `pelisplushd1.ws` |
| `wnv5.gnula.cc` | Hecho: el sitio real es `gnula.la`; el `.cc` está bloqueado por Cloudflare |
| `ww4.animeonline.ninja` | Hecho: el sitio real es `www.veranime.ninja`; el `.ninja` viejo no resuelve |
| `hdfull.to` | Hecho como `HdfullProvider`: el dominio real es `hdfull.org` |
| `hackstore2.com` | Descartado: es un sitio de descargas, sin reproductor |
| `cinemultimediaflix.com` | Descartado: solo enlaces de descarga (GoFile, MediaFire, Drive), sin m3u8 |
| `animejara.com` | Descartado: todo el sitio y su CDN `hj.animejara.com` están detrás del reto de Cloudflare |

---

## 9. Reglas del proyecto

Estas reglas son **invariables**. Si hay que romper alguna, se cambia aquí
primero y se explica en el commit.

1. **Nada llega a `master` sin pasar el gate local, el CI y los checks.**
   `publicar.ps1` es la única puerta: valida, publica la rama, abre el PR,
   espera el check `validate`, protege la rama y fusiona.
2. **Nunca push directo a `master`.** Todo cambio sale por PR.
3. **La rama principal se protege antes de fusionar** y exige el check
   `validate` emitido por GitHub Actions (`app_id=15368`), además de PR.
4. **El versionado es global y automático** (`GITHUB_RUN_NUMBER`). No se edita
   `version` a mano ni se suben `.cs3` a mano.
5. **El manifiesto se genera desde los bytes finales**: `fileHash`, `fileSize` y
   URL se calculan después de compilar, nunca se editan a mano.
6. **Los `.cs3` se publican con URL inmutable** a un commit de `builds`.
7. **Un fallo de red no es un fallo del proveedor**: el verificador y la app
   prueban todos los servidores disponibles.
8. **Los cambios locales no se publican**: `cs-player.png`,
   `tools/emulator.ps1` y los ficheros de pruebas locales están en
   `.gitignore`. Los cambios de `TimeFixPlugin` se conservan.
9. **Mensajes de commit convencionales en español**:
   `fix(proveedores): …`, `feat(proveedores): …`, `chore(ci): …`,
   `docs: …`. El cuerpo explica el *porqué*.
10. **El verificador es la especificación**: si un proveedor cambia, se
    actualiza `tools/verify.mjs` en el mismo commit, para que CI detecte la
    regresión.
11. **No se usa emulador para la verificación** (decisión del propietario): la
    comprobación en dispositivo se hace manualmente sobre la versión publicada.

---

## 10. Detalles de compatibilidad con CloudStream

- **Búsqueda paginada** (`search(query, page)`): la app la usa para el botón
  "expandir" de la vista de búsqueda. Implementada en los sitios que paginan
  (sololatino, pelisplushd, gnula, cinecalidad, serieslan, ver.gnula.one,
  verpeliculasultra).
- **Búsqueda rápida** (`hasQuickSearch` + `quickSearch`): activa el panel de
  búsqueda rápida de CloudStream.
- **Búsqueda con títulos alternativos** (`shared/SearchHelper.kt`): los sitios
  latinos guardan el título local y el original por separado, y casi ningún
  buscador indexa los dos (en gnula, *"finding nemo"* da 0 resultados aunque
  *"Buscando a Nemo"* está en el catálogo). `smartSearch`:
  1. normaliza acentos, puntuación y artículos para comparar,
  2. prueba variantes de la consulta si la búsqueda directa es pobre,
  3. consulta TMDB (con la key pública que ya distribuye CloudStream) para
     obtener el título en español y el original, y busca también por ellos,
  4. recuerda los alias vistos durante la sesión (incluido el `original_title`
     de la API de gnula/cinecalidad),
  5. fusiona, quita duplicados y ordena por relevancia.
  `quickSearch` usa una versión ligera (sin TMDB) porque la app la llama
  mientras se escribe.
- **Iconos verificados**: todos los `iconUrl` devuelven imagen.

---

## 11. HDFull: usuario y contraseña

`HdfullProvider` es el único que necesita cuenta (el sitio es privado). Tras
instalarlo, abre los **ajustes de la extensión** (el icono de tuerca que
CloudStream muestra junto al proveedor) y escribe el **usuario** y la
**contraseña** de hdfull. La extensión inicia sesión, guarda la cookie
`PHPSESSID` en las preferencias y la reutiliza; si caduca, vuelve a entrar con
las credenciales guardadas. Sin credenciales, el proveedor muestra el mismo
diálogo al buscar o abrir el catálogo.

---

## 12. Compilar localmente

Requiere JDK 17 y el SDK de Android (compila con `compileSdk 35`).

```powershell
# control de calidad completo (lo que bloquea la publicación)
.\tools\validar-local.ps1

# solo compilar
.\gradlew.bat make makePluginsJson
```

```sh
./gradlew make makePluginsJson   # Linux / macOS
```

La salida queda en `<Módulo>/build/<Módulo>.cs3` y `build/plugins.json`.

---

## 13. Nota final

La versión ya no se edita a mano: `build.gradle.kts` la toma de
`GITHUB_RUN_NUMBER`, así que cada publicación de `build.yml` genera un número
nuevo para todos los módulos y la app detecta la actualización. El workflow
independiente de validación de PR no consume ese contador.
