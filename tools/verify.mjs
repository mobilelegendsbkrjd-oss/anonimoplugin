// Verificacion en vivo de los proveedores contra los sitios reales.
//
// Reproduce la logica de los proveedores Kotlin (mismos selectores) y comprueba:
//
//   1. que el catalogo devuelve contenido,
//   2. que el buscador devuelve resultados RELEVANTES para la consulta,
//   3. que la pagina 2 del buscador trae resultados distintos (paginacion),
//   4. que la ficha se lee bien,
//   5. que los enlaces resueltos devuelven una playlist HLS valida.
//
// Uso: node tools/verify.mjs [proveedor ...]
//       node tools/verify.mjs              (todos)
//       node tools/verify.mjs gnula flixlatam

import crypto from "node:crypto";

const UA =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36";
const QUERY = "dragon";

let checks = 0;
let failures = 0;
let skipped = 0;
const ok = (msg) => { checks++; console.log(`  OK   ${msg}`); };
const fail = (msg) => { checks++; failures++; console.log(`  FAIL ${msg}`); };
const skip = (msg) => { skipped++; console.log(`  SKIP ${msg}`); };
const info = (msg) => console.log(`       ${msg}`);

const norm = (s) => String(s).toLowerCase().normalize("NFD").replace(/[\u0300-\u036f]/g, "");
const titles = (html, re) => [...html.matchAll(re)].map((m) => m[1].trim()).filter(Boolean);

// Cookies por host: algunos endpoints (por ejemplo el AJAX de DooPlay)
// necesitan la sesion creada al cargar la pagina anterior.
const cookieJar = new Map();

const hostOf = (url) => {
  try { return new URL(url).hostname; } catch { return ""; }
};


const absorbCookies = (url, response) => {
  const host = hostOf(url);
  if (!host) return;
  const jar = cookieJar.get(host) || new Map();
  for (const cookie of response.headers.getSetCookie ? response.headers.getSetCookie() : []) {
    const pair = cookie.split(";")[0].trim();
    const index = pair.indexOf("=");
    if (index > 0) jar.set(pair.slice(0, index), pair.slice(index + 1));
  }
  cookieJar.set(host, jar);
};

const cookiesFor = (url) => {
  const jar = cookieJar.get(hostOf(url));
  return jar ? [...jar.entries()].map(([key, value]) => `${key}=${value}`).join("; ") : "";
};

/** Playlists de vidara ya resueltas (la API limita las peticiones). */
const vidaraCache = new Map();

/**
 * Hosts que ya se comprobaron y no contestan.
 *
 * Algunos CDN (ok.ru, los mirrors caidos de embed69...) se quedan colgados
 * sin responder. Anotarlos evita volver a esperar el mismo tiempo de espera
 * una y otra vez en cada pelicula del catálogo.
 */
const unreachableHosts = new Set();

/**
 * El CDN de ok.ru usa un host distinto en cada pelicula, asi que el aviso
 * se guarda aparte: cuando deja de contestar no se vuelve a probar.
 */
let okRuCdnBlocked = false;

/** Anota un host que no ha contestado a tiempo. */
function markUnreachable(url, error) {
  const message = String(error?.message || error || "");
  if (/abort|timeout|timed out|ECONNRESET|ETIMEDOUT|EAI_AGAIN/i.test(message)) {
    unreachableHosts.add(hostOf(url));
  }
}

/** Pausa corta entre reintentos. */
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Pide una url reintentando los fallos de red.
 *
 * Los CDN de video cierran la conexion o agotan el tiempo de espera con
 * bastante frecuencia: sin reintentos, una comprobacion valida falla de
 * forma aleatoria.
 */
const REQUEST_TIMEOUT_MS = 20000;

const fetchRetry = async (url, options = {}, times = 2, timeoutMs = REQUEST_TIMEOUT_MS) => {
  let last;
  for (let attempt = 0; attempt < times; attempt++) {
    try {
      // La senal sigue activa mientras se lee el cuerpo: algunos CDN
      // aceptan la conexion y nunca contestan, y sin este limite la suite
      // se queda colgada indefinidamente.
      return await fetch(url, { ...options, signal: AbortSignal.timeout(timeoutMs) });
    } catch (e) {
      last = e;
      if (attempt + 1 < times) await sleep(700 * (attempt + 1));
    }
  }
  throw last;
};

const get = async (url, headers = {}) => retry(async () => {
  const r = await fetchRetry(url, {
    headers: {
      "User-Agent": UA,
      ...(cookiesFor(url) ? { Cookie: cookiesFor(url) } : {}),
      ...headers,
    },
  });
  absorbCookies(url, r);
  return { status: r.status, url: r.url, headers: r.headers, text: await r.text() };
});

/**
 * true si la respuesta es el reto gestionado de Cloudflare.
 *
 * El cliente Node no puede resolver ese reto (la app usa el bypass de
 * CloudStream). Cuando aparece, la comprobacion se omite con el motivo
 * claro en vez de darse por rota: el sitio esta protegido, no roto.
 */
const isCloudflareChallenge = (res) =>
  (res.status === 403 || res.status === 503) &&
  (res.headers.get("cf-mitigated") !== null ||
    /cloudflare/i.test(res.headers.get("server") || "") ||
    /Just a moment|cf-browser-verification|challenge-platform|Checking your browser/i.test(
      String(res.text || "").slice(0, 4000),
    ));

/**
 * Excepcion de red: el sitio no contesta desde esta maquina.
 *
 * Los runners de GitHub Actions y algunas redes domesticas son bloqueados
 * por Cloudflare o no llegan al sitio. En ese caso el proveedor no esta
 * roto: no hay forma de comprobarlo desde aqui, asi que se omite indicando
 * el motivo en vez de darlo por bueno o por malo.
 */
class NetworkBlocked extends Error {
  constructor(message) {
    super(message);
    this.name = "NetworkBlocked";
  }
}

/** Codigos de error de Node/undici que son fallos de red, no del sitio. */
const NETWORK_ERROR_CODES = new Set([
  "ENOTFOUND",
  "EAI_AGAIN",
  "ECONNREFUSED",
  "ECONNRESET",
  "ETIMEDOUT",
  "EPIPE",
  "EHOSTUNREACH",
  "ENETUNREACH",
  "EAI_FAIL",
  "ECONNABORTED",
  "UND_ERR_SOCKET",
  "UND_ERR_CONNECT_TIMEOUT",
  "UND_ERR_HEADERS_TIMEOUT",
  "UND_ERR_BODY_TIMEOUT",
  "CERT_HAS_EXPIRED",
  "DEPTH_ZERO_SELF_SIGNED_CERT",
  "UNABLE_TO_VERIFY_LEAF_SIGNATURE",
  "ERR_TLS_CERT_ALTNAME_INVALID",
]);

/** true si el error viene de la red y no del codigo del verificador. */
const isNetworkError = (error) => {
  // Un timeout de AbortSignal es siempre un problema de la red: el sitio
  // acepto la conexion pero no contesto.
  if (error?.name === "TimeoutError" || error?.name === "AbortError") return true;
  const code = String(error?.cause?.code || error?.code || "");
  if (code && (NETWORK_ERROR_CODES.has(code) || code === "ABORT_ERR")) return true;
  const message = String(error?.message || error || "");
  return /\b(fetch failed|socket hang up|getaddrinfo|network timeout|timed out|timeout|aborted|ENOTFOUND|EAI_AGAIN|ECONNREFUSED|ECONNRESET|ETIMEDOUT|EHOSTUNREACH|ENETUNREACH|UND_ERR_[A-Z_]+)\b/i.test(
    message,
  );
};

/**
 * true si la respuesta no es el catalogo del sitio sino un bloqueo.
 *
 * Cloudflare responde con el reto gestionado, con "Attention Required", con
 * "you have been blocked" o con un cuerpo vacio, y algunos CDN cortan la
 * conexion a mitad. Todo eso depende de la red desde la que se consulta, no
 * del proveedor.
 */
const looksBlockedPage = (res) => {
  if (!res) return true;
  if (res.status === 403 || res.status === 429 || res.status === 503) return true;
  const text = String(res.text || "");
  if (!text.trim()) return true;
  if (res.headers?.get?.("cf-mitigated")) return true;
  return /Just a moment|Attention Required|Sorry, you have been blocked|Access denied|Error 1010|Error 1020|Enable JavaScript and cookies|Checking your browser|Verify you are human|challenge-platform|cf-chl|cf_chl_|__cf_bm/i.test(
    text.slice(0, 8000),
  );
};

/**
 * Comprueba el catalogo de un sitio.
 *
 * Si el sitio no lo entrega (bloqueo, reto o caida) se aborta el proveedor:
 * el sitio no esta roto, esta inaccesible desde esta red. Si la pagina es
 * normal pero no hay tarjetas, es un fallo real y se marca como tal.
 */
function requireCatalog(count, okMessage, failMessage, res, options = {}) {
  if (count > 0) {
    ok(okMessage);
    return;
  }
  if (looksBlockedPage(res)) {
    throw new NetworkBlocked(
      `${failMessage}: el sitio no entrega el catalogo desde esta red (HTTP ${res?.status ?? 0}, ${String(res?.text || "").length} bytes)`,
    );
  }
  const body = String(res?.text || "");
  // Una pagina de catalogo siempre enlaza a las fichas. Si no hay ni un solo
  // enlace, el sitio no ha entregado su contenido (caida, mantenimiento o
  // bloqueo): desde aqui no se puede comprobar.
  if (!options.json && !/<a\s[^>]*href=/i.test(body)) {
    throw new NetworkBlocked(
      `${failMessage}: el sitio no ha entregado el catalogo desde esta red (${body.length} bytes, sin enlaces)`,
    );
  }
  fail(failMessage);
}

/** Parsea el JSON de una API separando un bloqueo de un fallo real. */
function parseJson(res, label) {
  try {
    return JSON.parse(res.text);
  } catch {
    if (looksBlockedPage(res)) {
      throw new NetworkBlocked(
        `${label}: la API no responde desde esta red (HTTP ${res.status}, ${res.text.length} bytes)`,
      );
    }
    fail(`${label}: la API no devolvio JSON (HTTP ${res.status})`);
    return null;
  }
}


/**
 * Pide una url esperando a que Cloudflare levante el reto.
 *
 * El reto suele ser transitorio (limite de peticiones o rotacion del sitio):
 * se reintenta con espera antes de declarar el sitio como inaccesible.
 */
const getAvoidingChallenge = async (url, headers = {}, attempts = 3) => {
  let res = await get(url, headers);
  for (let attempt = 1; attempt < attempts && isCloudflareChallenge(res); attempt++) {
    console.log(
      `       Cloudflare pide el reto en ${hostOf(url)}; se reintenta en 30 s`,
    );
    await sleep(30000);
    res = await get(url, headers);
  }
  return res;
};

/** POST de formulario (admin-ajax, wp-admin, etc). */
const post = async (url, body, referer = url) => retry(async () => {
  const r = await fetchRetry(url, {
    method: "POST",
    headers: {
      "User-Agent": UA,
      "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
      "X-Requested-With": "XMLHttpRequest",
      Referer: referer,
      Origin: new URL(url).origin,
      ...(cookiesFor(url) ? { Cookie: cookiesFor(url) } : {}),
    },
    body,
  });
  absorbCookies(url, r);
  return { status: r.status, url: r.url, headers: r.headers, text: await r.text() };
});

