// Genera un mensaje de commit convencional en espanol a partir de los
// archivos ya preparados para publicar.
//
// Uso:
//   node tools/commit-message.mjs
//
// Si no se pasan archivos, usa git diff --cached --name-only HEAD.

import { execFileSync } from "node:child_process";
import fs from "node:fs";

const explicitFiles = process.argv.slice(2);
const files = explicitFiles.length
  ? explicitFiles
  : execFileSync("git", ["diff", "--cached", "--name-only", "HEAD"], {
      encoding: "utf8",
    })
      .replace(/\r/g, "")
      .split("\n")
      .map((file) => file.trim())
      .filter(Boolean);

const moduleNames = fs
  .readdirSync(process.cwd(), { withFileTypes: true })
  .filter((entry) => entry.isDirectory())
  .map((entry) => entry.name)
  .filter((name) => fs.existsSync(`${name}/build.gradle.kts`));

const changedModules = moduleNames.filter((module) =>
  files.some((file) => file.startsWith(`${module}/`)),
);
const sharedChanged = files.some((file) => file.startsWith("shared/"));
const providerChanged = sharedChanged || changedModules.length > 0;
const docsOnly =
  files.length > 0 && files.every((file) => /(^|\/)(README|CHANGELOG)(\.|$)/i.test(file));

const shortName = (module) =>
  module
    .replace(/Provider$/, "")
    .replace(/Plugin$/, "")
    .replace(/([a-z0-9])([A-Z])/g, "$1 $2");

if (docsOnly) {
  console.log("docs: actualizar la documentacion del proyecto");
} else if (providerChanged) {
  const names = changedModules.map(shortName);
  if (sharedChanged && names.length === 0) names.push("codigo compartido");
  if (names.length > 3) {
    const count = changedModules.length || names.length;
    console.log(`fix(proveedores): actualizar ${count} extensiones`);
  } else {
    const visible = names.slice(0, 3);
    const scope = changedModules.length === 1
      ? visible[0].toLowerCase().replace(/\s+/g, "-")
      : sharedChanged && changedModules.length === 0
        ? "shared"
        : "proveedores";
    const summary = visible.length ? visible.join(", ") : "proveedores";
    console.log(`fix(${scope}): actualizar ${summary}`);
  }
} else if (
  files.some(
    (file) =>
      file.startsWith(".github/") ||
      file.startsWith("tools/") ||
      file === "build.gradle.kts" ||
      file === "settings.gradle.kts" ||
      file === ".gitignore" ||
      file === "publicar.ps1",
  )
) {
  console.log("chore(ci): robustecer pruebas y publicacion automatica");
} else {
  console.log("chore: actualizar la configuracion del repositorio");
}
