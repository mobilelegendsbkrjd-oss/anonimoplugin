// Detecta que modulos/proveedores cambiaron en el commit actual.
//
// Lo usa GitHub Actions para ejecutar:
//   1. las tareas Gradle solo de los modulos afectados;
//   2. tools/verify.mjs solo contra los proveedores de contenido afectados.
//
// Salida normal (util para depurar localmente):
//   Modulos: AnimeOnlineProvider FlixCornProvider
//   Proveedores: animeonline flixcorn
//
// Con GITHUB_OUTPUT definido tambien escribe:
//   modules=...
//   providers=...

import { execFileSync } from "node:child_process";
import fs from "node:fs";

const moduleProviders = new Map([
  ["AnimeOnlineProvider", ["animeonline"]],
  ["CinecalidadProvider", ["cinecalidad"]],
  ["DlnaCasterPlugin", []],
  ["FlixCornProvider", ["flixcorn"]],
  ["FlixLatamProvider", ["flixlatam"]],
  ["GnulaProvider", ["gnula"]],
  ["HdfullProvider", []],
  ["LatanimeProvider", ["latanime"]],
  ["PelisPlusHDProvider", ["pelisplushd"]],
  ["SeriesLanProvider", ["serieslan"]],
  ["SoloLatinoProvider", ["sololatino"]],
  ["TimeFixPlugin", []],
  ["VerGnulaProvider", ["gnulaone"]],
  ["VerPeliculasUltraProvider", ["verpeliculasultra"]],
]);

const allModules = [...moduleProviders.keys()];
const allProviders = [
  "animeonline",
  "cinecalidad",
  "flixcorn",
  "flixlatam",
  "gnula",
  "gnulaone",
  "latanime",
  "pelisplushd",
  "serieslan",
  "sololatino",
  "verpeliculasultra",
];

const args = process.argv.slice(2);
const base = process.env.BASE_SHA || "HEAD~1";
const head = process.env.HEAD_SHA || "HEAD";

const git = (args) =>
  execFileSync("git", args, {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  }).replace(/\r/g, "").trim();

let changedFiles;
try {
  if (args[0] === "--cached") {
    // Cambios ya preparados para el commit; incluye archivos nuevos.
    changedFiles = git(["diff", "--cached", "--name-only", "HEAD"]);
  } else if (args[0] === "--working-tree") {
    changedFiles = git(["diff", "--name-only", "HEAD"]);
  } else {
    changedFiles = git([
      "diff",
      "--name-only",
      args[0] || base,
      args[1] || head,
    ]);
  }
  changedFiles = changedFiles
    .split("\n")
    .map((file) => file.trim())
    .filter(Boolean);
} catch {
  // En el primer commit no existe HEAD~1: se consideran todos los archivos.
  changedFiles = git(["ls-files"]).split("\n").filter(Boolean);
}

const selectedModules = new Set();
const selectedProviders = new Set();
let testEverything = false;

for (const file of changedFiles) {
  const topLevel = file.split("/")[0];

  if (moduleProviders.has(topLevel)) {
    selectedModules.add(topLevel);
    for (const provider of moduleProviders.get(topLevel)) {
      selectedProviders.add(provider);
    }
  }

  // Un cambio compartido puede alterar cualquier proveedor. Lo mismo ocurre
  // al tocar la configuracion global, el workflow o el verificador.
  if (
    file.startsWith("shared/") ||
    file.startsWith(".github/") ||
    file === "build.gradle.kts" ||
    file === "settings.gradle.kts" ||
    file === "gradle.properties" ||
    file === "tools/verify.mjs" ||
    file === "tools/changed-modules.mjs"
  ) {
    testEverything = true;
  }
}

if (testEverything) {
  for (const module of allModules) selectedModules.add(module);
  for (const provider of allProviders) selectedProviders.add(provider);
}

const modules = allModules.filter((module) => selectedModules.has(module));
const providers = allProviders.filter((provider) => selectedProviders.has(provider));

console.log(`Cambios: ${changedFiles.length}`);
console.log(`Modulos: ${modules.join(" ") || "(ninguno)"}`);
console.log(`Proveedores: ${providers.join(" ") || "(ninguno)"}`);

if (process.env.GITHUB_OUTPUT) {
  fs.appendFileSync(
    process.env.GITHUB_OUTPUT,
    `modules=${modules.join(" ")}\nproviders=${providers.join(" ")}\n`,
    "utf8",
  );
}