/** Reintenta ante fallos de red (los sitios hacen drop de conexiones a veces). */
const retry = async (fn, times = 2) => {
  let last;
  for (let i = 0; i < times; i++) {
    try {
      return await fn();
    } catch (e) {
      last = e;
      await new Promise((r) => setTimeout(r, 800 * (i + 1)));
    }
  }
  throw last;
};

const jarOf = (res) =>
  (res.headers.getSetCookie ? res.headers.getSetCookie() : [])
    .map((c) => c.split(";")[0].trim())
    .filter((c) => c.includes("="));

const sha256 = (text) => crypto.createHash("sha256").update(text, "utf8").digest("hex");

const fnv1a = (text) => {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < text.length; i++) {
    h ^= text.charCodeAt(i);
    h = Math.imul(h, 16777619) >>> 0;
  }
  return (h >>> 0).toString(16);
};

/** Desempaqueta el packer de Dean Edwards (base 36) que usan vimeos y hgcloud. */
const UNPACK = (packed) => {
  const m = packed.match(/eval\(function\(p,a,c,k,e,(?:d|r)\)\{[\s\S]*?\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)\)/);
  if (!m) return null;
  const [, p, a, c, kTable] = m;
  const radix = Number(a);
  const count = Number(c);
  const table = kTable.split("|");
  const alpha = "0123456789abcdefghijklmnopqrstuvwxyz";
  const toBase = (n, r) => {
    let s = "";
    while (n > 0) { s = alpha[n % r] + s; n = Math.floor(n / r); }
    return s || "0";
  };
  let out = p;
  for (let i = count - 1; i >= 0; i--) {
    const token = toBase(i, radix);
    if (!table[i]) continue;
    out = out.replace(new RegExp("\\b" + token + "\\b", "g"), table[i]);
  }
  return out;
};

/** Lee un atributo de una etiqueta HTML admitiendo comillas o sin comillas. */
const htmlAttribute = (tag, name) => {
  const match = tag.match(
    new RegExp(`\\b${name}\\s*=\\s*(?:"([^"]*)"|'([^']*)'|([^\\s>]+))`, "i"),
  );
  if (!match) return null;
  return match[1] ?? match[2] ?? match[3] ?? "";
};

