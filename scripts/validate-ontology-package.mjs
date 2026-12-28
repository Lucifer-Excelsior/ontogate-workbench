#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
import { createHash } from "node:crypto";
import { readFile, stat } from "node:fs/promises";
import { resolve, relative, isAbsolute, sep } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

const ALLOWED_MANIFEST_KEYS = new Set([
  "specVersion",
  "id",
  "name",
  "version",
  "baseIri",
  "versionIri",
  "createdAt",
  "languages",
  "profiles",
  "entrypoints",
  "dependencies",
  "integrity",
  "provenance",
  "qualityEvidence",
]);

const ALLOWED_PROFILES = new Set([
  "RDF-1.1",
  "RDFS-1.1",
  "OWL-2-EL",
  "OWL-2-QL",
  "OWL-2-RL",
  "OWL-2-DL",
  "SHACL-1.0-Core",
  "SPARQL-1.1",
]);

const ALLOWED_ENTRYPOINT_KEYS = new Set([
  "ontology",
  "shapes",
  "examples",
  "provenance",
  "timeline",
  "tests",
  "documentation",
]);

const SEMVER_PATTERN = /^[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?$/;
const LANG_TAG_PATTERN = /^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*$/;

function isAbsoluteIri(value) {
  return typeof value === "string" && /^[A-Za-z][A-Za-z0-9+.-]*:\S+$/.test(value);
}

function isValidIsoDateTime(value) {
  return typeof value === "string" && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(value) && !Number.isNaN(Date.parse(value));
}

export function isSafePackagePath(value) {
  if (typeof value !== "string" || value.length === 0 || isAbsolute(value) || value.includes("\\")) return false;
  return !value.split("/").includes("..");
}

export async function validateOntologyPackage(packageDir) {
  const root = resolve(packageDir);
  const errors = [];
  let manifest;

  try {
    manifest = JSON.parse(await readFile(resolve(root, "manifest.json"), "utf8"));
  } catch (error) {
    return { valid: false, errors: [`Unable to read or parse manifest.json: ${error.message}`] };
  }

  if (!manifest || typeof manifest !== "object" || Array.isArray(manifest)) {
    return { valid: false, errors: ["manifest.json must be a JSON object"] };
  }
  for (const key of Object.keys(manifest)) {
    if (!ALLOWED_MANIFEST_KEYS.has(key)) errors.push(`Unknown manifest property: ${key}`);
  }
  if (manifest.specVersion !== "0.1") errors.push("specVersion must be 0.1");
  if (!isAbsoluteIri(manifest.id) || !SEMVER_PATTERN.test(String(manifest.version ?? "")) || !isAbsoluteIri(manifest.baseIri) || !isAbsoluteIri(manifest.versionIri)) {
    errors.push("Missing or invalid package id, version, baseIri, or versionIri");
  }
  if (!isValidIsoDateTime(manifest.createdAt)) errors.push("createdAt must be a valid RFC 3339 date-time");
  if (!manifest.name || typeof manifest.name !== "object" || Array.isArray(manifest.name) || Object.keys(manifest.name).length === 0 || Object.values(manifest.name).some((v) => typeof v !== "string" || v.trim().length === 0)) {
    errors.push("name must be a non-empty localized string map");
  }
  if (!Array.isArray(manifest.languages) || manifest.languages.length === 0 || new Set(manifest.languages).size !== manifest.languages.length || manifest.languages.some((l) => !LANG_TAG_PATTERN.test(String(l)))) {
    errors.push("languages must be a non-empty unique array of BCP-47 tags");
  }
  if (!Array.isArray(manifest.profiles) || manifest.profiles.length === 0 || new Set(manifest.profiles).size !== manifest.profiles.length || manifest.profiles.some((p) => !ALLOWED_PROFILES.has(p))) {
    errors.push("profiles must be a non-empty unique array of supported W3C semantic profiles");
  }
  if (!manifest.entrypoints || typeof manifest.entrypoints !== "object" || Array.isArray(manifest.entrypoints)) {
    errors.push("entrypoints object is required");
  } else {
    for (const key of Object.keys(manifest.entrypoints)) {
      if (!ALLOWED_ENTRYPOINT_KEYS.has(key)) errors.push(`Unknown entrypoints property: ${key}`);
    }
    if (!manifest.entrypoints.ontology) errors.push("entrypoints.ontology is required");
  }
  if (!manifest.integrity || typeof manifest.integrity !== "object" || Array.isArray(manifest.integrity) || Object.keys(manifest.integrity).length === 0) {
    errors.push("integrity map is required");
  }
  if (!manifest.provenance || typeof manifest.provenance !== "object" || Array.isArray(manifest.provenance)) {
    errors.push("provenance object is required");
  } else {
    for (const key of Object.keys(manifest.provenance)) {
      if (!["generatedBy", "changeSet", "approvedBy"].includes(key)) errors.push(`Unknown provenance property: ${key}`);
    }
    if (!isAbsoluteIri(manifest.provenance.generatedBy) || !isAbsoluteIri(manifest.provenance.changeSet)) {
      errors.push("provenance.generatedBy and provenance.changeSet must be URIs");
    }
    const approved = manifest.provenance.approvedBy;
    if (!Array.isArray(approved) || approved.length === 0 || new Set(approved).size !== approved.length || approved.some((a) => !isAbsoluteIri(a))) {
      errors.push("provenance.approvedBy must be a non-empty unique array of URIs");
    }
  }

  const entrypointPaths = [
    manifest.entrypoints?.ontology,
    manifest.entrypoints?.shapes,
    manifest.entrypoints?.examples,
    manifest.entrypoints?.provenance,
    manifest.entrypoints?.timeline,
    manifest.entrypoints?.documentation,
    ...(manifest.entrypoints?.tests ?? []),
  ].filter(Boolean);

  for (const path of entrypointPaths) {
    if (!isSafePackagePath(path)) {
      errors.push(`Unsafe entrypoint path: ${path}`);
      continue;
    }
    const absolute = resolve(root, path);
    const rel = relative(root, absolute);
    if (rel.startsWith(`..${sep}`) || rel === "..") {
      errors.push(`Entrypoint path escapes package directory: ${path}`);
      continue;
    }
    try {
      const info = await stat(absolute);
      if (!info.isFile()) errors.push(`Entrypoint is not a regular file: ${path}`);
    } catch {
      errors.push(`Missing entrypoint file: ${path}`);
    }
    if (!manifest.integrity?.[path]) errors.push(`Missing integrity digest for entrypoint: ${path}`);
  }

  for (const [path, expected] of Object.entries(manifest.integrity ?? {})) {
    if (!isSafePackagePath(path)) {
      errors.push(`Unsafe integrity path: ${path}`);
      continue;
    }
    if (!/^[a-f0-9]{64}$/.test(String(expected))) {
      errors.push(`Invalid SHA-256 digest format: ${path}`);
      continue;
    }
    try {
      const bytes = await readFile(resolve(root, path));
      const actual = createHash("sha256").update(bytes).digest("hex");
      if (actual !== expected) errors.push(`Digest mismatch: ${path}`);
    } catch {
      errors.push(`Unable to hash file: ${path}`);
    }
  }

  return { valid: errors.length === 0, errors, manifest };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const packageDir = process.argv[2];
  if (!packageDir) {
    console.error("Usage: node scripts/validate-ontology-package.mjs <package-directory>");
    process.exit(2);
  }
  const result = await validateOntologyPackage(packageDir);
  if (!result.valid) {
    console.error(result.errors.join("\n"));
    process.exit(1);
  }
  console.log(`Ontology package valid: ${result.manifest.id}@${result.manifest.version}`);
}
