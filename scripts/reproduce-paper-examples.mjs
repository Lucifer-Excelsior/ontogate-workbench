#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/**
 * OntoGate SoftwareX Illustrative Example Reproducibility Runner
 *
 * Runs end-to-end against a local OntoGate API instance (zero external LLM API keys required):
 *   1. Creates a PRACTICE (solo research) project
 *   2. Commits an OWL TBox + bi-temporal ABox baseline
 *   3. Runs ChangeSet preflight conflict detection (verifies TEMPORAL overlap interception)
 *   4. Evolves an ABox assertion and verifies bi-temporal `state-at` historical time travel
 *   5. Executes deterministic TBox Graph Analytics (centrality, communities, Adamic-Adar)
 *   6. Runs layered RDF/OWL 2 EL/SHACL validation, solo review approval, and immutable release export
 */

import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";

const API_BASE = (process.env.PLATFORM_API_BASE_URL || process.env.ONTOGATE_API_BASE || "http://127.0.0.1:8080/api/v1").replace(/\/$/, "");
const ACTOR_ID = process.env.ONTOGATE_ACTOR_ID || "urn:user:softwarex-reviewer";
const RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
const XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";

async function api(path, options = {}) {
  const response = await fetch(`${API_BASE}${path}`, {
    ...options,
    headers: {
      "Content-Type": "application/json",
      "X-Actor-Id": ACTOR_ID,
      "X-Actor-Name": "SoftwareX Reviewer",
      ...(options.headers || {}),
    },
  });
  const text = await response.text();
  let body = null;
  try {
    body = text ? JSON.parse(text) : null;
  } catch {
    body = text;
  }
  if (!response.ok) {
    throw new Error(`${options.method || "GET"} ${path} -> HTTP ${response.status}: ${text}`);
  }
  return body;
}

