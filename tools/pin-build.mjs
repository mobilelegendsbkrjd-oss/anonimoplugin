// Fija las URLs de los plugins a un commit inmutable de la rama builds.
//
// Uso:
//   node tools/pin-build.mjs validated-build/plugins.json validated-build <commit_sha>
//
// Asi el manifiesto puede quedarse cacheado sin que CloudStream descargue
// despues un .cs3 distinto del que describe.

import fs from "node:fs";
import path from "node:path";

const manifestPath = path.resolve(process.argv[2] || "build/plugins.json");
const buildDir = path.resolve(process.argv[3] || "validated-build");
const commit = (process.argv[4] || "").toLowerCase();
const repository = process.env.GITHUB_REPOSITORY || "Anonimo-00/MiPlugin";

if (!/^[0-9a-f]{40}$/.test(commit)) {
  throw new Error("Se necesita un SHA de commit valido");
}

const list = JSON.parse(
  fs.readFileSync(manifestPath, "utf8").replace(/^\uFEFF/, ""),
);
for (const item of list) {
  const name = `${item.internalName}.cs3`;
  if (!fs.existsSync(path.join(buildDir, name))) {
    throw new Error(`No se encontro ${name}`);
  }
  item.url =
    `https://raw.githubusercontent.com/${repository}/${commit}/${name}`;
}

fs.writeFileSync(manifestPath, JSON.stringify(list, null, 4) + "\n", "utf8");
console.log(`URLs fijadas al commit ${commit}`);
