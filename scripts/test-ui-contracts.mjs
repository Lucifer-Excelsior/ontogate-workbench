#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/**
 * Live 6-Stage UI-Payload Contract Verification Suite (`npm run test:ui-contracts`).
 *
 * Replays the EXACT JSON/FormData payloads emitted by `@ontogate-workbench/studio-web` Stages 01–06
 * directly against the live PostgreSQL-backed `ontogate-api` and asserts every response HTTP
 * status and every DTO field consumed by the React UI components.
 */

import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const API = (process.env.PLATFORM_API_BASE_URL || "http://127.0.0.1:8080/api/v1").replace(/\/$/, "");
const EVAL_DB_URL = process.env.ONTOGATE_EVAL_DB_URL || "jdbc:postgresql://postgres:5432/ontogate";
const PYTHON_BIN = process.env.ONTOGATE_PYTHON_BIN || "python3";
const HEADERS = {
  "X-Actor-Id": "urn:user:local-owner",
  "X-Actor-Name": "Local Maintainer",
  "X-Tenant-Id": "urn:tenant:local",
  "X-Organization-Id": "urn:organization:local",
};
const recordedTrace = [];

async function req(path, opts = {}) {
  const isForm = opts.body instanceof FormData;
  const method = (opts.method || "GET").toUpperCase();
  const headers = {
    ...HEADERS,
    ...(isForm ? {} : opts.body ? { "Content-Type": "application/json" } : {}),
    ...(opts.headers || {}),
  };
  const res = await fetch(`${API}${path}`, { ...opts, headers });
  const text = await res.text();
  let json = null;
  let hasJsonResponse = false;
  try {
    if (text.length > 0 && (res.headers.get("content-type") || "").includes("json")) {
      json = JSON.parse(text);
      hasJsonResponse = true;
    } else {
      json = JSON.parse(text);
      hasJsonResponse = true;
    }
  } catch {
    // non-JSON response (Turtle / RDF/XML / ZIP / 204)
  }
  let requestJson = null;
  let hasJsonRequest = false;
  if (!isForm && typeof opts.body === "string" && opts.body.length > 0) {
    try {
      requestJson = JSON.parse(opts.body);
      hasJsonRequest = true;
    } catch {
      // non-JSON body
    }
  }
  recordedTrace.push({
    method,
    path,
    status: res.status,
    responseContentType: res.headers.get("content-type") || "",
    hasJsonRequest,
    requestJson,
    hasJsonResponse,
    responseJson: json,
  });
  return { status: res.status, ok: res.ok, text, json, headers: res.headers };
}