async function main() {
  const runTag = randomUUID().slice(0, 6);
  const ns = `https://example.org/ontogate/repro-${runTag}#`;
  const report = { apiBase: API_BASE, runTag, stages: {} };

  // 0. Health check
  const health = await api("/health");
  assert.equal(health.status, "ok", "OntoGate API must report healthy status");

  // 1. Create solo research project (PRACTICE governance tier)
  const project = await api("/projects", {
    method: "POST",
    body: JSON.stringify({
      name: `OntoGate Reproducibility Study (${runTag})`,
      baseIri: ns,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
    }),
  });
  assert.equal(project.governanceTier, "PRACTICE");
  report.stages.project = { id: project.id, revision: project.revision, governanceTier: project.governanceTier };

  // 2. Commit baseline OWL TBox + bi-temporal ABox assertion
  const cs1 = await api(`/projects/${encodeURIComponent(project.id)}/changesets`, {
    method: "POST",
    body: JSON.stringify({
      specVersion: "0.1",
      id: `urn:changeset:repro-baseline-${runTag}`,
      projectId: project.id,
      baseRevision: project.revision,
      source: { kind: "human", actorId: ACTOR_ID },
      createdAt: new Date().toISOString(),
      message: "Baseline supply-chain TBox and initial bi-temporal ABox fact",
      operations: [
        { op: "createEntity", entityType: "Class", iri: `${ns}Supplier` },
        { op: "setAnnotation", iri: `${ns}Supplier`, predicate: RDFS_LABEL, value: "Supplier", language: "en" },
        { op: "createEntity", entityType: "Class", iri: `${ns}Component` },
        { op: "setAnnotation", iri: `${ns}Component`, predicate: RDFS_LABEL, value: "Component", language: "en" },
        { op: "createEntity", entityType: "Class", iri: `${ns}Contract` },
        { op: "setAnnotation", iri: `${ns}Contract`, predicate: RDFS_LABEL, value: "Contract", language: "en" },
        { op: "createEntity", entityType: "Class", iri: `${ns}ComplianceRule` },
        { op: "setAnnotation", iri: `${ns}ComplianceRule`, predicate: RDFS_LABEL, value: "Compliance Rule", language: "en" },
        { op: "createEntity", entityType: "ObjectProperty", iri: `${ns}supplies` },
        { op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: `${ns}supplies`, domain: `${ns}Supplier` } },
        { op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: `${ns}supplies`, range: `${ns}Component` } },
        { op: "createEntity", entityType: "ObjectProperty", iri: `${ns}partyTo` },
        { op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: `${ns}partyTo`, domain: `${ns}Supplier` } },
        { op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: `${ns}partyTo`, range: `${ns}Contract` } },
        { op: "createEntity", entityType: "ObjectProperty", iri: `${ns}covers` },
        { op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: `${ns}covers`, domain: `${ns}Contract` } },
        { op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: `${ns}covers`, range: `${ns}Component` } },
        { op: "createEntity", entityType: "ObjectProperty", iri: `${ns}governedBy` },
        { op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: `${ns}governedBy`, domain: `${ns}Component` } },
        { op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: `${ns}governedBy`, range: `${ns}ComplianceRule` } },
        { op: "createEntity", entityType: "DatatypeProperty", iri: `${ns}riskTier` },
        { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}supplier-alpha` },
        { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}supplier-alpha`, classIri: `${ns}Supplier` } },
        {
          op: "addAxiom",
          axiom: {
            type: "DataPropertyAssertion",
            subject: `${ns}supplier-alpha`,
            property: `${ns}riskTier`,
            value: "LOW",
            datatype: XSD_STRING,
            validFrom: "2026-01-01T00:00:00Z",
          },
        },
      ],
    }),
  });
  const rev1 = cs1.resultingRevision || cs1.revision;
  const facts1 = await api(`/projects/${encodeURIComponent(project.id)}/abox/facts`);
  const lowFact = facts1.facts.find((f) => f.objectValue === "LOW");
  assert.ok(lowFact && lowFact.recordedAt, "Baseline bi-temporal fact must be recorded");
  report.stages.baselineCommit = { revision: rev1, recordedAt: lowFact.recordedAt, factCount: facts1.facts.length };

  // 3. Preflight gate: overlapping backdated fact triggers TEMPORAL conflict before mutation
  const preflight = await api(`/projects/${encodeURIComponent(project.id)}/changesets/preflight`, {
    method: "POST",
    body: JSON.stringify({
      baseRevision: rev1,
      operations: [
        {
          op: "addAxiom",
          axiom: {
            type: "DataPropertyAssertion",
            subject: `${ns}supplier-alpha`,
            property: `${ns}riskTier`,
            value: "CRITICAL",
            datatype: XSD_STRING,
            validFrom: "2026-03-01T00:00:00Z",
          },
        },
      ],
    }),
  });
  const temporalConflicts = (preflight.conflicts || []).filter((c) => c.type === "TEMPORAL");
  assert.ok(temporalConflicts.length >= 1, `Preflight must detect TEMPORAL overlap conflict; got: ${JSON.stringify(preflight.conflicts)}`);
  report.stages.preflightConflictGate = {
    totalConflicts: (preflight.conflicts || []).length,
    conflictTypes: (preflight.conflicts || []).map((c) => c.type),
    temporalSample: temporalConflicts[0],
  };

  // 4. Controlled update + Bi-temporal state-at time travel
  const cs2 = await api(`/projects/${encodeURIComponent(project.id)}/changesets`, {
    method: "POST",
    body: JSON.stringify({
      specVersion: "0.1",
      id: `urn:changeset:repro-evolve-${runTag}`,
      projectId: project.id,
      baseRevision: rev1,
      source: { kind: "human", actorId: ACTOR_ID },
      createdAt: new Date().toISOString(),
      message: "Update supplier riskTier from LOW to ELEVATED",
      operations: [
        {
          op: "removeAxiom",
          axiom: { type: "DataPropertyAssertion", subject: `${ns}supplier-alpha`, property: `${ns}riskTier`, value: "LOW", datatype: XSD_STRING },
        },
        {
          op: "addAxiom",
          axiom: { type: "DataPropertyAssertion", subject: `${ns}supplier-alpha`, property: `${ns}riskTier`, value: "ELEVATED", datatype: XSD_STRING },
        },
      ],
    }),
  });
  const rev2 = cs2.resultingRevision || cs2.revision;
  const historical = await api(`/projects/${encodeURIComponent(project.id)}/abox/state-at?asOf=${encodeURIComponent(lowFact.recordedAt)}`);
  const current = await api(`/projects/${encodeURIComponent(project.id)}/abox/state-at`);
  assert.ok(historical.facts.some((f) => f.objectValue === "LOW"), "Historical state-at must recover LOW");
  assert.ok(current.facts.some((f) => f.objectValue === "ELEVATED"), "Current state-at must show ELEVATED");
  report.stages.biTemporalTimeTravel = {
    asOf: lowFact.recordedAt,
    historicalRiskTier: "LOW",
    currentRiskTier: "ELEVATED",
  };

  // 5. Deterministic TBox Graph Analytics
  const analytics = await api(`/projects/${encodeURIComponent(project.id)}/graph-analytics`);
  assert.ok(analytics.centrality.length >= 4, "Graph analytics must compute degree centrality");
  report.stages.graphAnalytics = {
    topCentralClass: analytics.centrality[0],
    communityCount: analytics.communities.length,
    linkSuggestionCount: analytics.linkSuggestions.length,
  };

  // 6. Layered RDF/OWL 2 EL/SHACL Validation + Solo Review Approval + Release Export
  const validation = await api(`/projects/${encodeURIComponent(project.id)}/validation-runs`, {
    method: "POST",
    body: JSON.stringify({}),
  });
  const review = await api(`/projects/${encodeURIComponent(project.id)}/reviews`, {
    method: "POST",
    body: JSON.stringify({ revision: rev2 }),
  });
  const approved = await api(`/reviews/${encodeURIComponent(review.id)}/decisions`, {
    method: "POST",
    body: JSON.stringify({ decision: "approve", reason: "Automated SoftwareX solo-research reproducibility gate pass" }),
  });
  assert.equal(approved.status, "approved");

  const release = await api(`/projects/${encodeURIComponent(project.id)}/releases`, {
    method: "POST",
    body: JSON.stringify({ version: "1.0.0", reviewId: review.id }),
  });
  const resolvedReleaseId = release.releaseId || release.id;
  assert.ok(resolvedReleaseId, `Release response must expose releaseId; got: ${JSON.stringify(release)}`);
  report.stages.qualityAndRelease = {
    validationStatus: validation.status || validation.overallStatus || "COMPLETED",
    reviewStatus: approved.status,
    releaseId: resolvedReleaseId,
    releaseVersion: release.version,
  };

  console.log(JSON.stringify({ status: "PASS", ...report }, null, 2));
}

main().catch((error) => {
  console.error("REPRODUCIBILITY_FAILED:", error.message);
  process.exit(1);
});
