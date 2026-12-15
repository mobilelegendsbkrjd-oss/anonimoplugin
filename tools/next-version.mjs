// Calcula la version de las extensiones que se debe publicar.
//
// La version nunca retrocede. El workflow de GitHub Actions incrementa su
// propio contador en cada ejecucion, pero una publicacion puede hacerse
// tambien a mano (o desde otro workflow) y desincronizar ese contador. Si la
// ejecucion actual tiene un numero menor o igual que el de la version ya
// publicada, se publica el siguiente.
//
// Uso: node tools/next-version.mjs [plugins.json] [numero_de_ejecucion]
//   plugins.json: manifiesto ya publicado (por defecto builds/plugins.json)
//   numero:       contador de la ejecucion (por defecto 0)
//
// Imprime por stdout el numero de version.

import fs from "node:fs";

const manifest = process.argv[2] || "builds/plugins.json";
const runNumber = Number(process.argv[3] || 0);

let published = 0;
if (fs.existsSync(manifest)) {
  try {
    const list = JSON.parse(
      fs.readFileSync(manifest, "utf8").replace(/^\uFEFF/, ""),
    );
    published = Math.max(0, ...list.map((item) => Number(item.version) || 0));
  } catch (e) {
    // Un manifiesto ilegible no puede bloquear la publicacion: se avisa y se
    // usa el numero de la ejecucion. El paso que valida los bytes publicables
    // sigue comprobando el manifiesto final.
    console.error(`aviso: no se pudo leer ${manifest}: ${e.message}`);
  }
}

const version = runNumber > published ? runNumber : published + 1;
console.log(version);
