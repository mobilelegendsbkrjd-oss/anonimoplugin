// Prepara un conjunto publicable de extensiones.
//
// 1. Copia cada .cs3 generado por Gradle a un directorio limpio.
// 2. Recalcula fileHash y fileSize DESDE esos mismos bytes.
// 3. Genera las URLs con cache busting y copia repo.json.
//
// Uso:
//   node tools/prepare-build.mjs build/plugins.json validated-build

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const root = process.cwd();
const manifestPath = path.resolve(root, process.argv[2] || "build/plugins.json");
const outputDir = path.resolve(root, process.argv[3] || "validated-build");
const repository = process.env.GITHUB_REPOSITORY || "Anonimo-00/MiPlugin";

const list = JSON.parse(
  fs.readFileSync(manifestPath, "utf8").replace(/^\uFEFF/, ""),
);
if (!Array.isArray(list) || list.length === 0) {
  throw new Error("plugins.json no contiene plugins");
}

fs.rmSync(outputDir, { recursive: true, force: true });
fs.mkdirSync(outputDir, { recursive: true });

const modules = fs
  .readdirSync(root, { withFileTypes: true })
  .filter((entry) => entry.isDirectory())
  .map((entry) => entry.name)
  .filter((name) => fs.existsSync(path.join(root, name, "build.gradle.kts")));

const artifacts = new Map();
for (const module of modules) {
  const buildDir = path.join(root, module, "build");
  if (!fs.existsSync(buildDir)) continue;
  for (const entry of fs.readdirSync(buildDir, { withFileTypes: true })) {
    if (!entry.isFile() || !entry.name.endsWith(".cs3")) continue;
    const artifact = path.join(buildDir, entry.name);
    if (artifacts.has(entry.name)) {
      throw new Error(`Hay mas de un artefacto llamado ${entry.name}`);
    }
    artifacts.set(entry.name, artifact);
  }
}

for (const item of list) {
  const name = `${item.internalName}.cs3`;
  const source = artifacts.get(name);
  if (!source) {
    throw new Error(`No se encontro el artefacto ${name}; ejecuta make antes de preparar`);
  }

  const destination = path.join(outputDir, name);
  fs.copyFileSync(source, destination);

  const bytes = fs.readFileSync(destination);
  const hash = crypto.createHash("sha256").update(bytes).digest("hex");
  item.fileHash = `sha256-${hash}`;
  item.fileSize = bytes.length;
  item.url =
    `https://raw.githubusercontent.com/${repository}/builds/${name}` +
    `?v=${hash}`;
}

fs.writeFileSync(
  path.join(outputDir, "plugins.json"),
  JSON.stringify(list, null, 4) + "\n",
  "utf8",
);

const repoJson = path.join(root, "repo.json");
if (fs.existsSync(repoJson)) {
  fs.copyFileSync(repoJson, path.join(outputDir, "repo.json"));
}

console.log(
  `Preparados ${list.length} plugins en ${path.relative(root, outputDir) || "."}`,
);
