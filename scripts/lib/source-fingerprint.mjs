// SPDX-License-Identifier: Apache-2.0
import { createHash } from "node:crypto";
import { readdirSync, readFileSync, statSync } from "node:fs";
import { relative, resolve } from "node:path";

const excludedDirectories = new Set([
  "node_modules", "target", "dist", ".next", ".wrangler", ".playwright-cli",
  "evidence",
]);

function collect(root, entry, files) {
  const absolute = resolve(root, entry);
  const stat = statSync(absolute);
  if (stat.isDirectory()) {
    if (excludedDirectories.has(entry.split("/").at(-1))) return;
    for (const child of readdirSync(absolute).sort()) collect(root, `${entry}/${child}`, files);
  } else if (stat.isFile()) {
    files.push(absolute);
  }
}

export function fingerprint(root, entries) {
  const absoluteRoot = resolve(root);
  const files = [];
  for (const entry of [...entries].sort()) collect(absoluteRoot, entry, files);
  files.sort((left, right) => relative(absoluteRoot, left).localeCompare(relative(absoluteRoot, right)));
  const hash = createHash("sha256");
  for (const file of files) {
    hash.update(relative(absoluteRoot, file));
    hash.update("\0");
    hash.update(readFileSync(file));
    hash.update("\0");
  }
  return { algorithm: "sha256", value: hash.digest("hex"), fileCount: files.length };
}

export function latestMigrationVersion(root) {
  const migrationDirectory = resolve(root, "services/ontogate-api/src/main/resources/db/migration");
  const versions = readdirSync(migrationDirectory)
    .map((file) => Number(file.match(/^V(\d+)__.*\.sql$/)?.[1] || 0))
    .filter((version) => version > 0);
  if (versions.length === 0) throw new Error("No Flyway migrations found for product evidence binding");
  return Math.max(...versions);
}

export function productExecutionBinding(root) {
  return {
    apiSourceFingerprint: fingerprint(root, API_SOURCE_ENTRIES),
    migrationVersion: latestMigrationVersion(root),
    capturedAfterExecution: true,
  };
}

export function matchesProductExecutionBinding(binding, expectedFingerprint, expectedMigrationVersion) {
  return binding?.required === true
    && binding?.capturedAfterExecution === true
    && binding?.apiSourceFingerprint?.algorithm === "sha256"
    && binding.apiSourceFingerprint.value === expectedFingerprint?.value
    && Number(binding.apiSourceFingerprint.fileCount) === Number(expectedFingerprint?.fileCount)
    && Number(binding?.migrationVersion) === Number(expectedMigrationVersion);
}

export const WEB_SOURCE_ENTRIES = [
  "studio-web/app", "studio-web/worker", "studio-web/public",
  "studio-web/package.json", "studio-web/package-lock.json",
  "studio-web/vite.config.ts", "studio-web/next.config.ts",
];

export const API_SOURCE_ENTRIES = [
  "services/ontogate-api/pom.xml", "services/ontogate-api/src/main",
];
