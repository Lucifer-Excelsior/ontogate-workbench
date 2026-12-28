// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import test from "node:test";
import { mkdtemp, cp, readFile, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { isSafePackagePath, validateOntologyPackage } from "../scripts/validate-ontology-package.mjs";

const fixture = resolve("examples/industry-chain/ontology-package");
const complianceFixture = resolve("examples/standard-compliance/ontology-package");

test("accepts the reference ontology package", async () => {
  const result = await validateOntologyPackage(fixture);
  assert.deepEqual(result.errors, []);
  assert.equal(result.valid, true);
});

test("accepts a structurally different standard-compliance package", async () => {
  const result = await validateOntologyPackage(complianceFixture);
  assert.deepEqual(result.errors, []);
  assert.equal(result.valid, true);
  assert.equal(result.manifest.baseIri, "https://example.org/standard-compliance#");
});

test("rejects paths that can escape the package", () => {
  assert.equal(isSafePackagePath("../secret.ttl"), false);
  assert.equal(isSafePackagePath("tests/../../secret.ttl"), false);
  assert.equal(isSafePackagePath("/absolute.ttl"), false);
  assert.equal(isSafePackagePath("ontology.ttl"), true);
});

test("detects a modified release artifact", async () => {
  const temporary = await mkdtemp(join(tmpdir(), "ontology-package-"));
  await cp(fixture, temporary, { recursive: true });
  const ontologyPath = join(temporary, "ontology.ttl");
  const ontology = await readFile(ontologyPath, "utf8");
  await writeFile(ontologyPath, `${ontology}\n# unauthorized mutation\n`);
  const result = await validateOntologyPackage(temporary);
  assert.equal(result.valid, false);
  assert.ok(result.errors.includes("Digest mismatch: ontology.ttl"));
});

test("rejects manifests missing provenance, profiles, or bearing undocumented properties", async () => {
  const temporary = await mkdtemp(join(tmpdir(), "ontology-package-invalid-"));
  await cp(fixture, temporary, { recursive: true });
  const manifestPath = join(temporary, "manifest.json");
  const manifest = JSON.parse(await readFile(manifestPath, "utf8"));
  manifest.unexpectedField = true;
  manifest.profiles = ["INVALID-PROFILE"];
  delete manifest.provenance;
  await writeFile(manifestPath, JSON.stringify(manifest, null, 2));
  const result = await validateOntologyPackage(temporary);
  assert.equal(result.valid, false);
  assert.ok(result.errors.some((e) => e.includes("Unknown manifest property: unexpectedField")));
  assert.ok(result.errors.some((e) => e.includes("profiles must be a non-empty unique array")));
  assert.ok(result.errors.some((e) => e.includes("provenance object is required")));
});
