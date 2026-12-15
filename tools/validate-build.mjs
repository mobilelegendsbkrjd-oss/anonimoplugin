// Valida que plugins.json describa exactamente los .cs3 de un directorio.
//
// Uso:
//   node tools/validate-build.mjs validated-build [version_esperada]

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const buildDir = path.resolve(process.cwd(), process.argv[2] || "validated-build");
const expectedVersion = process.argv[3] ? Number(process.argv[3]) : null;
const repository = process.env.GITHUB_REPOSITORY || "Anonimo-00/MiPlugin";
const manifestPath = path.join(buildDir, "plugins.json");
const list = JSON.parse(
  fs.readFileSync(manifestPath, "utf8").replace(/^\uFEFF/, ""),
);

if (!Array.isArray(list) || list.length === 0) {
  throw new Error("plugins.json esta vacio");
}

// CloudStream usa repo.json para registrar el repositorio. Un JSON invalido
// o una lista de manifiestos insegura impediria anadir el repositorio aunque
// los .cs3 fueran correctos, asi que se valida como parte del mismo paquete.
const repoPath = path.join(buildDir, "repo.json");
if (!fs.existsSync(repoPath)) {
  throw new Error("Falta repo.json en el conjunto publicable");
}
const repo = JSON.parse(
  fs.readFileSync(repoPath, "utf8").replace(/^\uFEFF/, ""),
);
if (!repo || typeof repo !== "object" || Array.isArray(repo)) {
  throw new Error("repo.json debe contener un objeto");
}
if (typeof repo.name !== "string" || !repo.name.trim()) {
  throw new Error("repo.json no contiene un nombre valido");
}
if (typeof repo.description !== "string" || !repo.description.trim()) {
  throw new Error("repo.json no contiene una descripcion valida");
}
if (repo.manifestVersion !== 1) {
  throw new Error(`repo.json tiene manifestVersion invalido: ${repo.manifestVersion}`);
}
for (const [field, value] of [["iconUrl", repo.iconUrl]]) {
  if (typeof value !== "string" || !value.startsWith("https://")) {
    throw new Error(`repo.json no contiene un ${field} HTTPS valido`);
  }
}
if (!Array.isArray(repo.pluginLists) || repo.pluginLists.length === 0) {
  throw new Error("repo.json no contiene pluginLists");
}
for (const url of repo.pluginLists) {
  if (typeof url !== "string" || !url.startsWith("https://")) {
    throw new Error(`repo.json contiene una URL no segura: ${url}`);
  }
}
const expectedPluginList =
  `https://raw.githubusercontent.com/${repository}/builds/plugins.json`;
if (!repo.pluginLists.includes(expectedPluginList)) {
  throw new Error(
    `repo.json no incluye el manifiesto esperado: ${expectedPluginList}`,
  );
}

const names = new Set();
for (const item of list) {
  const name = `${item.internalName}.cs3`;
  if (names.has(name)) throw new Error(`Plugin duplicado: ${name}`);
  names.add(name);
}

const artifactNames = fs
  .readdirSync(buildDir, { withFileTypes: true })
  .filter((entry) => entry.isFile() && entry.name.endsWith(".cs3"))
  .map((entry) => entry.name)
  .sort((a, b) => a.localeCompare(b));
const manifestNames = [...names].sort((a, b) => a.localeCompare(b));
const missing = manifestNames.filter((name) => !artifactNames.includes(name));
const extra = artifactNames.filter((name) => !manifestNames.includes(name));
if (missing.length > 0 || extra.length > 0) {
  throw new Error(
    `El conjunto .cs3 no coincide con plugins.json` +
      (missing.length > 0 ? `; faltan: ${missing.join(", ")}` : "") +
      (extra.length > 0 ? `; sobran: ${extra.join(", ")}` : ""),
  );
}

for (const item of list) {
  const name = `${item.internalName}.cs3`;
  const file = path.join(buildDir, name);
  const bytes = fs.readFileSync(file);
  const hash = crypto.createHash("sha256").update(bytes).digest("hex");

  if (item.fileHash !== `sha256-${hash}`) {
    throw new Error(`Hash invalido: ${name}`);
  }
  if (item.fileSize !== bytes.length) {
    throw new Error(
      `Tamano invalido: ${name} (${item.fileSize} != ${bytes.length})`,
    );
  }
  const cacheBusted = item.url.includes(`?v=${hash}`);
  const immutable = /\/[0-9a-f]{40}\//.test(item.url);
  if (!cacheBusted && !immutable) {
    throw new Error(`La URL no identifica de forma segura los bytes: ${name}`);
  }
  if (expectedVersion !== null && Number(item.version) !== expectedVersion) {
    throw new Error(
      `Version invalida: ${name} (${item.version} != ${expectedVersion})`,
    );
  }
}

console.log(
  `OK: ${list.length} plugins y repo.json; hashes, tamanos, URLs${
    expectedVersion === null ? "" : ` y version ${expectedVersion}`
  } coinciden`,
);
