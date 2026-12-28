// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import test from "node:test";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { validateSemanticChangeSet } from "../scripts/validate-semantic-changeset.mjs";

test("accepts the reference semantic change set", async () => {
  const changeSet = JSON.parse(await readFile(resolve("examples/industry-chain/change-set.json"), "utf8"));
  const result = validateSemanticChangeSet(changeSet);
  assert.deepEqual(result.errors, []);
  assert.equal(result.valid, true);
});

test("accepts the standard-compliance semantic change set", async () => {
  const changeSet = JSON.parse(await readFile(resolve("examples/standard-compliance/change-set.json"), "utf8"));
  const result = validateSemanticChangeSet(changeSet);
  assert.deepEqual(result.errors, []);
  assert.equal(result.valid, true);
});

test("requires model and evidence for an AI change set", () => {
  const result = validateSemanticChangeSet({
    specVersion: "0.1",
    id: "urn:changeset:ai-demo",
    projectId: "urn:project:demo",
    baseRevision: `sha256:${"0".repeat(64)}`,
    source: { kind: "ai", actorId: "urn:service:assistant" },
    createdAt: "2026-07-24T08:00:00Z",
    message: "AI suggestion",
    operations: [{ op: "createEntity", entityType: "Class", iri: "https://example.org#Thing" }]
  });
  assert.equal(result.valid, false);
  assert.ok(result.errors.includes("AI change set must declare model"));
  assert.ok(result.errors.includes("AI change set must provide evidence"));
});

test("rejects incomplete operations", () => {
  const result = validateSemanticChangeSet({
    specVersion: "0.1",
    id: "urn:changeset:broken",
    projectId: "urn:project:demo",
    baseRevision: `sha256:${"0".repeat(64)}`,
    source: { kind: "human", actorId: "urn:user:demo" },
    createdAt: "2026-07-24T08:00:00Z",
    message: "Broken rename",
    operations: [{ op: "renameIri", iri: "https://example.org#Old" }]
  });
  assert.equal(result.valid, false);
  assert.ok(result.errors.includes("operations[0] missing field: newIri"));
});

test("rejects malformed axiom types, missing axiom operands, and invalid SHACL shape payloads", () => {
  const badAxiom = validateSemanticChangeSet({
    specVersion: "0.1",
    id: "urn:changeset:bad-axiom",
    projectId: "urn:project:demo",
    baseRevision: `sha256:${"0".repeat(64)}`,
    createdAt: "2026-07-24T08:00:00Z",
    message: "Invalid axiom and shape",
    operations: [
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: "https://example.org#A" } },
      { op: "addShape", shape: { id: "https://example.org#Shape1", minCount: 3, maxCount: 1 } }
    ]
  });
  assert.equal(badAxiom.valid, false);
  assert.ok(badAxiom.errors.some((e) => e.includes("axiom missing field: superClass")));
  assert.ok(badAxiom.errors.some((e) => e.includes("shape.targetClass must be an absolute IRI")));
  assert.ok(badAxiom.errors.some((e) => e.includes("shape.minCount cannot exceed shape.maxCount")));
});