async function main() {
  const tag = randomUUID().slice(0, 6);
  const ns = `https://example.org/ui-contract-${tag}#`;
  const checks = [];

  // Stage 01: Create unified Solution + Project (`workspace-overview.tsx`)
  const s1 = await req("/solutions", {
    method: "POST",
    body: JSON.stringify({
      name: `UI Contract ${tag}`,
      summary: "End-to-end 6-stage UI contract test",
      businessGoal: "Verify every UI form payload against live backend DTOs",
      category: "Research",
      targetUsers: "Ontology Engineers & Researchers",
      baseIri: ns,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
      capabilityQuestions: [{ question: "Which sensors exist?", acceptanceCriteria: "Deterministic rows" }],
    }),
  });
  assert.equal(s1.status, 201, `Stage 01 POST /solutions failed: ${s1.text}`);
  const sid = s1.json.solution.id;
  const pid = s1.json.solution.ontologyProjectId;
  let draft = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json;
  const rev0 = draft.revision;
  checks.push("S01:create-workspace");

  // Stage 01/02: RDF Import with MERGE (`workspace-overview.tsx` & `ontology-source-diff-panel.tsx`)
  const ttlSample = `@prefix owl: <http://www.w3.org/2002/07/owl#> .
@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
@prefix ex: <${ns}> .
ex:Sensor a owl:Class ; rdfs:label "Sensor"@en .
ex:serialCode a owl:DatatypeProperty ; rdfs:label "serialCode"@en .
ex:sensor-01 a owl:NamedIndividual , ex:Sensor ; rdfs:label "Sensor 01"@en .
`;
  const impPre = await req(`/projects/${encodeURIComponent(pid)}/imports/preflight`, {
    method: "POST",
    body: JSON.stringify({ format: "TURTLE", content: ttlSample, baseRevision: draft.revision, conflictPolicy: "MERGE" }),
  });
  assert.equal(impPre.status, 200);
  assert.equal(impPre.json.valid, true);
  const impApply = await req(`/projects/${encodeURIComponent(pid)}/imports`, {
    method: "POST",
    body: JSON.stringify({ format: "TURTLE", content: ttlSample, baseRevision: draft.revision, conflictPolicy: "MERGE" }),
  });
  assert.equal(impApply.status, 201, `Stage 01/02 import failed: ${impApply.text}`);
  draft = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json;
  checks.push("S01/02:import-MERGE");

  // Stage 02: Export RDF_XML & JSON_LD + Semantic Diff (`ontology-source-diff-panel.tsx`)
  const expRdfXml = await req(`/projects/${encodeURIComponent(pid)}/exports?format=RDF_XML&revision=${encodeURIComponent(draft.revision)}`);
  assert.equal(expRdfXml.status, 200, `RDF_XML export failed: ${expRdfXml.text}`);
  assert.ok(expRdfXml.text.includes("rdf:RDF"));
  const expJsonLd = await req(`/projects/${encodeURIComponent(pid)}/exports?format=JSON_LD&revision=${encodeURIComponent(draft.revision)}`);
  assert.equal(expJsonLd.status, 200, `JSON_LD export failed: ${expJsonLd.text}`);
  const parsedJsonLd = JSON.parse(expJsonLd.text);
  assert.ok(
    parsedJsonLd && (parsedJsonLd["@context"] || parsedJsonLd["@graph"] || parsedJsonLd["@id"] || Array.isArray(parsedJsonLd)),
    "JSON_LD export must parse as valid JSON-LD with @context/@graph/@id",
  );
  const diff = await req(`/projects/${encodeURIComponent(pid)}/semantic-diff?fromRevision=${encodeURIComponent(rev0)}&toRevision=${encodeURIComponent(draft.revision)}`);
  assert.equal(diff.status, 200);
  assert.ok(Array.isArray(diff.json.added) && diff.json.added.length > 0, "SemanticDiff must return non-empty added array");
  assert.ok(Array.isArray(diff.json.removed));
  checks.push("S02:exports-and-semantic-diff");

  // Stage 02: Bi-Temporal Finite Window + ?includeBounded=true (`bitemporal-timeline-panel.tsx`)
  const csBt = await req(`/projects/${encodeURIComponent(pid)}/changesets?enforceGate=true`, {
    method: "POST",
    body: JSON.stringify({
      specVersion: "0.1",
      id: `urn:changeset:ui-bt-${tag}`,
      projectId: pid,
      baseRevision: draft.revision,
      source: { kind: "human", actorId: HEADERS["X-Actor-Id"] },
      createdAt: new Date().toISOString(),
      message: "Assert finite window fact",
      operations: [
        {
          op: "addAxiom",
          axiom: {
            type: "DataPropertyAssertion",
            subject: `${ns}sensor-01`,
            property: `${ns}serialCode`,
            value: "SN-2026-01",
            datatype: "http://www.w3.org/2001/XMLSchema#string",
            validFrom: "2026-01-01T00:00:00Z",
            validUntil: "2026-12-31T23:59:59Z",
          },
        },
      ],
    }),
  });
  assert.equal(csBt.status, 201, `Bi-temporal commit failed: ${csBt.text}`);
  draft = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json;
  const boundedFacts = await req(`/projects/${encodeURIComponent(pid)}/abox/facts?includeBounded=true`);
  assert.equal(boundedFacts.status, 200);
  assert.ok(boundedFacts.json.facts.some((f) => f.objectValue === "SN-2026-01" && f.validUntil), "includeBounded=true must return finite-window fact");
  checks.push("S02:bitemporal-includeBounded");

  // Stage 02: Non-Writing AI Proposal (`ontology-ai-proposals-panel.tsx`)
  const prop = await req(`/projects/${encodeURIComponent(pid)}/ai-change-proposals`, {
    method: "POST",
    body: JSON.stringify({
      baseRevision: draft.revision,
      title: "Add Actuator",
      instruction: "Introduce Actuator concept",
      model: "local-deterministic",
      evidence: ["ISO-13485 Section 7.6"],
      operations: [{ op: "createEntity", entityType: "Class", iri: `${ns}Actuator` }],
    }),
  });
  assert.equal(prop.status, 201);
  const dec = await req(`/ai-change-proposal-items/${encodeURIComponent(prop.json.items[0].id)}/decision`, {
    method: "POST",
    body: JSON.stringify({ accepted: true, reason: "Verified against evidence" }),
  });
  assert.equal(dec.status, 200);
  const app = await req(`/ai-change-proposals/${encodeURIComponent(prop.json.id)}/apply`, { method: "POST" });
  assert.equal(app.status, 200);
  draft = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json;
  checks.push("S02:ai-proposals");

  // Stage 03: Documents Upload -> Parse -> Extract -> Decide -> PROV-O -> Apply (`documents-page.tsx`)
  const fd = new FormData();
  fd.append("file", new Blob(["# Specification\nEvery Sensor monitors a Reactor with a serialCode.\n"], { type: "text/markdown" }), "spec.md");
  fd.append("title", "Sensor Spec");
  fd.append("language", "en");
  const docUp = await req(`/projects/${encodeURIComponent(pid)}/documents`, { method: "POST", body: fd });
  assert.equal(docUp.status, 201);
  const docId = docUp.json.asset.id;
  const parsed = await req(`/documents/${encodeURIComponent(docId)}/parse-runs`, { method: "POST" });
  assert.equal(parsed.status, 200);
  assert.ok(parsed.json.blocks.length >= 1);
  const ext = await req(`/documents/${encodeURIComponent(docId)}/extraction-batches`, {
    method: "POST",
    body: JSON.stringify({ configuration: {} }),
  });
  assert.equal(ext.status, 201);
  const batchId = ext.json.batch?.id || ext.json.id;
  assert.ok(batchId, "Extraction batch must expose batch.id");
  const fullBatch = await req(`/document-extraction-batches/${encodeURIComponent(batchId)}`);
  assert.equal(fullBatch.status, 200);
  assert.ok(fullBatch.json.candidates.length >= 1);
  const cand0 = fullBatch.json.candidates[0];
  assert.ok(cand0.candidateType && cand0.decision !== undefined);
  const decCand = await req(`/document-candidates/${encodeURIComponent(cand0.id)}/decision`, {
    method: "PATCH",
    body: JSON.stringify({ decision: "ACCEPTED", reason: "Verified against source block" }),
  });
  assert.equal(decCand.status, 200);
  const prov = await req(`/document-extraction-batches/${encodeURIComponent(batchId)}/provenance`);
  assert.equal(prov.status, 200);
  assert.ok(prov.text.includes("prov:"));
  const revBeforeBatch = draft.revision;
  const bPre = await req(`/document-extraction-batches/${encodeURIComponent(batchId)}/preflight`, { method: "POST" });
  assert.equal(bPre.status, 200);
  assert.equal(bPre.json.valid, true, `Document batch preflight must be valid: ${bPre.text}`);
  const bApp = await req(`/document-extraction-batches/${encodeURIComponent(batchId)}/apply`, { method: "POST" });
  assert.equal(bApp.status, 200);
  const revAfterBatch = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json.revision;
  assert.notEqual(revAfterBatch, revBeforeBatch, "Document batch apply must advance project revision");
  checks.push("S03:documents-batch-provo-apply");

  // Stage 04: Credentials -> PostgreSQL Data Source -> Profile -> Test -> Bind -> Discovery -> Mapping -> Graph -> SPARQL
  const cred = await req("/data-sources/credentials", {
    method: "POST",
    body: JSON.stringify({ alias: "LOCAL_DEMO", displayName: "Env Alias LOCAL_DEMO", status: "ACTIVE", description: "Local dev" }),
  });
  assert.equal(cred.status, 201, `POST /data-sources/credentials must return HTTP 201, got ${cred.status}: ${cred.text}`);
  const ds = await req("/data-sources", {
    method: "POST",
    body: JSON.stringify({
      name: `Local PG ${tag}`,
      resourceType: "DATABASE",
      category: "RESEARCH_DATA",
      tags: ["governed"],
      connectionMode: "READ_ONLY",
      endpoint: EVAL_DB_URL,
      description: "Live PostgreSQL contract check",
      mockPayload: "",
    }),
  });
  assert.equal(ds.status, 201);
  const prof = await req(`/data-sources/${encodeURIComponent(ds.json.id)}/connection-profile`, {
    method: "PUT",
    body: JSON.stringify({
      connectorKind: "POSTGRESQL",
      username: "ontogate",
      credentialAlias: "LOCAL_DEMO",
      databaseName: "ontogate",
      schemaName: "public",
      authType: "NONE",
      openapiUrl: "",
      connectTimeoutSeconds: 10,
    }),
  });
  assert.equal(prof.status, 200, `Stage 04 PUT connection-profile failed: ${prof.text}`);
  const ctest = await req(`/data-sources/${encodeURIComponent(ds.json.id)}/connection-tests`, { method: "POST" });
  assert.equal(ctest.status, 201);
  assert.equal(ctest.json.status, "PASSED", `Live PostgreSQL connection test must pass; got: ${ctest.text}`);
  assert.ok(ctest.json.executedAt && ctest.json.detail !== undefined, "ConnectionTest must expose executedAt and detail");
  const bind = await req(`/data-sources/${encodeURIComponent(ds.json.id)}/bindings`, {
    method: "POST",
    body: JSON.stringify({ solutionId: sid }),
  });
  assert.equal(bind.status, 201);
  const rid = bind.json.id;
  const disc = await req(`/solutions/${encodeURIComponent(sid)}/resources/${encodeURIComponent(rid)}/discoveries`, {
    method: "POST",
    body: JSON.stringify({ inlineDocument: "" }),
  });
  assert.equal(disc.status, 201);
  assert.ok(disc.json.fields.length > 0 && disc.json.fields[0].selector);
  const mapRes = await req(`/solutions/${encodeURIComponent(sid)}/mappings`, {
    method: "POST",
    body: JSON.stringify({
      resourceId: rid,
      sourceSelector: disc.json.fields[0].selector,
      targetIri: `${ns}serialCode`,
      mappingKind: "SCALAR",
      targetClassIri: `${ns}Sensor`,
    }),
  });
  assert.equal(mapRes.status, 201);
  const graph = await req(`/projects/${encodeURIComponent(pid)}/graph`);
  assert.equal(graph.status, 200);
  assert.ok(graph.json.nodes.some((n) => n.kind === "CLASS"), "Graph nodes must expose CLASS kind");
  const sparql = await req(`/projects/${encodeURIComponent(pid)}/abox-queries`, {
    method: "POST",
    body: JSON.stringify({ sparql: "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 5" }),
  });
  assert.equal(sparql.status, 200);
  assert.ok(Array.isArray(sparql.json.rows), `SPARQL query must return rows array: ${sparql.text}`);
  checks.push("S04:datasources-discovery-mappings-sparql");

  // Stage 05: Validation -> Review -> Approve -> Release -> Audit Trail (`quality-page.tsx` & `releases-page.tsx`)
  draft = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json;
  const val = await req(`/projects/${encodeURIComponent(pid)}/validation-runs`, {
    method: "POST",
    body: JSON.stringify({}),
  });
  assert.equal(val.status, 201);
  assert.equal(val.json.status, "passed");
  const revSub = await req(`/projects/${encodeURIComponent(pid)}/reviews`, {
    method: "POST",
    body: JSON.stringify({ revision: draft.revision }),
  });
  assert.equal(revSub.status, 201);
  const revDec = await req(`/reviews/${encodeURIComponent(revSub.json.id)}/decisions`, {
    method: "POST",
    body: JSON.stringify({ decision: "approve", reason: "Verified in UI contract test" }),
  });
  assert.equal(revDec.status, 200);
  assert.equal(revDec.json.status, "approved");
  const rel = await req(`/projects/${encodeURIComponent(pid)}/releases`, {
    method: "POST",
    body: JSON.stringify({ version: "1.0.0", reviewId: revSub.json.id }),
  });
  assert.equal(rel.status, 201);
  assert.ok(rel.json.releaseId && rel.json.packageSha256);
  const audit = await req(`/projects/${encodeURIComponent(pid)}/audit-events`);
  assert.equal(audit.status, 200);
  assert.ok(audit.json.length > 0 && audit.json[0].detail && audit.json[0].occurredAt, "AuditEvent must expose detail & occurredAt");
  checks.push("S05:quality-review-release-audit");

  // Stage 06: Query Template (PRACTICE solo self-approve!) -> Publish -> Run -> MCP Catalog + Model Connections
  const qt = await req(`/solutions/${encodeURIComponent(sid)}/resources/${encodeURIComponent(rid)}/query-templates`, {
    method: "POST",
    body: JSON.stringify({
      name: `list_ok_${tag}`,
      description: "Governed read-only query tool",
      statementTemplate: "SELECT 1 AS ok",
      parameters: [],
      maskingRules: [],
      allowedRoles: ["OWNER", "MODELER", "OPERATOR", "VIEWER"],
      hourlyQuotaPerActor: 120,
    }),
  });
  assert.equal(qt.status, 201);
  const qtRevId = qt.json.revisionId;
  assert.equal((await req(`/query-template-revisions/${encodeURIComponent(qtRevId)}/review-submissions`, { method: "POST" })).status, 201);
  const qtDec = await req(`/query-template-revisions/${encodeURIComponent(qtRevId)}/review-decisions`, {
    method: "POST",
    body: JSON.stringify({ decision: "APPROVE", reason: "PRACTICE mode self-review" }),
  });
  assert.equal(qtDec.status, 200, `Stage 06 PRACTICE self-approval failed: ${qtDec.text}`);
  assert.equal(qtDec.json.status, "APPROVED");
  const qtPub = await req(`/query-template-revisions/${encodeURIComponent(qtRevId)}/publications`, { method: "POST" });
  assert.equal(qtPub.status, 201);
  const qtRun = await req(`/query-template-revisions/${encodeURIComponent(qtRevId)}/runs`, {
    method: "POST",
    body: JSON.stringify({ parameters: {} }),
  });
  assert.equal(qtRun.status, 201);
  assert.ok(Array.isArray(qtRun.json.rows) && qtRun.json.rows.length === 1 && Number(qtRun.json.rows[0].ok) === 1, `Query template run must return [{ok:1}]: ${qtRun.text}`);
  const catalog = await req(`/solutions/${encodeURIComponent(sid)}/tool-catalog`);
  assert.equal(catalog.status, 200);
  assert.ok(catalog.json.some((t) => t.title === `list_ok_${tag}` || String(t.name || "").includes(tag)));
  const mc = await req(`/projects/${encodeURIComponent(pid)}/model-connections`, {
    method: "POST",
    body: JSON.stringify({
      name: "Local Deterministic Engine",
      providerKind: "LOCAL_DETERMINISTIC",
      endpoint: null,
      modelName: "local-deterministic",
      credentialAlias: null,
      timeoutSeconds: 60,
      temperature: 0.2,
      maxOutputTokens: 600,
      retryCount: 1,
      environmentScope: "PRODUCTION_ELIGIBLE",
      status: "ACTIVE",
    }),
  });
  assert.equal(mc.status, 201);
  const mct = await req(`/model-connections/${encodeURIComponent(mc.json.id)}/connection-tests`, { method: "POST" });
  assert.equal(mct.status, 201);
  assert.equal(mct.json.status, "SUCCEEDED");
  assert.equal((await req(`/model-connections/${encodeURIComponent(mc.json.id)}/archive`, { method: "POST" })).status, 200);
  checks.push("S06:runtime-practice-mcp-models");

  // API Robustness: Blank baseRevision -> clean 422 without Java signatures or 500 NPE
  const badPre = await req(`/projects/${encodeURIComponent(pid)}/changesets/preflight`, {
    method: "POST",
    body: JSON.stringify({ baseRevision: "", operations: [{ op: "createEntity", entityType: "Class", iri: `${ns}X` }] }),
  });
  assert.equal(badPre.status, 422);
  assert.equal(badPre.text.includes("PlatformController"), false, "422 must not leak Java controller signatures");
  assert.equal(badPre.text.includes("NullPointerException"), false, "422 must not expose NPE");
  checks.push("API:clean-422-no-java-leak");

  // Exercise GET /materialization-graph-store (204 on fresh project before GSP configuration),
  // GET /solutions/{id}/materialization-policies (200), and PUT /data-sources/{id} (200)
  const gsEmpty = await req(`/projects/${encodeURIComponent(pid)}/materialization-graph-store`);
  assert.equal(gsEmpty.status, 204, `Fresh project before GSP configuration must return HTTP 204, got ${gsEmpty.status}`);
  const matPolicies = await req(`/solutions/${encodeURIComponent(sid)}/materialization-policies`);
  assert.equal(matPolicies.status, 200, `GET /solutions/{id}/materialization-policies failed: ${matPolicies.text}`);
  assert.ok(Array.isArray(matPolicies.json), "GET /solutions/{id}/materialization-policies must return a JSON array");
  const dsUpd = await req(`/data-sources/${encodeURIComponent(ds.json.id)}`, {
    method: "PUT",
    body: JSON.stringify({
      name: `Local PG ${tag}`,
      resourceType: "DATABASE",
      category: "RESEARCH_DATA",
      tags: ["governed"],
      status: "ACTIVE",
      connectionMode: "READ_ONLY",
      endpoint: EVAL_DB_URL,
      description: "Updated live PostgreSQL contract check",
      mockPayload: "",
    }),
  });
  assert.equal(dsUpd.status, 200);

  // Live OpenAPI 3.1 contract coverage for OntologyModule and OntologyMergeConflictResolution (allOf composition)
  const modCreated = await req(`/projects/${encodeURIComponent(pid)}/ontology-modules`, {
    method: "POST",
    body: JSON.stringify({
      moduleKey: `core-${tag}`,
      name: `Core Module ${tag}`,
      description: "Live OpenAPI 3.1 module contract check",
      ontologyIri: `https://example.org/ui-contract-${tag}/core`,
      namespaceIri: ns,
      importModuleIds: [],
    }),
  });
  assert.equal(modCreated.status, 201, `POST ontology-modules failed: ${modCreated.text}`);
  assert.ok(modCreated.json.id.startsWith("urn:module:"));
  const modList = await req(`/projects/${encodeURIComponent(pid)}/ontology-modules`);
  assert.equal(modList.status, 200, `GET ontology-modules failed: ${modList.text}`);
  assert.ok(Array.isArray(modList.json) && modList.json.some((m) => m.id === modCreated.json.id));

  draft = (await req(`/projects/${encodeURIComponent(pid)}/draft`)).json;
  const conflictBranch = await req(`/projects/${encodeURIComponent(pid)}/ontology-branches`, {
    method: "POST",
    body: JSON.stringify({
      name: `conflict-branch-${tag}`,
      description: "Divergent branch for live conflict resolution contract verification",
      baseRevision: draft.revision,
    }),
  });
  assert.equal(conflictBranch.status, 201, `POST ontology-branches failed: ${conflictBranch.text}`);
  const branchId = conflictBranch.json.id;
  const branchCommit = await req(`/ontology-branches/${encodeURIComponent(branchId)}/commits`, {
    method: "POST",
    body: JSON.stringify({
      baseRevision: draft.revision,
      message: "Branch label divergence",
      operations: [
        {
          op: "setAnnotation",
          iri: `${ns}Sensor`,
          predicate: "http://www.w3.org/2000/01/rdf-schema#label",
          value: "Branch Sensor",
          language: "en",
        },
      ],
    }),
  });
  assert.equal(branchCommit.status, 201, `POST branch commit failed: ${branchCommit.text}`);
  const mainDiverge = await req(`/projects/${encodeURIComponent(pid)}/changesets?enforceGate=true`, {
    method: "POST",
    body: JSON.stringify({
      specVersion: "0.1",
      id: `urn:changeset:ui-conflict-${tag}`,
      projectId: pid,
      baseRevision: draft.revision,
      source: { kind: "human", actorId: HEADERS["X-Actor-Id"] },
      createdAt: new Date().toISOString(),
      message: "Mainline label divergence",
      operations: [
        {
          op: "setAnnotation",
          iri: `${ns}Sensor`,
          predicate: "http://www.w3.org/2000/01/rdf-schema#label",
          value: "Mainline Sensor",
          language: "en",
        },
      ],
    }),
  });
  assert.equal(mainDiverge.status, 201, `Mainline divergence commit failed: ${mainDiverge.text}`);
  const conflictMr = await req(`/ontology-branches/${encodeURIComponent(branchId)}/merge-requests`, {
    method: "POST",
    body: JSON.stringify({
      title: `Conflict MR ${tag}`,
      description: "Live OntologyMergeConflictResolution OpenAPI 3.1 contract check",
    }),
  });
  assert.equal(conflictMr.status, 201, `POST merge-requests failed: ${conflictMr.text}`);
  assert.equal(conflictMr.json.status, "BLOCKED", `Expected BLOCKED conflict MR, got: ${conflictMr.text}`);
  assert.ok(Array.isArray(conflictMr.json.evidence?.conflicts) && conflictMr.json.evidence.conflicts.length >= 1);
  const mrId = conflictMr.json.id;
  const conflictKey = conflictMr.json.evidence.conflicts[0].conflictKey;
  const resolvedMr = await req(`/ontology-merge-requests/${encodeURIComponent(mrId)}/conflict-resolutions`, {
    method: "POST",
    body: JSON.stringify({
      conflictKey,
      strategy: "KEEP_BRANCH",
      rationale: "Keep branch label during live OpenAPI 3.1 contract verification",
    }),
  });
  assert.equal(resolvedMr.status, 200, `POST conflict-resolutions failed: ${resolvedMr.text}`);
  assert.equal(resolvedMr.json.status, "DRAFT", `Expected DRAFT after resolving conflict, got: ${resolvedMr.text}`);
  const resolutionsList = await req(`/ontology-merge-requests/${encodeURIComponent(mrId)}/conflict-resolutions`);
  assert.equal(resolutionsList.status, 200, `GET conflict-resolutions failed: ${resolutionsList.text}`);
  assert.ok(Array.isArray(resolutionsList.json) && resolutionsList.json.length === 1 && resolutionsList.json[0].conflictKey === conflictKey);
  checks.push("COLLAB:modules-and-merge-conflict-resolutions");

  // Exercise operational storage reconciliation APIs and RFC 7807 4xx ProblemDetails contracts
  const reconciliations = await req("/health/storage-reconciliations?limit=5");
  assert.equal(reconciliations.status, 200);
  const triggeredRecon = await req("/health/storage-reconciliations", { method: "POST" });
  assert.equal(triggeredRecon.status, 201);
  assert.equal(triggeredRecon.json.status, "CONSISTENT", `Expected CONSISTENT storage reconciliation, got: ${triggeredRecon.text}`);
  const missingProject = await req(`/projects/urn:project:missing-${tag}/draft`);
  assert.equal(missingProject.status, 404);
  const nulRejected = await req(`/projects?q=bad%00${tag}`);
  assert.equal(nulRejected.status, 422, `Expected 422 on NUL byte query parameter, got: ${nulRejected.status}`);
  assert.ok((nulRejected.headers.get("content-type") || "").includes("application/problem+json"));
  assert.ok(nulRejected.json?.timestamp, "422 ProblemDetails must include timestamp");
  const csrfRejected = await req("/projects", {
    method: "POST",
    headers: { Origin: "https://evil.example", "Sec-Fetch-Site": "cross-site" },
    body: JSON.stringify({ name: "Blocked CSRF", baseIri: ns, defaultLanguage: "en" }),
  });
  assert.equal(csrfRejected.status, 403, `Expected 403 on cross-site CSRF write, got: ${csrfRejected.status}`);
  assert.ok((csrfRejected.headers.get("content-type") || "").includes("application/problem+json"));
  assert.ok(csrfRejected.json?.timestamp, "403 CSRF ProblemDetails must include timestamp");
  assert.equal(csrfRejected.headers.get("x-content-type-options"), "nosniff", "CSRF 403 must carry X-Content-Type-Options: nosniff");
  assert.equal(csrfRejected.headers.get("x-frame-options"), "DENY", "CSRF 403 must carry X-Frame-Options: DENY");
  assert.ok(csrfRejected.headers.get("content-security-policy"), "CSRF 403 must carry Content-Security-Policy");
  checks.push("OPS:storage-reconciliations-and-rfc7807-4xx");

  // Validate all recorded 2xx request/response JSON payloads against OpenAPI 3.1 / JSON Schema Draft 2020-12
  const tracePath = join(tmpdir(), `ontogate-openapi-trace-${tag}.json`);
  writeFileSync(tracePath, JSON.stringify(recordedTrace, null, 2), "utf8");
  try {
    execFileSync(PYTHON_BIN, ["scripts/verify-openapi-draft2020-12.py", tracePath], {
      stdio: "pipe",
      env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" },
    });
    checks.push("OPENAPI:draft2020-12-live-payload-schemas");
  } finally {
    try {
      unlinkSync(tracePath);
    } catch {
      // ignore cleanup error
    }
  }

  console.log(JSON.stringify({ status: "PASS", stagesVerified: 6, checksPassed: checks.length, checks }, null, 2));
}

main().catch((err) => {
  console.error("UI_CONTRACT_TEST_FAIL:", err.message || err);
  process.exit(1);
});