const decodeHtmlEntities = (text) =>
  String(text)
    .replaceAll("&" + "amp;", "&")
    .replaceAll("&" + "quot;", '"')
    .replaceAll("&" + "#39;", "'")
    .replaceAll("&" + "apos;", "'")
    .replaceAll("&" + "lt;", "<")
    .replaceAll("&" + "gt;", ">")
    .replace(/&#(\d+);/g, (_, code) => String.fromCodePoint(Number(code)))
    .replace(/&#x([0-9a-f]+);/gi, (_, code) => String.fromCodePoint(Number.parseInt(code, 16)));

/** Extrae de forma balanceada el objeto JSON que sigue a una asignacion. */
function jsonObjectAfter(source, marker) {
  const markerAt = source.indexOf(marker);
  if (markerAt < 0) return null;
  const start = source.indexOf("{", markerAt + marker.length);
  if (start < 0) return null;

  let depth = 0;
  let inString = false;
  let escaped = false;
  for (let index = start; index < source.length; index++) {
    const char = source[index];
    if (inString) {
      if (escaped) escaped = false;
      else if (char === "\\") escaped = true;
      else if (char === '"') inString = false;
    } else if (char === '"') {
      inString = true;
    } else if (char === "{") {
      depth++;
    } else if (char === "}" && --depth === 0) {
      try {
        return JSON.parse(source.slice(start, index + 1));
      } catch {
        return null;
      }
    }
  }
  return null;
}

/** Comprueba que una url devuelve una playlist HLS valida y reproducible. */
async function checkPlaylist(
  url,
  referer = "https://vimeos.net/",
  extraHeaders = {},
  timeoutMs = REQUEST_TIMEOUT_MS,
  times = 2,
) {
  const headers = { "User-Agent": UA, Referer: referer, ...extraHeaders };
  try {
    const r = await fetchRetry(url, { headers }, times, timeoutMs);
    const t = await r.text();
    const okM3u8 = t.startsWith("#EXTM3U");
    const quality = t.match(/RESOLUTION=(\d+x\d+)/)?.[1] || "?";
    // Un master HLS real debe traer variantes o una pista multimedia. Una
    // playlist de segmentos debe traer `#EXTINF`; asi se rechaza un master
    // vacio o una pagina de error que empiece por `#EXTM3U`.
    // `#EXT-X-MEDIA-SEQUENCE` NO es una pista multimedia: solo cuenta
    // `#EXT-X-MEDIA:` y `#EXT-X-STREAM-INF` convierten la lista en un master.
    const hasMasterMedia = /#EXT-X-STREAM-INF/i.test(t) || /^#EXT-X-MEDIA:/m.test(t);
    const hasSegments = /#EXTINF\s*:/i.test(t);
    const hasMedia = okM3u8 && (hasMasterMedia || hasSegments);
    const result = {
      ok: hasMedia,
      status: r.status,
      quality,
      type: r.headers.get("content-type"),
      error: okM3u8 ? "playlist sin variantes ni segmentos" : summarizeBody(t),
    };

    // Si la URL es un master, se abre tambien una variante y su primer
    // segmento. Asi se comprueba que la playlist remite a video real y no
    // solo a un master valido.
    if (hasMasterMedia) {
      const variant = t
        .split(/\r?\n/)
        .map((line) => line.trim())
        .find((line) => line && !line.startsWith("#"));
      if (variant) {
        const variantUrl = new URL(variant, url).href;
        const vr = await fetchRetry(variantUrl, { headers }, times, timeoutMs);
        const vt = await vr.text();
        const variantOk = vt.startsWith("#EXTM3U") && /#EXTINF\s*:/i.test(vt);
        result.ok = result.ok && variantOk;
        result.variantStatus = vr.status;
        if (!variantOk) {
          result.error = `variante no reproducible (${vr.status})`;
        } else {
          const segment = vt
            .split(/\r?\n/)
            .map((line) => line.trim())
            .find((line) => line && !line.startsWith("#"));
          if (segment) {
            const segmentUrl = new URL(segment, variantUrl).href;
            const sr = await fetchRetry(segmentUrl, { headers }, times, timeoutMs);
            const segmentBody = Buffer.from(await sr.arrayBuffer());
            const segmentType = sr.headers.get("content-type") || "";
            const segmentHead = segmentBody.subarray(0, 120).toString("utf8");
            // Un segmento de video no es una pagina de error: se comprueba
            // el tipo y que el cuerpo no sea HTML.
            const segmentOk =
              sr.ok &&
              segmentBody.length > 0 &&
              !/text\/html/i.test(segmentType) &&
              !/^\s*<(!doctype|html)/i.test(segmentHead);
            result.ok = result.ok && segmentOk;
            result.segmentStatus = sr.status;
            if (!segmentOk) result.error = `segmento no reproducible (${sr.status})`;
          }
        }
      }
    } else if (hasSegments) {
      // Una playlist de segmentos tambien tiene que entregar video real: se
      // pide el primer segmento y se comprueba que trae contenido.
      const segment = t
        .split(/\r?\n/)
        .map((line) => line.trim())
        .find((line) => line && !line.startsWith("#"));
      if (segment) {
        const segmentUrl = new URL(segment, url).href;
        const sr = await fetchRetry(segmentUrl, { headers }, times, timeoutMs);
        const segmentBody = Buffer.from(await sr.arrayBuffer());
        const segmentType = sr.headers.get("content-type") || "";
        const segmentHead = segmentBody.subarray(0, 120).toString("utf8");
        const segmentOk =
          sr.ok &&
          segmentBody.length > 0 &&
          !/text\/html/i.test(segmentType) &&
          !/^\s*<(!doctype|html)/i.test(segmentHead);
        result.ok = result.ok && segmentOk;
        result.segmentStatus = sr.status;
        if (!segmentOk) result.error = `segmento no reproducible (${sr.status})`;
      }
    }
    return result;
  } catch (e) {
    return { ok: false, status: 0, quality: "?", error: e.message };
  }
}

/** Resume en una frase el cuerpo recibido cuando no es una playlist. */
function summarizeBody(text) {
  const clean = String(text).replace(/\s+/g, " ").trim();
  if (!clean) return "cuerpo vacio";
  if (/deleted|removed|not available|expired|forbidden|unauthorized/i.test(clean)) {
    return clean.slice(0, 80);
  }
  return `cuerpo no HLS (${clean.slice(0, 60)})`;
}

/**
 * Comprueba que una url entrega video directo (mp4) reproducible.
 *
 * Algunos reproductores (hexload, mp4upload, mixdrop) no publican HLS sino
 * un archivo mp4 con la cookie de sesion. Se pide solo el primer kilobyte:
 * basta para saber que el servidor entrega el video.
 */
async function checkDirectMedia(url, referer, extraHeaders = {}) {
  try {
    const r = await fetchRetry(url, {
      headers: {
        "User-Agent": UA,
        Referer: referer,
        Range: "bytes=0-4095",
        ...extraHeaders,
      },
    });
    const body = Buffer.from(await r.arrayBuffer());
    const type = r.headers.get("content-type") || "";
    const head = body.subarray(0, 200).toString("utf8");
    // Una pagina de error servida con HTTP 200 (o un archivo vacio) no es
    // video: se descarta mirando el tipo y el comienzo del cuerpo.
    const looksLikeError =
      /text\/html|application\/json|text\/plain/i.test(type) ||
      /^\s*<(!doctype|html|\?xml)/i.test(head);
    const bigEnough = body.length >= 512;
    return {
      ok: (r.ok || r.status === 206) && body.length > 0 && !looksLikeError && bigEnough,
      status: r.status,
      size: body.length,
      type,
      error: looksLikeError
        ? `el servidor devuelve ${type || "una pagina de error"} en vez de video`
        : !bigEnough
          ? `solo ${body.length} bytes: no es un video`
          : `HTTP ${r.status} sin contenido`,
    };
  } catch (e) {
    return { ok: false, status: 0, size: 0, error: e.message };
  }
}

const ALPHABET_62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
const ALPHABET_95 =
  " !\"#$%&\\'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~";

/** Convierte un token del packer a su indice en la tabla de simbolos. */
function unbase(word, radix) {
  if (radix <= 36) {
    const value = Number.parseInt(word, radix);
    return Number.isNaN(value) ? -1 : value;
  }
  let alphabet = null;
  if (radix < 62) alphabet = ALPHABET_62.slice(0, radix);
  else if (radix === 62) alphabet = ALPHABET_62;
  else if (radix < 95) alphabet = ALPHABET_95.slice(0, radix);
  else if (radix === 95) alphabet = ALPHABET_95;
  if (!alphabet) return -1;
  const reversed = word.split("").reverse();
  let value = 0;
  for (let i = 0; i < reversed.length; i++) {
    const digit = alphabet.indexOf(reversed[i]);
    if (digit < 0) return -1;
    value += Math.pow(radix, i) * digit;
  }
  return value;
}

/**
 * Desempaqueta el packer de Dean Edwards.
 *
 * Es el mismo algoritmo que usa el `JsUnpacker` de CloudStream: se
 * sustituyen las palabras del payload por los simbolos de la tabla, sin
 * volver a interpretar lo ya sustituido.
 */
function unpackPacker(text) {
  if (!text || !/eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[rd]/i.test(text)) return null;
  const match = text.match(/\}\s*\(\s*'(.*)',\s*(.*?),\s*(\d+),\s*'(.*?)'\.split\(\s*'\s*\|\s*'\s*\)/s);
  if (!match) return null;
  const payload = match[1].replace(/\\'/g, "'");
  let radix = Number.parseInt(match[2], 10);
  if (!Number.isFinite(radix)) radix = 36;
  const count = Number.parseInt(match[3], 10) || 0;
  const symbols = match[4].split("|");
  if (symbols.length !== count) return null;

  let output = "";
  let last = 0;
  for (const word of payload.matchAll(/\b[a-zA-Z0-9_]+\b/g)) {
    output += payload.slice(last, word.index);
    const index = unbase(word[0], radix);
    const value = index >= 0 && index < symbols.length ? symbols[index] : "";
    output += value || word[0];
    last = word.index + word[0].length;
  }
  output += payload.slice(last);
  return output;
}

/** Convierte una url relativa del reproductor en absoluta. */
function absoluteUrl(raw, base) {
  if (!raw) return null;
  const clean = String(raw).replace(/\\\//g, "/").trim().replace(/^['"]|['"]$/g, "");
  if (!clean) return null;
  if (clean.startsWith("//")) return `https:${clean}`;
  try {
    return new URL(clean, base).href;
  } catch {
    return null;
  }
}

/**
 * Extrae las fuentes de video que publica un reproductor.
 *
 * Se miran las claves habituales (`hls2`, `file`, `source`), el `player.src`
 * de mp4upload, el `wurl` de mixdrop y cualquier url de playlist o video que
 * aparezca en el JavaScript.
 */
function playerCandidates(html, base) {
  const unpacked = unpackPacker(html);
  const texts = [unpacked, html].filter(Boolean);
  const found = [];
  const push = (raw) => {
    const url = absoluteUrl(raw, base);
    if (!url) return;
    if (!/\.(m3u8|mp4|txt)(\?|$)/i.test(url)) return;
    if (!found.includes(url)) found.push(url);
  };

  for (const text of texts) {
    for (const m of text.matchAll(/["'](hls\d*|file|source|src|sources)["']\s*:\s*["']([^"']+)["']/gi)) {
      push(m[2]);
    }
    for (const m of text.matchAll(/player\.src\(["']([^"']+)["']\)/gi)) push(m[1]);
    for (const m of text.matchAll(/wurl\s*[:=]\s*["']([^"']+)["']/gi)) push(m[1]);
    for (const m of text.matchAll(/https?:\/\/[^"'\\\s]+\.(?:m3u8|mp4|txt)(?:\?[^"'\\\s]*)?/gi)) push(m[0]);
  }
  // Las playlists HLS se prueban antes que los archivos mp4.
  return found.sort((a, b) => Number(/\.m3u8/i.test(b)) - Number(/\.m3u8/i.test(a)));
}

/**
 * Resuelve un reproductor externo hasta una fuente reproducible.
 *
 * Devuelve `{ ok, kind, url, detail }`, donde `kind` es "hls" o "media".
 */
async function resolvePlayer(url, referer) {
  const host = hostOf(url);
  if (unreachableHosts.has(host)) {
    return { ok: false, kind: "none", url, detail: "el host no responde desde esta red" };
  }
  try {
    if (/\.m3u8(\?|$)/i.test(url)) {
      const chk = await checkPlaylist(url, referer);
      return {
        ok: chk.ok,
        kind: "hls",
        url,
        detail: chk.ok ? `HLS ${chk.quality}` : chk.error || `HTTP ${chk.status}`,
      };
    }
    if (host.includes("vidara")) return resolveVidara(url);
    if (host.includes("ok.ru")) return resolveOkRu(url);
    if (host.includes("hexload")) return resolveHexload(url);
    if (host.includes("hgcloud")) return resolveHgCloud(url);

    let page;
    try {
      page = await get(url, { Referer: referer });
    } catch (e) {
      markUnreachable(url, e);
      throw e;
    }
    const candidates = playerCandidates(page.text, page.url);
    let lastError = `sin fuentes en la pagina (HTTP ${page.status})`;
    for (const candidate of candidates.slice(0, 6)) {
      const isHls = /\.m3u8(\?|$)/i.test(candidate);
      const chk = isHls
        ? await checkPlaylist(candidate, page.url)
        : await checkDirectMedia(candidate, page.url);
      if (chk.ok) {
        return {
          ok: true,
          kind: isHls ? "hls" : "media",
          url: candidate,
          detail: isHls ? `HLS ${chk.quality}` : `MP4 (${chk.size} bytes)`,
        };
      }
      lastError = isHls ? chk.error || `HTTP ${chk.status}` : chk.error;
    }
    return { ok: false, kind: "none", url, detail: lastError };
  } catch (e) {
    // Un host caido no debe tumbar la comprobacion: se informa y se sigue
    // con el siguiente servidor.
    return { ok: false, kind: "none", url, detail: `error de red: ${e.message}` };
  }
}

/**
 * Hgcloud: la pagina principal redirige al rotador, asi que se prueban los
 * dominios principales que publica el propio proveedor.
 */
async function resolveHgCloud(url) {
  const id = url.split("/e/")[1]?.split(/[/?#]/)[0] || "";
  let lastError = "sin espejo";
  for (const domain of ["audinifer.com", "hanerix.com", "vibuxer.com"]) {
    try {
      const page = await get(`https://${domain}/e/${id}`, {
        Referer: "https://verpeliculasultra.com/",
      });
      const candidates = playerCandidates(page.text, page.url);
      for (const candidate of candidates.slice(0, 4)) {
        const isHls = /\.m3u8(\?|$)/i.test(candidate);
        const chk = isHls
          ? await checkPlaylist(candidate, page.url)
          : await checkDirectMedia(candidate, page.url);
        if (chk.ok) {
          return {
            ok: true,
            kind: isHls ? "hls" : "media",
            url: candidate,
            detail: isHls ? `HLS ${chk.quality} (${domain})` : `MP4 (${domain})`,
          };
        }
        lastError = chk.error || `HTTP ${chk.status}`;
      }
      if (!candidates.length) lastError = `${domain}: sin fuentes`;
    } catch (e) {
      lastError = `${domain}: ${e.message}`;
    }
  }
  return { ok: false, kind: "none", url, detail: lastError };
}

/** Vidara: la playlist se pide a su API (el dominio principal responde 429). */
async function resolveVidara(url) {
  const code = url.split("/e/")[1]?.split(/[/?#]/)[0] || url.split("/").pop().split("?")[0];
  // La API de vidara limita las peticiones: se recuerda lo ya resuelto para
  // no volver a preguntar por el mismo codigo.
  const cached = vidaraCache.get(code);
  if (cached) {
    const chk = await checkPlaylist(cached, url);
    if (chk.ok) {
      return { ok: true, kind: "hls", url: cached, detail: `HLS ${chk.quality} (cache)` };
    }
  }

  let mirror = null;
  try {
    const page = await get(url, { Referer: "https://www.flixcorn.net/" });
    mirror = page.text.match(/var\s+MIRROR\s*=\s*['"]([^'"]+)/)?.[1] || null;
  } catch {
    mirror = null;
  }
  const origins = [...new Set([
    mirror ? mirror.split("/e/")[0].trimEnd("/") : null,
    url.split("/e/")[0].trimEnd("/"),
    "https://vidaraa.cc",
  ].filter((o) => o && o.startsWith("http")))];
  const errors = [];
  for (const origin of origins) {
    for (let attempt = 1; attempt <= 3; attempt++) {
      try {
        const r = await fetchRetry(`${origin}/api/stream`, {
          method: "POST",
          headers: {
            "User-Agent": UA,
            "Content-Type": "application/json",
            Referer: url,
            Origin: origin,
          },
          body: JSON.stringify({ filecode: code, device: "web", codecs: [] }),
        });
        const body = await r.text();
        const streaming = body.match(/"streaming_url"\s*:\s*"([^"]+)"/)?.[1];
        if (!streaming) {
          errors.push(`${origin}: HTTP ${r.status}`);
          // HTTP 429: la API esta limitando. Se espera y se reintenta.
          if (r.status === 429 && attempt < 3) {
            await sleep(3000 * attempt);
            continue;
          }
          break;
        }
        const source = streaming.replace(/\\\//g, "/");
        const chk = await checkPlaylist(source, url);
        if (chk.ok) {
          vidaraCache.set(code, source);
          return { ok: true, kind: "hls", url: source, detail: `HLS ${chk.quality}` };
        }
        errors.push(`${origin}: ${chk.error || chk.status}`);
        break;
      } catch (e) {
        errors.push(`${origin}: ${e.message}`);
        break;
      }
    }
  }
  return { ok: false, kind: "none", url, detail: errors.join(" | ") || "sin espejo" };
}

/** Odnoklassniki: las fuentes vienen en el JSON de `data-options`. */
async function resolveOkRu(url) {
  if (okRuCdnBlocked) {
    return {
      ok: false,
      kind: "none",
      url,
      detail: "el CDN de ok.ru no responde desde esta red",
    };
  }
  try {
    // El CDN de ok.ru exige las mismas cabeceras que usa el extractor
    // de CloudStream; sin ellas la conexion se queda colgada.
    const okHeaders = {
      Accept: "*/*",
      "Sec-Fetch-Dest": "empty",
      "Sec-Fetch-Mode": "cors",
      "Sec-Fetch-Site": "cross-site",
      Origin: "https://ok.ru",
      Referer: "https://ok.ru/",
    };
    const page = await get(url, { Referer: "https://ok.ru/" });
    const raw = decodeHtmlEntities(page.text)
      .replace(/\\"/g, '"')
      .replace(/\\\\/g, "\\")
      .replace(/\\u([0-9A-Fa-f]{4})/g, (_, code) => String.fromCharCode(Number.parseInt(code, 16)));
    const videos = raw.match(/"videos":\[[^\]]*\]/)?.[0];
    if (!videos) return { ok: false, kind: "none", url, detail: "sin lista de videos" };
    const list = JSON.parse(videos.replace(/"videos":/, ""));
    let lastError = "sin url valida";
    // El CDN de ok.ru no responde desde algunas redes: se prueban solo tres
    // calidades y con un limite corto para no alargar la suite.
    for (const video of list.slice(0, 2)) {
      const source = absoluteUrl(video.url, page.url);
      if (!source) continue;
      // El CDN ya se sabe que no contesta: no se vuelve a esperar.
      if (unreachableHosts.has(hostOf(source))) {
        lastError = "el CDN de ok.ru no responde desde esta red";
        break;
      }
      const chk = await checkPlaylist(source, "https://ok.ru/", okHeaders, 8000, 1);
      if (chk.ok) return { ok: true, kind: "hls", url: source, detail: `HLS ${chk.quality}` };
      lastError = chk.error || `HTTP ${chk.status}`;
      markUnreachable(source, chk.error);
      if (/abort|timeout|timed out/i.test(String(chk.error || ""))) {
        okRuCdnBlocked = true;
      }
      // Todas las calidades apuntan al mismo CDN: si no contesta, no hay
      // nada mas que probar en este servidor.
      if (unreachableHosts.has(hostOf(source))) break;
    }
    return { ok: false, kind: "none", url, detail: lastError };
  } catch (e) {
    return { ok: false, kind: "none", url, detail: e.message };
  }
}

/** Hexload: el archivo se pide a su API con los datos de la pagina. */
async function resolveHexload(url) {
  try {
    const page = await get(url, { Referer: "https://hexload.com/" });
    const block = page.text.split("data: {")[1]?.split("success")[0] || "";
    const args = {};
    for (const m of block.matchAll(/(\w+):\s*['"](\w+)['"]/g)) args[m[1]] = m[2];
    if (!args.op) return { ok: false, kind: "none", url, detail: "sin datos de descarga" };
    const r = await fetchRetry("https://hexload.com/download", {
      method: "POST",
      headers: {
        "User-Agent": UA,
        "Content-Type": "application/x-www-form-urlencoded",
        Referer: "https://hexload.com/",
      },
      body: new URLSearchParams(args),
    });
    const text = await r.text();
    const source = text.match(/"url"\s*:\s*"([^"]+)"/)?.[1];
    if (!source) return { ok: false, kind: "none", url, detail: `API HTTP ${r.status}` };
    const chk = await checkDirectMedia(source, "https://hexload.com/");
    return chk.ok
      ? { ok: true, kind: "media", url: source, detail: `MP4 (${chk.size} bytes)` }
      : { ok: false, kind: "none", url, detail: chk.error };
  } catch (e) {
    return { ok: false, kind: "none", url, detail: e.message };
  }
}

/**
 * Comprueba un buscador: resultados + relevancia + paginacion.
 * 	erm es la palabra buscada (cada sitio tiene su propio catalogo).
 */
async function checkSearch(name, term, url1, url2, titleOf, expectRelevant = true) {
  const r1 = await get(url1);
  const list = titleOf(r1.text);
  if (list.length === 0 && looksBlockedPage(r1)) {
    throw new NetworkBlocked(
      `${name}: el buscador no responde desde esta red (HTTP ${r1.status}, ${r1.text.length} bytes)`,
    );
  }
  const relevant = list.filter((t) => norm(t).includes(norm(term))).length;
  let paged = "sin paginacion";
  if (url2) {
    const r2 = await get(url2);
    const list2 = titleOf(r2.text);
    paged =
      list2.length && list2[0] !== list[0]
        ? `pagina 2 distinta (${list2.length} res)`
        : `pagina 2 igual (${list2.length} res)`;
  }
  if (list.length > 0 && (!expectRelevant || relevant > 0)) {
    ok(`${name}: ${list.length} resultados, ${relevant} relevantes | ${paged}`);
  } else {
    fail(`${name}: ${list.length} resultados, ${relevant} relevantes | ${paged}`);
  }
  return list;
}

// ---------------------------------------------------------------- SoloLatino

async function verifySoloLatino() {
  console.log("\n== SoloLatino (sololatino.net) ==");
  const BASE = "https://sololatino.net";
  const MOVIE = `${BASE}/pelicula/un-buen-abogado`;
  const EMBED = "https://embed69.org/f/tt39453578";

  const cat = await get(`${BASE}/peliculas`);
  // El bloqueo depende de la red desde la que se consulta: si el sitio no
  // entrega el catalogo se omite la parte web, pero el servidor EMBED69 se
  // sigue comprobando.
  const blocked = looksBlockedPage(cat);

  if (!blocked) {
    const cards = (cat.text.match(/class="card"/g) || []).length;
    requireCatalog(cards, `catalogo: ${cards} tarjetas`, "catalogo: sin tarjetas", cat);

    await checkSearch(
      "busqueda",
      QUERY,
      `${BASE}/buscar?q=${QUERY}`,
      `${BASE}/buscar?q=${QUERY}&page=2`,
      (t) => titles(t, /<(?:p|span) class="card__title">([^<]*)<\/(?:p|span)>/g),
    );

    // Sesion + API del reproductor. La cookie XSRF y el token del boton se
    // canjean dentro de la misma sesion del sitio.
    await get(`${BASE}/sanctum/csrf-cookie`);
    const cookie = cookiesFor(BASE);
    const xsrf = decodeURIComponent(
      (cookie.split("; ").find((c) => c.startsWith("XSRF-TOKEN=")) || "")
        .split("=").slice(1).join("="),
    );
    xsrf ? ok(`sesion: XSRF de ${xsrf.length} caracteres`) : fail("sesion: sin XSRF-TOKEN");

    const page = await get(MOVIE, { Cookie: cookie });
    const tokens = [...new Set(
      [...page.text.matchAll(/data-player-token="([^"]+)"/g)].map((m) => m[1]),
    )];
    tokens.length ? ok(`ficha: ${tokens.length} botones de servidor`) : fail("ficha: sin botones");

    if (tokens.length && xsrf) {
      const shield = sha256(
        `${tokens[0]}:${Math.floor(Date.now() / 60000)}:sololatino_render_shield_2026`,
      ).slice(0, 16);
      const pu = await fetch(`${BASE}/api/player-url`, {
        method: "POST",
        headers: {
          "User-Agent": UA,
          Accept: "application/json",
          "Content-Type": "application/json",
          "X-Requested-With": "XMLHttpRequest",
          "X-XSRF-TOKEN": xsrf,
          "X-SL-Render": shield,
          Cookie: cookie,
          Referer: MOVIE,
          Origin: BASE,
        },
        body: JSON.stringify({ t: tokens[0] }),
      });
      const player = await pu.json().catch(() => ({}));
      player.url
        ? ok(`api/player-url: ${player.type || "iframe"}`)
        : fail(`api/player-url: HTTP ${pu.status}`);
    }
  } else {
    skip("catalogo/busqueda/ficha: Cloudflare bloquea al servidor del verificador");
    info("el proveedor usa un WebView real; el servidor EMBED69 si se comprueba abajo");
  }

  // El segundo servidor del sitio es EMBED69. Se descifra su catalogo y se
  // reproduce una fuente real de cada servidor. No se sustituyen los
  // dominios rotados: `morencius.com` y `hglink.to` son los que responden.
  const { links, anubis } = await embed69Links(EMBED, MOVIE, false);
  anubis ? ok("embed69: reto de Anubis resuelto") : info("embed69: sin reto de Anubis");
  links.length ? ok(`embed69: ${links.length} enlaces descifrados`) : fail("embed69: sin enlaces");

  let hlsCount = 0;
  for (const link of links.slice(0, 4)) {
    const res = await resolvePlayer(link.url, EMBED);
    if (res.ok) {
      hlsCount += res.kind === "hls" ? 1 : 0;
      ok(`${link.name}: ${res.detail}`);
    } else {
      info(`${link.name}: ${res.detail}`);
    }
  }
  hlsCount > 0
    ? ok(`embed69: ${hlsCount} playlist(s) HLS reproducibles`)
    : fail("embed69: ningun servidor entrego una playlist HLS reproducible");
}

// ---------------------------------------------------------------- FlixLatam

/**
 * Resuelve los enlaces del reproductor EMBED69 y comprueba que alguno entrega
 * video reproducible.
 *
 * Los CDN rotan: un servidor puede estar caido mientras otro responde, asi
 * que se prueban todos antes de dar el reproductor por bueno.
 */
async function verifyEmbed69Playback(label, playerUrl, referer) {
  const { links } = await embed69Links(playerUrl, referer, false);
  if (!links.length) {
    fail(`${label}: sin enlaces descifrados`);
    return null;
  }
  ok(`${label}: ${links.length} enlaces descifrados`);

  let hls = null;
  for (const link of links.slice(0, 4)) {
    const res = await resolvePlayer(link.url, playerUrl);
    if (res.ok && res.kind === "hls") {
      ok(`${label}: ${link.name} -> ${res.detail}`);
      hls = res.url;
      continue;
    }
    if (res.ok) {
      ok(`${label}: ${link.name} -> ${res.detail}`);
      continue;
    }
    info(`${label}: ${link.name} -> ${res.detail}`);
  }
  if (!hls) {
    fail(`${label}: ningun servidor entrego una playlist HLS reproducible`);
  }
  return hls;
}

async function verifyFlixLatam() {
  console.log("\n== FlixLatam (flixlatam.com) ==");
  const BASE = "https://flixlatam.com";
  const cat = await get(`${BASE}/peliculas`);
  const catCards = (cat.text.match(/<article/g) || []).length;
  requireCatalog(catCards, `catalogo: ${catCards} tarjetas`, "catalogo: sin tarjetas", cat);

  await checkSearch(
    "busqueda",
    QUERY,
    `${BASE}/search?s=${QUERY}`,
    null,
    (t) => titles(t, /<h2><a[^>]*>([^<]*)<\/a><\/h2>/g),
  );

  const detail = await get(`${BASE}/pelicula/angel-y-el-pistolero-ev2BxB`);
  const iframe = detail.text.match(/<iframe[^>]*src=["']([^"']+)["'][^>]*>/i)?.[1];
  const playerUrl = iframe
    ? iframe.startsWith("http") ? iframe : `${BASE}${iframe}`
    : null;
  playerUrl && /vidurl|embed69/.test(playerUrl)
    ? ok(`ficha: reproductor ${playerUrl}`)
    : fail(`ficha: sin reproductor (${iframe || "sin iframe"})`);

  const { links } = await embed69Links(playerUrl || "", `${BASE}/pelicula/angel-y-el-pistolero-ev2BxB`, false);
  links.length ? ok(`embed69: ${links.length} enlaces descifrados`) : fail("embed69: sin enlaces");
  if (playerUrl) {
    await verifyEmbed69Playback("embed69", playerUrl, `${BASE}/pelicula/angel-y-el-pistolero-ev2BxB`);
  }

  // Los episodios pueden usar el iframe antiguo de XuPalace. Este dominio
  // redirige a EMBED69, pero algunas series antiguas ya no existen alli.
  // Se prueba una serie vigente del catalogo para verificar el flujo real.
  const seriesCatalog = await get(`${BASE}/series`);
  const seriesUrls = [...new Set(
    [...seriesCatalog.text.matchAll(/href=["'](https:\/\/flixlatam\.com\/serie\/[^"'#?]+\/?)/gi)]
      .map((m) => m[1]),
  )].slice(0, 8);
  let episodeChecked = false;
  for (const seriesUrl of seriesUrls) {
    const detail = await get(seriesUrl);
    const episodeRef = detail.text.match(/href=["']([^"'#]+)#s(\d+)-e(\d+)/i);
    if (!episodeRef) continue;
    const episodeUrl = `${new URL(episodeRef[1], BASE).href}/temporada/${episodeRef[2]}/capitulo/${episodeRef[3]}`;
    const episode = await get(episodeUrl);
    const iframe = episode.text.match(/<iframe[^>]*src=["']([^"']+)["'][^>]*>/i)?.[1];
    if (!iframe) continue;
    const player = iframe.startsWith("http") ? iframe : new URL(iframe, episodeUrl).href;
    const { links } = await embed69Links(player, episodeUrl, false);
    if (!links.length) {
      info(`${seriesUrl}: reproductor publicado pero sin servidores`);
      continue;
    }
    ok(`episodio: reproductor ${player}`);
    ok(`episodio embed69: ${links.length} enlaces descifrados`);
    const hls = await verifyEmbed69Playback("episodio embed69", player, episodeUrl);
    if (hls) {
      episodeChecked = true;
      break;
    }
    info(`${seriesUrl}: sus servidores no respondieron; se prueba otra serie`);
  }
  episodeChecked
    ? ok("episodio: reproduccion vigente verificada")
    : fail("episodio: no hay ningun capitulo vigente con servidores");
}

// ------------------------------------------------------------ PelisPlusHD

async function verifyPelisPlusHD() {
  console.log("\n== PelisPlusHD (pelisplushd1.ws) ==");
  const BASE = "https://pelisplushd1.ws";
  const cat = await get(`${BASE}/peliculas`);
  const cards = (cat.text.match(/class="movie-item"/g) || []).length;
  requireCatalog(cards, `catalogo: ${cards} tarjetas`, "catalogo: sin tarjetas", cat);

  await checkSearch(
    "busqueda",
    QUERY,
    `${BASE}/search?s=${QUERY}`,
    `${BASE}/search?s=${QUERY}&page=2`,
    (t) => titles(t, /<div class="item-detail">\s*<p>([^<]*)<\/p>/g),
  );

  const movieUrl = cat.text.match(/href="(https:\/\/pelisplushd1\.ws\/pelicula\/[^"]+)"/)?.[1];
  if (!movieUrl) { fail("ficha: no hay pelicula en el catalogo"); return; }
  const detail = await get(movieUrl);
  const title = detail.text.match(/<h1 class="title">[\s\S]*?<span[^>]*>([^<]+)/)?.[1]?.trim();
  title ? ok(`ficha: "${title}"`) : fail("ficha: sin titulo");

  const encodedServers = [...new Set(
    [...detail.text.matchAll(/data-server="([^"]+)"/g)].map((m) => m[1]),
  )];
  const servers = encodedServers.map((value) => {
    try { return Buffer.from(value, "base64").toString("utf8"); } catch { return ""; }
  }).filter((url) => url.startsWith("http"));
  servers.length ? ok(`ficha: ${servers.length} servidores`) : fail("ficha: sin servidores");

  const nuuploads = servers.filter((url) => url.includes("nupload.my/watch/"));
  if (nuuploads.length) {
    let reproduced = false;
    for (const nuupload of nuuploads) {
      const source = await resolveNupload(nuupload);
      if (!source) {
        info("nuupload: no se pudo decodificar la playlist");
        continue;
      }
      const chk = await checkPlaylist(source, "https://nupload.my/", {
        Origin: "https://nupload.my",
      });
      if (chk.ok) {
        ok("nupload: HLS " + chk.quality);
        reproduced = true;
        break;
      }
      info("nuupload: " + (chk.error || ("HTTP " + chk.status)));
    }
    reproduced
      ? ok("nuupload: al menos un servidor es reproducible")
      : fail("nuupload: ningun servidor entrego una playlist reproducible");
  } else {
    info("la pelicula de prueba no usa nuupload");
  }

  // Las series enlazan primero a una temporada y despues a sus capitulos.
  const seriesUrl = `${BASE}/serie/la-ley-de-alicia/`;
  const series = await get(seriesUrl);
  const seasonUrl = series.text.match(/href="(https:\/\/pelisplushd1\.ws\/temporada\/[^"]+)"/)?.[1];
  if (!seasonUrl) { fail("serie: sin temporada"); return; }
  const season = await get(seasonUrl);
  const episodes = [...new Set(
    [...season.text.matchAll(/href="(https:\/\/pelisplushd1\.ws\/episodio\/[^"]+)"/g)].map((m) => m[1]),
  )];
  episodes.length ? ok(`serie: ${episodes.length} episodios`) : fail("serie: sin episodios");
}

// ------------------------------------------- APIs de WordPress FastAPI

/** Resuelve un iframe envuelto en videoapp.zip y devuelve su URL real. */
async function unwrapVideoApp(url) {
  if (!url.includes("videoapp.zip")) return url;
  const page = await get(url);
  return page.text.match(/<iframe[^>]*src=["']([^"']+)["']/i)?.[1] || url;
}

async function verifyFastApi(name, site, api, imageBase) {
  console.log(`\n== ${name} (${site}) ==`);
  const list = await get(`${api}/listing/movies?page=1&orderBy=date&order=desc&postType=movies&postsPerPage=24`);
  const lj = parseJson(list, "catalogo");
  if (!lj) return;
  const catPosts = lj.data?.posts?.length || 0;
  requireCatalog(
    catPosts,
    `catalogo: ${catPosts} entradas (total ${lj.data?.pagination?.total})`,
    "catalogo: sin entradas",
    list,
    { json: true },
  );

  await checkSearch(
    "busqueda",
    QUERY,
    `${api}/search?q=${QUERY}&postType=any&postsPerPage=24&page=1`,
    `${api}/search?q=${QUERY}&postType=any&postsPerPage=24&page=2`,
    (t) => (JSON.parse(t).data?.posts || []).map((x) => x.title),
  );

  const post = lj.data.posts[0];
  const single = await get(`${api}/single/movies?slug=${post.slug}&postType=movies`);
  const detail = JSON.parse(single.text).data;
  detail?.title ? ok(`ficha: "${detail.title}" (${detail.release_date?.slice(0, 4)})`) : fail("ficha: sin datos");

  const poster = await get(imageBase + detail.images.poster);
  poster.status === 200 ? ok(`poster: ${poster.status}`) : fail(`poster: ${poster.status}`);

  const player = await get(`${api}/player?postId=${detail._id}&demo=0`);
  const embeds = JSON.parse(player.text).data?.embeds || [];
  embeds.length ? ok(`reproductor: ${embeds.length} embeds (${embeds.map((e) => e.server).join(", ")})`) : fail("reproductor: sin embeds");

  // Algunos titulos aparecen todavia como "player de demo" (el video se esta
  // procesando). Se recorren varias peliculas hasta encontrar uno con HLS.
  let hlsFound = false;
  const candidates = lj.data.posts.slice(0, 8);
  for (const candidate of candidates) {
    const candidatePlayer = await get(`${api}/player?postId=${candidate._id}&demo=0`);
    const candidateEmbeds = JSON.parse(candidatePlayer.text).data?.embeds || [];
    for (const e of candidateEmbeds) {
      const originalUrl = e.url || "";
      if (!originalUrl.includes("vimeos.net") && !originalUrl.includes("videoapp.zip")) {
        info(`${e.server}: ${originalUrl} (otro reproductor)`);
        continue;
      }
      const embedUrl = await unwrapVideoApp(originalUrl);
      let vimeos = null;
      try {
        vimeos = await vimeosResolve(embedUrl, site);
      } catch (e) {
        info(`  vimeos: ${e.message}`);
        continue;
      }
      const m3u8 = vimeos?.data?.stream_urls?.find((url) => url.includes(".m3u8"));
      if (!m3u8) {
        info("  vimeos: el embed es el player de demo del sitio (sin HLS)");
        continue;
      }
      const chk = await checkPlaylist(m3u8, "https://vimeos.net/", {
        ...(vimeos.credential ? { "X-XVS-Playback": vimeos.credential } : {}),
      });
      if (chk.ok) {
        ok(`  vimeos: HLS ${chk.quality} ("${candidate.title}")`);
        hlsFound = true;
        break;
      }
      info(`  vimeos: ${chk.error || `HTTP ${chk.status}`}`);
    }
    if (hlsFound) break;
  }
  hlsFound
    ? ok("reproductor: hay una playlist HLS reproducible")
    : fail("reproductor: ningun embed entrego una playlist HLS reproducible");

  const shows = await get(`${api}/listing/tvshows?page=1&postType=tvshows&postsPerPage=2`);
  const show = JSON.parse(shows.text).data.posts[0];
  // La API dice en que temporadas hay episodios: algunas series no tienen
  // la temporada 1, asi que hay que preguntarlas todas.
  const first = JSON.parse((await get(`${api}/single/episodes/list?_id=${show._id}&season=1&page=1&postsPerPage=100`)).text);
  const seasons = first.data?.seasons?.length ? first.data.seasons : [1];
  let n = 0;
  for (const season of seasons) {
    const eps = await get(`${api}/single/episodes/list?_id=${show._id}&season=${season}&page=1&postsPerPage=100`);
    n += JSON.parse(eps.text).data?.posts?.length || 0;
  }
  n ? ok(`serie "${show.title}": ${n} episodios (temporadas ${seasons.join(",")})`) : fail("serie: sin episodios");
}

// ------------------------------------------------------------- AnimeOnline

/** Descifra un data-url del multiserver de darkanimes (base64 xor con pk). */
function mspDecode(encoded, pk) {
  const bin = Buffer.from(encoded.replace(/-/g, "+").replace(/_/g, "/"), "base64");
  let out = "";
  for (let i = 0; i < bin.length; i++) out += String.fromCharCode(bin[i] ^ pk.charCodeAt(i % pk.length));
  return out;
}

/** Descifra el payload "enc" de megaplay (aes-256-cbc con clave/iv fijos). */
function megaDecrypt(payload) {
  const data = Buffer.from(payload.replace(/-/g, "+").replace(/_/g, "/"), "base64");
  const key = Buffer.concat([Buffer.from("i?LMTAx0Q6,:}50U", "utf8"), Buffer.alloc(16)]);
  const iv = Buffer.from("W0;27ToaUpl_P%'c", "utf8");
  const d = crypto.createDecipheriv("aes-256-cbc", key, iv);
  return Buffer.concat([d.update(data), d.final()]).toString("utf8");
}

async function verifyAnimeOnline() {
  console.log("\n== AnimeOnline (www.veranime.ninja + 9anime.qpon) ==");
  const DOO = "https://www.veranime.ninja";
  const FILM = "https://9anime.qpon";

  // ---------- plantilla DooPlay (fuente primaria) ----------
  const dooHome = await getAvoidingChallenge(`${DOO}/anime/`);
  const dooBlocked = isCloudflareChallenge(dooHome);
  let dooEps = [];
  if (dooBlocked) {
    skip(
      "doo catalogo/busqueda/ficha: Cloudflare pide el reto gestionado",
    );
    info(
      "       la app lo resuelve con el bypass de CloudStream; en Node no se puede",
    );
  } else {
    const dooCards = (dooHome.text.match(/<article[^>]*class=["'][^"']*\b(?:item|w_item_a)\b[^"']*["']/gi) || []).length;
    requireCatalog(
      dooCards,
      `doo catalogo: ${dooCards} tarjetas`,
      "doo catalogo: sin tarjetas",
      dooHome,
    );

    const dooSearch = await getAvoidingChallenge(
      `${DOO}/wp-json/wp/v2/tvshows?search=boku%20no%20kokoro&per_page=20`,
    );
    const dooSearchTitles = (() => {
      try {
        return (JSON.parse(dooSearch.text) || []).map(
          (item) => item.title?.rendered || "",
        );
      } catch {
        return [];
      }
    })();
    if (dooSearchTitles.length > 0) {
      await checkSearch(
        "doo busqueda",
        "boku no kokoro",
        `${DOO}/wp-json/wp/v2/tvshows?search=boku%20no%20kokoro&per_page=20`,
        null,
        () => dooSearchTitles,
      );
    } else {
      fail("doo busqueda: la API no devolvio resultados");
    }

    const dooDetail = await getAvoidingChallenge(`${DOO}/anime/boku-no-kokoro-no-yabai-yatsu/`);
    const dooTitle = dooDetail.text.match(/<h1[^>]*>([\s\S]{0,150}?)<\/h1>/)?.[1]?.replace(/<[^>]+>/g, " ").trim();
    dooTitle ? ok(`doo ficha: "${dooTitle}"`) : fail("doo ficha: sin titulo");
    dooEps = [
      ...new Set([...dooDetail.text.matchAll(/class=['"]episodiotitle['"][\s\S]{0,300}?href=['"]([^'"]+)['"]/g)].map((m) => m[1])),
    ];
    dooEps.length ? ok(`doo episodios: ${dooEps.length}`) : fail("doo episodios: ninguno");
  }
  if (dooEps.length) {
    const ep = await get(dooEps[0]);
    const opt = ep.text.match(/<li[^>]*class=['"][^'"]*dooplay_player_option[^'"]*['"][^>]*>/)?.[0];
    if (opt) {
      const attr = (n) => opt.match(new RegExp(`data-${n}=['"]([^'"]*)['"]`))?.[1];
      const ajax = await post(
        `${new URL(dooEps[0]).origin}/wp-admin/admin-ajax.php`,
        `action=doo_player_ajax&post=${encodeURIComponent(attr("post") ?? "")}&nume=${encodeURIComponent(attr("nume") ?? "")}&type=${encodeURIComponent(attr("type") ?? "tv")}`,
        dooEps[0],
      );
      const embed = JSON.parse(ajax.text)?.embed_url;
      if (embed?.startsWith("http")) {
        ok(`doo ajax -> ${embed.slice(0, 60)}`);
        // multiserver-pro: json en linea con pk y servidores cifrados
        const ms = await get(embed);
        const raw = ms.text.match(/<script type="application\/json" id="msp-data">([\s\S]*?)<\/script>/)?.[1];
        if (raw) {
          const j = JSON.parse(raw);
          const items = (j.langs || []).flatMap((l) => l.items || []);
          const real = items.map((i) => mspDecode(i.url, j.pk)).filter((u) => u.startsWith("http"));
          real.length
            ? ok(`doo multiserver: ${real.length} hosters (${real[0].split("/")[2]}...)`)
            : fail("doo multiserver: sin hosters");
          const native = ["streamtape", "mp4upload", "uqload", "streamwish", "mxdrop", "filelions"];
          const hit = real.find((u) => native.some((h) => u.includes(h)));
          if (hit) info(`  ejemplo: ${hit.slice(0, 80)}`);
          const directHls = real.find((u) => {
            const clean = u.split("?")[0].toLowerCase();
            return clean.endsWith(".m3u8") || clean.includes("/m3u8/");
          });
          let hlsFound = false;
          if (directHls) {
            const chk = await checkPlaylist(directHls, embed, {
              "User-Agent": UA,
            });
            if (chk.ok) {
              ok(`  hls directo: ${chk.quality}`);
              hlsFound = true;
            } else {
              info(`  hls directo: ${chk.error || `HTTP ${chk.status}`}`);
            }
          }
          // Los demas servidores son paginas de reproductor: se resuelven
          // igual que en la app (packed, vidara, hexload...) hasta obtener una
          // fuente reproducible.
          if (!hlsFound) {
            for (const hoster of real.slice(0, 8)) {
              const res = await resolvePlayer(hoster, embed);
              if (res.ok) {
                ok(`  ${hoster.split("/")[2]}: ${res.detail}`);
                if (res.kind === "hls") hlsFound = true;
                continue;
              }
              info(`  ${hoster.split("/")[2]}: ${res.detail}`);
            }
          }
          hlsFound
            ? ok("multiserver: hay una playlist HLS reproducible")
            : fail("multiserver: ningun servidor entrego una playlist HLS reproducible");
        } else {
          fail("doo multiserver: sin #msp-data");
        }
      } else {
        fail(`doo ajax: ${ajax.text.slice(0, 80)}`);
      }
    } else {
      fail("doo episodio: sin #playeroptionsul");
    }
  }

  // ---------- plantilla film (9anime.qpon) ----------
  const filmHome = await get(`${FILM}/anime/`);
  const filmCards = (filmHome.text.match(/class="flw-item/g) || []).length;
  requireCatalog(
    filmCards,
    `film catalogo: ${filmCards} tarjetas`,
    "film catalogo: sin tarjetas",
    filmHome,
  );

  await checkSearch(
    "film busqueda",
    "psyren",
    `${FILM}/?s=psyren`,
    null,
    (t) => titles(t, /<h3 class="film-name">\s*<a[^>]*data-jname="([^"]*)"/g),
  );

  const filmDetail = await get(`${FILM}/anime/dark-machine-the-animation/`);
  const filmTitle = filmDetail.text.match(/<h1 class="film-name[^"]*"[^>]*>([\s\S]{0,150}?)<\/h1>/)?.[1]?.trim();
  filmTitle ? ok(`film ficha: "${filmTitle}"`) : fail("film ficha: sin titulo");
  const filmEps = [
    ...new Set([...filmDetail.text.matchAll(/<a[^>]*href="([^"]+)"[^>]*class="[^"]*ep-item/g)].map((m) => m[1])),
  ];
  filmEps.length ? ok(`film episodios: ${filmEps.length}`) : fail("film episodios: ninguno");

  if (filmEps.length) {
    const ep = await get(filmEps[0]);
    const hash = ep.text.match(/data-hash="([^"]{8,})"/)?.[1];
    if (hash) {
      const streamUrl = Buffer.from(hash, "base64").toString("utf8");
      const st = await get(streamUrl);
      const frame = st.text.match(/<iframe[^>]*src="([^"]+)"/)?.[1];
      if (frame?.includes("megaplay")) {
        ok(`film stream -> ${frame.slice(0, 60)}`);
        const mp = await get(frame, { Referer: "https://9anime.qpon/" });
        const id = mp.text.match(/id="megaplay-player"[^>]*data-id="(\d+)"/)?.[1]
          || mp.text.match(/data-realid="[^"]*"[^>]*data-id="(\d+)"/)?.[1]
          || mp.text.match(/File (\d+) - MegaPlay/)?.[1];
        if (id) {
          const gs = await get(`${new URL(frame).origin}/stream/getSources?id=${id}&platform=OTHER&st=other`, {
            Referer: frame,
            "X-Requested-With": "XMLHttpRequest",
          });
          const json = JSON.parse(gs.text);
          if (json.enc) {
            const src = JSON.parse(megaDecrypt(json.enc)).file;
            const chk = await checkPlaylist(src, "https://megaplay.buzz/");
            chk.ok
              ? ok(`film m3u8: HLS ${chk.quality} (${json.tracks?.filter((t) => t.kind === "captions").length || 0} subs)`)
              : fail(`film m3u8: ${chk.status} ${chk.error || ""}`);
          } else {
            fail("film getSources: sin enc");
          }
        } else {
          fail(`film megaplay: sin data-id (${mp.status}, ${mp.text.length} bytes, ${mp.url})`);
        }
      } else {
        fail(`film stream: sin iframe megaplay (${st.status})`);
      }
    } else {
      fail("film episodio: sin data-hash");
    }
  }
}

// --------------------------------------------------------------- VerGnula

async function verifyVerGnula() {
  console.log("\n== Gnula .one (ver.gnula.one) ==");
  const BASE = "https://ver.gnula.one";
  const cat = await get(`${BASE}/peliculas/`);
  const catCards = (cat.text.match(/gn-card gn-card--grid/g) || []).length;
  requireCatalog(catCards, `catalogo: ${catCards} tarjetas`, "catalogo: sin tarjetas", cat);

  await checkSearch(
    "busqueda (endpoint de sugerencias)",
    QUERY,
    `${BASE}/wp-json/gnula/v1/suggest?q=${QUERY}`,
    null,
    (t) => (JSON.parse(t) || []).map((x) => x.title),
  );

  const movieUrl = cat.text.match(/href="(https:\/\/ver\.gnula\.one\/movies\/[^"]+)"/)?.[1];
  const mv = await get(movieUrl);
  const srv = [...mv.text.matchAll(/<a[^>]*class="gn-srv"[^>]*href="([^"]+)"/g)].map((m) => m[1]);
  srv.length ? ok(`ficha: ${srv.length} servidores`) : fail("ficha: sin servidores");
  let hlsFound = false;
  for (const href of srv.slice(0, 5)) {
    const res = await get(href.replace(/&#038;/g, "&").replace(/&amp;/g, "&"), { Referer: movieUrl });
    const iframe = res.text.match(/<iframe[^>]*src="([^"]+)"/)?.[1];
    if (!iframe) {
      fail(`  ${href.slice(0, 46)}: sin iframe`);
      continue;
    }
    ok(`  ${href.slice(0, 46)} -> ${iframe.slice(0, 60)}`);
    const playback = await resolvePlayer(iframe, movieUrl);
    if (playback.ok) {
      ok(`    ${playback.detail}`);
      if (playback.kind === "hls") hlsFound = true;
      continue;
    }
    info(`    ${playback.detail}`);
  }
  hlsFound
    ? ok("ficha: hay una playlist HLS reproducible")
    : fail("ficha: ningun servidor entrego una playlist HLS reproducible");
}

// ------------------------------------------------------ VerPeliculasUltra

async function verifyVerPeliculasUltra() {
  console.log("\n== VerPeliculasUltra (verpeliculasultra.com) ==");
  const BASE = "https://verpeliculasultra.com";
  const cat = await get(`${BASE}/lastnews/`);
  const catCards = (cat.text.match(/class="shortf"/g) || []).length;
  requireCatalog(catCards, `catalogo: ${catCards} tarjetas`, "catalogo: sin tarjetas", cat);

  await checkSearch(
    "busqueda",
    QUERY,
    `${BASE}/index.php?do=search&subaction=search&story=${QUERY}`,
    null,
    (t) => titles(t, /<h3 class="shortf-link">\s*<a[^>]*>\s*<b>([^<]*)<\/b>/g),
  );

  const movieUrls = [
    ...new Set(
      [...cat.text.matchAll(/<div class="shortf-img">\s*<a href="([^"]+)"/g)].map((m) => m[1]),
    ),
  ];
  movieUrls.length ? ok(`ficha: ${movieUrls.length} peliculas`) : fail("ficha: sin peliculas");

  // Cada pelicula usa una familia de reproductores distinta (ok.ru, hgcloud,
  // streamwish...) y algunos CDN no son accesibles desde la red de pruebas.
  // Se recorren varias peliculas hasta encontrar una fuente reproducible.
  let hlsFound = false;
  let serverCount = 0;
  for (const movieUrl of movieUrls.slice(0, 8)) {
    const mv = await get(movieUrl, { Referer: BASE });
    const servers = [
      ...new Set(
        [...mv.text.matchAll(/<div class="[^"]*play-btn-cont"[^>]*data-src="([^"]+)"/g)].map((m) => m[1]),
      ),
    ];
    if (!servers.length) {
      info(`${movieUrl.split("/").pop()}: sin servidores`);
      continue;
    }
    ok(`  ${movieUrl.split("/").pop()}: ${servers.length} servidores`);
    for (const server of servers.slice(0, 3)) {
      serverCount++;
      const res = await resolvePlayer(server, `${BASE}/`);
      if (res.ok) {
        ok(`    ${hostOf(server)}: ${res.detail}`);
        if (res.kind === "hls") hlsFound = true;
        continue;
      }
      info(`    ${hostOf(server)}: ${res.detail}`);
    }
    if (hlsFound) break;
  }
  serverCount ? ok(`ficha: ${serverCount} servidores comprobados`) : fail("ficha: sin servidores");
  hlsFound
    ? ok("ficha: hay una playlist HLS reproducible")
    : fail("ficha: ningun servidor entrego una playlist HLS reproducible");
}

// ---------------------------------------------------------------- FlixCorn

async function verifyFlixCorn() {
  console.log("\n== FlixCorn (flixcorn.net) ==");
  const BASE = "https://www.flixcorn.net";
  const cat = await get(`${BASE}/tendencias`);
  const catCards = (cat.text.match(/media-card/g) || []).length;
  requireCatalog(catCards, `catalogo: ${catCards} tarjetas`, "catalogo: sin tarjetas", cat);

  await checkSearch(
    "busqueda",
    QUERY,
    `${BASE}/search?q=${QUERY}`,
    null,
    (t) => titles(t, /<h3 class="media-title">([^<]*)<\/h3>/g),
  );

  const serieUrl = cat.text.match(/href="(\/serie\/[^"]+\.html)"/)?.[1];
  const se = await get(BASE + serieUrl);
  const title = se.text.match(/<h1[^>]*>([\s\S]{0,120}?)<\/h1>/)?.[1]?.replace(/<[^>]+>/g, " ").trim();
  title ? ok(`serie: "${title}"`) : fail("serie: sin titulo");
  const seasons = [...new Set([...se.text.matchAll(/href="(\/serie\/[^"]*\/temporada-\d+\.html)"/g)].map((m) => m[1]))];
  seasons.length ? ok(`temporadas: ${seasons.length}`) : fail("temporadas: ninguna");

  const sp = await get(BASE + (seasons[0] || serieUrl));
  const epUrl = sp.text.match(/href="(\/ver\/[^"]+capitulo-\d+\.html)"/)?.[1];
  if (!epUrl) { fail("episodio: no encontrado"); return; }
  const ep = await get(BASE + epUrl);
  const seen = new Set();
  const servers = [...ep.text.matchAll(/<div class="cap-server-row">([\s\S]*?)<\/div>\s*<\/div>/g)]
    .map((m) => ({ name: m[1].match(/class="cap-server-name">([^<]*)</)?.[1], ext: m[1].match(/href="(\/external\/[^"]+)"/)?.[1] }))
    .filter((s) => s.ext && !seen.has(s.ext) && seen.add(s.ext));
  ok(`episodio: ${servers.length} servidores`);

  // Se prueban todos los servidores del episodio, igual que hace la app:
  // el primero que contesta puede ser un CDN caido y el titulo sigue siendo
  // bueno si otro servidor entrega el video.
  let hlsFound = false;
  let mediaFound = false;
  let networkBlocked = false;
  for (const s of servers.slice(0, 10)) {
    const ex = await get(BASE + s.ext, { "X-Requested-With": "XMLHttpRequest", Referer: BASE + epUrl });
    let json = null;
    try { json = JSON.parse(ex.text); } catch {}
    if (!json?.url) { info(`${s.name}: ${ex.text.slice(0, 60)}`); continue; }
    info(`${s.name}: ${json.url}`);
    const res = await resolvePlayer(json.url, BASE + epUrl);
    if (res.ok) {
      ok(`  ${s.name}: ${res.detail}`);
      if (res.kind === "hls") hlsFound = true;
      else mediaFound = true;
      continue;
    }
    info(`  ${s.name}: ${res.detail}`);
    if (/no responde|fetch failed|abort|timeout|timed out|ECONNRESET|ENOTFOUND/i.test(res.detail || "")) {
      networkBlocked = true;
    }
  }
  if (hlsFound) {
    ok("episodio: hay una playlist HLS reproducible");
  } else if (mediaFound) {
    ok("episodio: hay un servidor con video directo reproducible");
  } else if (networkBlocked) {
    // Los CDN no contestan desde la red del runner: no es un fallo del
    // proveedor, pero tampoco se puede afirmar que el video funciona.
    skip("episodio: los CDN de los servidores no responden desde esta red");
    info("       el catalogo, la busqueda y la ficha si se han comprobado");
  } else {
    fail("episodio: ningun servidor entrego una playlist HLS reproducible");
  }
}

// ---------------------------------------------------------------- Latanime

async function verifyLatanime() {
  console.log("\n== Latanime (latanime.org) ==");
  const BASE = "https://latanime.org";
  const cat = await get(`${BASE}/animes`);
  const catCards = (cat.text.match(/div class="series"/g) || []).length;
  requireCatalog(catCards, `catalogo: ${catCards} tarjetas`, "catalogo: sin tarjetas", cat);

  await checkSearch(
    "busqueda",
    QUERY,
    `${BASE}/buscar?q=${QUERY}`,
    null,
    (t) => titles(t, /<h3[^>]*class="my-1"[^>]*>([^<]*)<\/h3>/g),
  );

  const animeUrl = cat.text.match(/href="(https:\/\/latanime\.org\/anime\/[^"]+)"/)?.[1];
  const an = await get(animeUrl);
  const title = an.text.match(/<h2[^>]*>([\s\S]{0,120}?)<\/h2>/)?.[1]?.replace(/<[^>]+>/g, " ").trim();
  title ? ok(`anime: "${title}"`) : fail("anime: sin titulo");
  const eps = [...new Set([...an.text.matchAll(/href="(https:\/\/latanime\.org\/ver\/[^"]+)"/g)].map((m) => m[1]))];
  eps.length ? ok(`episodios: ${eps.length}`) : fail("episodios: ninguno");

  if (eps.length) {
    const ep = await get(eps[0]);
    const players = [...ep.text.matchAll(/class="play-video[^"]*"[^>]*data-player="([^"]+)"/g)].map((m) => m[1]);
    players.length ? ok(`reproductor: ${players.length} servidores`) : fail("reproductor: sin servidores");
    const urls = players.map((p) => Buffer.from(p, "base64").toString("utf8")).filter((u) => u.startsWith("http"));
    let hlsFound = false;
    let mediaFound = false;
    for (const url of urls.slice(0, 6)) {
      info(`  ${url.slice(0, 70)}`);
      const res = await resolvePlayer(url, `${BASE}/`);
      if (res.ok) {
        ok(`    ${res.detail}`);
        if (res.kind === "hls") hlsFound = true;
        else mediaFound = true;
        continue;
      }
      info(`    ${res.detail}`);
    }
    // Los hosters de latanime (hexload, mixdrop, mp4upload) publican mp4
    // directo con su cookie de sesion: tambien es video reproducible.
    hlsFound
      ? ok("reproductor: hay una playlist HLS reproducible")
      : mediaFound
        ? ok("reproductor: hay un servidor con video directo reproducible")
        : fail("reproductor: ningun servidor entrego video reproducible");
  }
}

// --------------------------------------------------------------- SeriesLan

async function verifySeriesLan() {
  console.log("\n== SeriesLan (serieslan.live) ==");
  const B = "https://serieslan.live/api/rest/v1";
  const list = await get(`${B}/listing?kind=serie&order=recent&page=1&limit=24`);
  const lj = parseJson(list, "catalogo");
  if (!lj) return;
  const catItems = lj.items?.length || 0;
  requireCatalog(
    catItems,
    `catalogo: ${catItems} series (total ${lj.pagination?.total})`,
    "catalogo: sin series",
    list,
    { json: true },
  );

  await checkSearch(
    "busqueda",
    "chicago",
    `${B}/search?q=chicago&page=1&limit=24`,
    `${B}/search?q=chicago&page=2&limit=24`,
    (t) => (JSON.parse(t).items || []).map((x) => x.title),
  );

  const slug = lj.items[0].slug;
  const content = await get(`${B}/content/serie/${slug}`);
  const cj = JSON.parse(content.text);
  cj.item?.title ? ok(`serie: "${cj.item.title}" (${cj.item.year})`) : fail("serie: sin datos");

  const id = cj.item.catalog_item_id;
  const seasons = JSON.parse((await get(`${B}/episode-seasons?item_id=${id}`)).text);
  ok(`temporadas: ${seasons.seasons.map((s) => s.season).join(",")}`);

  const eps = JSON.parse((await get(`${B}/episodes?item_id=${id}&season=1&limit=100&page=1`)).text);
  const ep = eps.episodes?.[0];
  ep ? ok(`episodios: ${eps.episodes.length} (${ep.url})`) : fail("episodios: ninguno");
  if (!ep) return;

  const player = await get(ep.player_url, { Referer: "https://serieslan.live/" });
  const iframe = player.text.match(/<iframe[^>]*src="([^"]+)"/)?.[1];
  iframe ? ok(`player: iframe vimeos`) : fail("player: sin iframe");
  if (!iframe) return;

  let resolved;
  try {
    resolved = await vimeosResolve(iframe, ep.player_url);
  } catch (e) {
    fail(`vimeos: ${e.message}`);
    return;
  }
  if (!resolved) { fail("vimeos: sin respuesta de stream"); return; }
  ok(`vimeos: reto pg_challenge resuelto (POST ${resolved.challengeStatus})`);

  const data = resolved.data;
  const m3u8 = data.stream_urls?.[0];
  if (!m3u8) { fail("vimeos: sin URL HLS"); return; }
  const chk = await checkPlaylist(m3u8, "https://vimeos.net/", {
    ...(resolved.credential ? { "X-XVS-Playback": resolved.credential } : {}),
  });
  chk.ok ? ok(`vimeos: HLS ${chk.quality}`) : fail(`vimeos: ${chk.status}`);
  if (data.default_subs) info(`subtitulos: ${data.default_subs.length}`);
}

// --------------------------------------------------------- EMBED69 / vimeos

async function fetchEmbed69(url, referer) {
  const cookies = new Map();
  const cookieHeader = () => [...cookies.entries()].map(([k, v]) => `${k}=${v}`).join("; ");
  const absorb = (res) => {
    for (const c of res.headers.getSetCookie ? res.headers.getSetCookie() : []) {
      const [pair] = c.split(";");
      const i = pair.indexOf("=");
      if (i > 0) cookies.set(pair.slice(0, i).trim(), pair.slice(i + 1).trim());
    }
  };

  const first = await fetch(url, { headers: { "User-Agent": UA, Referer: referer } });
  absorb(first);
  let html = await first.text();

  const challengeMatch = html.match(/<script id="anubis_challenge"[^>]*>([\s\S]*?)<\/script>/);
  let anubis = false;
  if (challengeMatch) {
    anubis = true;
    const challenge = JSON.parse(challengeMatch[1]).challenge;
    const started = Date.now();
    const digest = crypto.createHash("sha256").update(challenge.randomData + "0", "utf8");
    void digest;
    const { hash, nonce } = solveAnubis(challenge.randomData, challenge.difficulty);
    const passUrl =
      `https://embed69.org/.within.website/x/cmd/anubis/api/pass-challenge` +
      `?id=${challenge.id}&response=${hash}&nonce=${nonce}` +
      `&redir=${encodeURIComponent(new URL(url).pathname + new URL(url).search)}&elapsedTime=${Date.now() - started}`;
    const pass = await fetch(passUrl, { headers: { "User-Agent": UA, Referer: referer, Cookie: cookieHeader() }, redirect: "manual" });
    absorb(pass);
    const second = await fetch(url, { headers: { "User-Agent": UA, Referer: referer, Cookie: cookieHeader() } });
    html = await second.text();
  }
  return { html, anubis };
}

/** Proof of work de Anubis: SHA-256 con los primeros bits a cero. */
function solveAnubis(randomData, difficulty) {
  const fullBytes = Math.floor(difficulty / 2);
  const halfByte = difficulty % 2 !== 0;
  for (let nonce = 0; ; nonce++) {
    const digest = crypto.createHash("sha256").update(randomData + nonce, "utf8").digest();
    let valid = true;
    for (let i = 0; i < fullBytes; i++) if (digest[i] !== 0) { valid = false; break; }
    if (valid && halfByte && (digest[fullBytes] >> 4) !== 0) valid = false;
    if (valid) return { hash: digest.toString("hex"), nonce };
  }
}

/** Lee y descifra los servidores de un reproductor EMBED69 (AES-256-CBC). */
async function embed69Links(url, referer, normalizeHosts = true) {
  const { html, anubis } = await fetchEmbed69(url, referer);
  const rawData = html.match(/let dataLink\s*=\s*(\[[\s\S]*?\]);/)?.[1];
  const challenge = html.match(/LINK_CHALLENGE\s*=\s*'([^']+)'/)?.[1];
  const salt = html.match(/LINK_SALT\s*=\s*'([^']+)'/)?.[1];
  if (!rawData || !challenge || !salt) return { links: [], anubis };
  const key = crypto.createHash("sha256").update(challenge + salt, "utf8").digest();
  const links = [];
  for (const file of JSON.parse(rawData)) {
    for (const server of file.sortedEmbeds || []) {
      try {
        const raw = Buffer.from(server.link, "base64");
        const decipher = crypto.createDecipheriv("aes-256-cbc", key, raw.subarray(0, 16));
        const plain = Buffer.concat([decipher.update(raw.subarray(16)), decipher.final()]).toString("utf8").replace(/`/g, "").trim();
        if (plain.startsWith("http")) links.push({
          name: `${file.video_language}/${server.servername}`,
          url: normalizeHosts ? fixHost(plain) : plain,
        });
      } catch {}
    }
  }
  return { links, anubis };
}

/** Resuelve el reto pg_challenge de vimeos y devuelve datos + credencial HLS. */
async function vimeosResolve(embedUrl, referer) {
  const first = await get(embedUrl, { Referer: referer, "Cache-Control": "no-cache" });
  let html = first.text;
  const form = html.match(
    /<form\b[^>]*\bid=["']playback["'][^>]*>[\s\S]*?<\/form>/i,
  )?.[0];

  let challengeStatus = first.status;
  if (form) {
    const openingTag = form.match(/^<form\b[^>]*>/i)?.[0] || "";
    const actionValue = htmlAttribute(openingTag, "action");
    if (!actionValue) throw new Error("vimeos: formulario sin action");
    const action = new URL(decodeHtmlEntities(actionValue), embedUrl).href;

    const fields = new URLSearchParams();
    for (const tag of form.match(/<input\b[^>]*>/gi) || []) {
      const name = htmlAttribute(tag, "name");
      if (!name || htmlAttribute(tag, "disabled") !== null) continue;
      const type = (htmlAttribute(tag, "type") || "text").toLowerCase();
      if (
        (type === "checkbox" || type === "radio") &&
        htmlAttribute(tag, "checked") === null
      ) {
        continue;
      }
      fields.append(
        decodeHtmlEntities(name),
        decodeHtmlEntities(htmlAttribute(tag, "value") || ""),
      );
    }
    if (!fields.get("pg_challenge")) throw new Error("vimeos: formulario sin pg_challenge");

    const submitted = await retry(async () => {
      const r = await fetch(action, {
        method: "POST",
        headers: {
          "User-Agent": UA,
          "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
          Referer: embedUrl,
          Origin: new URL(action).origin,
          "Cache-Control": "no-cache",
          ...(cookiesFor(action) ? { Cookie: cookiesFor(action) } : {}),
        },
        body: fields,
      });
      absorbCookies(action, r);
      return {
        status: r.status,
        url: r.url,
        headers: r.headers,
        text: await r.text(),
      };
    });
    challengeStatus = submitted.status;
    if (submitted.status < 200 || submitted.status >= 300) {
      throw new Error(`vimeos: POST del reto devolvio ${submitted.status}`);
    }
    html = submitted.text;
  }

  const response = jsonObjectAfter(html, "window.VIDAPI_CF_STREAM_RESPONSE");
  if (response?.data) {
    const config = jsonObjectAfter(html, "const CONFIG");
    const credential = config?.pgRuntimeGrant?.credential || null;
    return { data: response.data, credential, challengeStatus };
  }

  // Formato actual: el reproductor entrega una URL firmada y una credencial
  // que el CDN exige en `X-XVS-Playback`.
  const grant = jsonObjectAfter(html, "XVSPlaybackGuard.create");
  if (grant?.url && grant?.credential) {
    return {
      data: { stream_urls: [grant.url] },
      credential: grant.credential,
      challengeStatus,
    };
  }

  // Formato antiguo P.A.C.K.E.R.
  const unpacked = UNPACK(html);
  if (!unpacked) return null;
  const files = [...unpacked.matchAll(/file\s*:\s*"(https?:\/\/[^"]+)"/g)].map((m) => m[1]);
  const m3u8 = files.find((f) => f.includes(".m3u8"));
  return m3u8
    ? { data: { stream_urls: [m3u8] }, credential: null, challengeStatus }
    : null;
}

/** Resuelve la respuesta actual de vimeos, incluido su formulario anti-bot. */
async function vimeosData(embedUrl, referer) {
  return (await vimeosResolve(embedUrl, referer))?.data || null;
}

/** Resuelve un reproductor vimeos (P.A.C.K.E.R) al m3u8. */
async function vimeosM3u8(embedUrl, referer) {
  const data = await vimeosData(embedUrl, referer);
  return data?.stream_urls?.find((url) => url.includes(".m3u8")) || null;
}

/** Resuelve la playlist HLS directa de un reproductor Nuupload. */
async function resolveNupload(pageUrl) {
  const page = await get(pageUrl, { Referer: "https://nupload.my/" });
  const arrayMatch = page.text.match(/var\s+\w+\s*=\s*(\[[^\]]+\]);/);
  const offset = Number(page.text.match(
    /String\.fromCharCode\(parseInt\(atob\(value\)\.replace\(\/\\D\/g,''\)\)\s*-\s*(\d+)\)/,
  )?.[1]);
  const session = page.text.match(/var\s+sesz\s*=\s*["']([^"']+)/)?.[1];
  if (!arrayMatch || !offset || !session) return null;
  let source = "";
  for (const value of JSON.parse(arrayMatch[1])) {
    const digits = Buffer.from(value, "base64").toString("utf8").replace(/\D/g, "");
    if (!digits) return null;
    source += String.fromCharCode(Number(digits.slice(0, 9)) - offset);
  }
  if (!source.startsWith("http")) return null;
  return `${source}${source.includes("?") ? "&" : "?"}s=${session}`;
}

/** Normaliza los dominios rotados a los que los extractores de CloudStream conocen. */
function fixHost(url) {
  return url
    .replace("https://morencius.com", "https://vidhidepro.com")
    .replace("https://minochinos.com", "https://vidhidepro.com")
    .replace("https://mivalyo.com", "https://vidhidepro.com")
    .replace("https://dinisglows.com", "https://vidhidepro.com")
    .replace("https://dhtpre.com", "https://vidhidepro.com")
    .replace("https://hglink.to", "https://streamwish.to")
    .replace("https://swdyu.com", "https://streamwish.to")
    .replace("https://cybervynx.com", "https://streamwish.to")
    .replace("https://dumbalag.com", "https://streamwish.to")
    .replace("https://filemoon.link", "https://filemoon.sx")
    .replace("https://sblona.com", "https://watchsb.com")
    .replace("https://lulu.st", "https://lulustream.com")
    .replace("https://uqload.io", "https://uqload.com")
    .replace("https://do7go.com", "https://dood.la");
}

// --------------------------------------------------------------------- main

const ALL = {
  sololatino: verifySoloLatino,
  flixlatam: verifyFlixLatam,
  pelisplushd: verifyPelisPlusHD,
  gnula: () => verifyFastApi("Gnula", "https://gnula.la", "https://gnula.la/wp-api/v1", "https://gnula.la/wp-content/uploads"),
  cinecalidad: () => verifyFastApi("Cinecalidad", "https://cinecalidad.org", "https://cinecalidad.org/wp-api/v1", "https://cinecalidad.org/wp-content/uploads"),
  animeonline: verifyAnimeOnline,
  gnulaone: verifyVerGnula,
  verpeliculasultra: verifyVerPeliculasUltra,
  flixcorn: verifyFlixCorn,
  latanime: verifyLatanime,
  serieslan: verifySeriesLan,
};

const args = process.argv.slice(2);
const selected = args.length ? args : Object.keys(ALL);
let skippedProviders = 0;
for (const name of selected) {
  const fn = ALL[name];
  if (!fn) { console.log(`proveedor desconocido: ${name}`); continue; }
  try {
    await fn();
  } catch (e) {
    if (e instanceof NetworkBlocked || isNetworkError(e)) {
      // El sitio no es accesible desde esta red: no esta roto, pero aqui no
      // se puede comprobar. Se omite con el motivo claro.
      skippedProviders++;
      skip(`${name}: ${e.message}`);
      info("       el sitio no es accesible desde esta red; no se puede comprobar aqui");
      if (process.env.CI) console.log(`::warning::${name}: ${e.message}`);
    } else {
      fail(`${name}: excepcion ${e.message}`);
    }
  }
}

console.log(`\n${checks - failures}/${checks} comprobaciones correctas`);
if (skipped) console.log(`${skipped} comprobaciones omitidas (Cloudflare o red bloqueada)`);
if (skippedProviders) {
  console.log(`${skippedProviders} proveedores sin comprobar (sitio inaccesible desde esta red)`);
}
// Si casi todo se omite, la red del runner no es fiable: eso si es un fallo
// del entorno de pruebas y no puede validar la publicacion.
const maxSkipped = selected.length > 2 ? Math.max(2, Math.floor(selected.length / 3)) : selected.length;
if (skippedProviders > maxSkipped) {
  fail(`red: ${skippedProviders} proveedores no se han podido comprobar desde esta red`);
}
if (failures) console.log(`${failures} FALLOS`);
process.exitCode = failures ? 1 : 0;
