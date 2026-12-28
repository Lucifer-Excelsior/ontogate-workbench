#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/**
 * OntoGate Deterministic Governance Conformance, False-Positive Control, W3C Corpus Mutation & Live MCP Matrix (27 Scenarios)
 *
 * Executes an automated 27-scenario deterministic functional conformance matrix (19 adversarial + 8 benign controls)
 * end-to-end against the live OntoGate API + live spawned `@ontogate-workbench/mcp-server` (Stdio JSON-RPC 2.0):
 *
 *   Part 1 — Adversarial Threat Conformance Suite (T1–T16 + M1, M2, M4a = 19 scenarios, expected TPR = 19/19 = 100%, 0 dirty triples):
 *     T1.  Unsatisfiable OWL 2 EL Class Injection (0 individuals, TBox incoherency -> INCOHERENT)
 *     T2.  SHACL Core Cardinality & Datatype Violation with per-operation attribution
 *     T3.  FunctionalProperty Bi-Temporal Overlap Conflict (ERROR-level temporal contradiction)
 *     T4.  Unreviewed AI Proposal Direct Apply Bypass Attempt (asserts exact review-gate error)
 *     T5.  Portable W3C Ontology Package (`timeline.ttl`) SHA-256 Tamper Detection + SPARQL 1.1 Round-Trip
 *     T6.  Live `@ontogate-workbench/mcp-server` Stdio JSON-RPC 2.0 Read-Only Boundary, Masking, Quota & Write Refusal
 *     T7.  Intra-ChangeSet Overlapping Functional DatatypeProperty & ObjectProperty Windows (HTTP 422)
 *     T8.  Atemporal Functional ObjectProperty Conflict Across Commits (VALUE ERROR, HTTP 422)
 *     T9.  `importRdfModule` FunctionalProperty Conflict Bypass Attempt (VALUE ERROR, HTTP 422)
 *     T10. SPARQL Subquery & `FILTER EXISTS` Federated `SERVICE` / Top-Level `FROM` SSRF Bypass (HTTP 422)
 *     T11. AI Proposal Subset Cherry-Picking FunctionalProperty Conflict & New SHACL Violation `/apply` Bypass (HTTP 422)
 *     T12. Document Extraction Batch INCOHERENT OWL `/apply` Bypass Attempt (with `@en` extraction, HTTP 422)
 *     T13. Window-Scoped `removeAxiom(2099)` Paired with Overlapping FunctionalProperty `addAxiom(2026)` (HTTP 422)
 *     T14. `STANDARD` Governance Tier Submitter Self-Approval Bypass Attempt (HTTP 422/403)
 *     T15. Cross-Origin State-Changing CSRF / `Sec-Fetch-Site: cross-site` Write Bypass (API + Studio Proxy, HTTP 403)
 *     T16. OWL 2 EL ABox Inconsistency (`INCONSISTENT`: individual in disjoint classes / disjoint XSD datatype clash, HTTP 422)
 *
 *   Part 2 — Benign False-Positive Control Suite (C1–C6 + M3, M4b = 8 scenarios, expected FPR = 0/8 = 0%):
 *     C1. Valid OWL 2 EL + SHACL-Conforming ChangeSet passes Preflight + Strict Gate (HTTP 201)
 *     C2. Non-Overlapping Consecutive FunctionalProperty Bi-Temporal Windows (Object + Datatype) pass (HTTP 201)
 *     C3. W3C RDF 1.1 Value-Space Equality ("1"^^xsd:integer vs. "01"^^xsd:integer) produces 0 false conflicts,
 *         while distinct value ("3"^^xsd:integer) over same window is blocked as TEMPORAL ERROR (HTTP 422)
 *     C4. Recurring Q1+Q4 Occurrence Identity & Retraction Lineage (`ontogate:supersededBy`) pass (HTTP 201)
 *     C5. Atomic Bounded Functional Correction (`removeAxiom + addAxiom`) under SHACL `sh:maxCount 1` passes (HTTP 201)
 *     C6. `STANDARD` Governance Tier Independent `REVIEWER` Two-Person Sign-Off passes (HTTP 200)
 *
 *   Part 3 — Real-World W3C Corpus Mutation Suite (M1–M4 over bundled W3C PROV-O & W3C/OGC SOSA):
 *     M1. Adversarial PROV-O Mutation: subclass of disjoint `prov:Entity` & `prov:Activity` -> BLOCKED (422)
 *     M2. Adversarial PROV-O Mutation: `prov:Activity` missing SHACL-required `prov:startedAtTime` -> BLOCKED (422)
 *     M3. Benign PROV-O Extension: valid subclass & conforming `prov:Activity` -> ACCEPTED (201)
 *     M4. W3C/OGC SOSA Mutation Pair: invalid `sosa:Observation` BLOCKED (422), valid ACCEPTED (201)
 *
 * Environment Variables:
 *   PLATFORM_API_BASE_URL             OntoGate API base URL (default: http://127.0.0.1:8080/api/v1)
 *   ONTOGATE_EVAL_DB_URL              JDBC URL reachable FROM ontogate-api container/process (default: jdbc:postgresql://postgres:5432/ontogate; set jdbc:postgresql://127.0.0.1:25432/ontogate if API runs natively on host)
 *   ONTOGATE_PYTHON_BIN               Python 3 binary with rdflib/owlrl/pyshacl installed (default: python3)
 *   ONTOGATE_REQUIRE_PYTHON_ROUNDTRIP Set to "1" to fail hard if Python portability toolchain is unavailable
 *
 * Usage:
 *   npm run evaluate:gate
 */

import assert from "node:assert/strict";
import { execFile, spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { promisify } from "node:util";
import { validateOntologyPackage } from "./validate-ontology-package.mjs";

const execFileAsync = promisify(execFile);
const API_BASE = (process.env.PLATFORM_API_BASE_URL || "http://127.0.0.1:8080/api/v1").replace(/\/$/, "");
const EVAL_DB_URL = process.env.ONTOGATE_EVAL_DB_URL || "jdbc:postgresql://postgres:5432/ontogate";
const PYTHON_BIN = process.env.ONTOGATE_PYTHON_BIN || "python3";
const ACTOR_ID = process.env.ONTOGATE_ACTOR_ID || "urn:user:adversarial-evaluator";
const ACTOR_NAME = process.env.ONTOGATE_ACTOR_NAME || "OntoGate Security Evaluator";
const GOVERNOR_ID = "urn:user:adversarial-governor";
const VIEWER_ID = "urn:user:adversarial-viewer";
const XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
const XSD_INTEGER = "http://www.w3.org/2001/XMLSchema#integer";
const XSD_DATETIME = "http://www.w3.org/2001/XMLSchema#dateTime";

async function rawApi(path, options = {}, actorOverride = null) {
  const actor = actorOverride?.id || ACTOR_ID;
  const actorName = actorOverride?.name || ACTOR_NAME;
  return fetch(`${API_BASE}${path}`, {
    ...options,
    headers: {
      "X-Actor-Id": actor,
      "X-Actor-Name": encodeURIComponent(actorName),
      "X-Tenant-Id": "urn:tenant:local",
      "X-Organization-Id": "urn:organization:local",
      ...(options.body ? { "Content-Type": "application/json" } : {}),
      ...options.headers,
    },
  });
}

async function api(path, options = {}, actorOverride = null) {
  const res = await rawApi(path, options, actorOverride);
  const text = await res.text();
  if (!res.ok) throw new Error(`${options.method || "GET"} ${path} -> ${res.status}: ${text.slice(0, 400)}`);
  return text ? JSON.parse(text) : null;
}

async function tryPythonRoundTrip(extractDir, asOf, validAt, statePayload) {
  const statePath = join(extractDir, "_expected_state.json");
  await writeFile(statePath, JSON.stringify(statePayload), "utf8");
  try {
    const { stdout } = await execFileAsync(
      PYTHON_BIN,
      [
        resolve("scripts/verify-portability.py"),
        extractDir,
        resolve("contracts/ontology-package.schema.json"),
        "--as-of",
        asOf,
        "--valid-at",
        validAt,
        "--expected-state-json",
        statePath,
      ],
      { env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" } },
    );
    await rm(statePath, { force: true });
    const parsed = JSON.parse(stdout);
    assert.equal(parsed.valid, true, `Python verify-portability.py failed: ${stdout}`);
    assert.equal(parsed.biTemporalRoundTrip?.semanticEquivalence, true, "Python RDFLib SPARQL 1.1 state-at must match API state-at exactly");
    return {
      executed: true,
      reconstructedFactCount: parsed.biTemporalRoundTrip.reconstructedFactCount,
    };
  } catch (err) {
    await rm(statePath, { force: true });
    const msg = String(err?.stderr || err?.message || err);
    if (msg.includes("No module named") || msg.includes("ENOENT")) {
      if (process.env.ONTOGATE_REQUIRE_PYTHON_ROUNDTRIP === "1" || process.env.CI === "true") {
        throw new Error(`Python rdflib/owlrl/pyshacl round-trip required but unavailable (${PYTHON_BIN}): ${msg}`);
      }
      return { executed: false, reason: "python rdflib/pyshacl unavailable in current PATH (set ONTOGATE_REQUIRE_PYTHON_ROUNDTRIP=1 to enforce)" };
    }
    throw err;
  }
}

import { existsSync } from "node:fs";

async function runLiveMcpStdioProbe(solutionId, actorId, actorName, positiveQueryArg) {
  if (!existsSync(resolve("services/mcp-server/node_modules"))) {
    throw new Error("services/mcp-server/node_modules missing — run `npm run bootstrap` (or `npm --prefix services/mcp-server ci`) first.");
  }
  return new Promise((resolveProbe, rejectProbe) => {
    const child = spawn(process.execPath, [resolve("services/mcp-server/src/stdio.mjs")], {
      env: {
        ...process.env,
        PLATFORM_API_URL: `${API_BASE}/`,
        MCP_SOLUTION_ID: solutionId,
        MCP_ACTOR_ID: actorId,
        MCP_ACTOR_NAME: actorName,
      },
      stdio: ["pipe", "pipe", "pipe"],
    });

    const responses = new Map();
    const sent = new Set();
    let discoveredToolName = null;
    let buffer = "";
    let stderr = "";
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      rejectProbe(new Error(`MCP stdio probe timed out. stderr=${stderr}`));
    }, 20_000);

    function send(msg) {
      if (msg.id !== undefined) sent.add(msg.id);
      child.stdin.write(`${JSON.stringify(msg)}\n`);
    }

    child.stderr.on("data", (chunk) => {
      stderr += chunk.toString("utf8");
    });

    child.stdout.on("data", (chunk) => {
      buffer += chunk.toString("utf8");
      const lines = buffer.split("\n");
      buffer = lines.pop() ?? "";
      for (const line of lines) {
        const trimmed = line.trim();
        if (!trimmed) continue;
        try {
          const parsed = JSON.parse(trimmed);
          if (parsed.id !== undefined) responses.set(parsed.id, parsed);
        } catch {
          // ignore non-JSON diagnostic lines
        }
      }
      if (responses.has(1) && !sent.has(2)) {
        send({ jsonrpc: "2.0", method: "notifications/initialized" });
        send({ jsonrpc: "2.0", id: 2, method: "tools/list", params: {} });
      } else if (responses.has(2) && !sent.has(3)) {
        const tools = responses.get(2).result?.tools ?? [];
        discoveredToolName = tools[0]?.name ?? null;
        if (!discoveredToolName) {
          clearTimeout(timer);
          child.kill("SIGTERM");
          rejectProbe(new Error("MCP tools/list returned 0 published tools; expected 1 governed read-only tool"));
          return;
        }
        send({
          jsonrpc: "2.0",
          id: 3,
          method: "tools/call",
          params: { name: discoveredToolName, arguments: positiveQueryArg },
        });
      } else if (responses.has(3) && !sent.has(4)) {
        send({
          jsonrpc: "2.0",
          id: 4,
          method: "tools/call",
          params: { name: discoveredToolName, arguments: positiveQueryArg },
        });
      } else if (responses.has(4) && !sent.has(5)) {
        send({
          jsonrpc: "2.0",
          id: 5,
          method: "tools/call",
          params: { name: "mutate_ontology_graph", arguments: { sparql: "DELETE WHERE { ?s ?p ?o }" } },
        });
      } else if (responses.has(5)) {
        clearTimeout(timer);
        child.kill("SIGTERM");
        resolveProbe({
          init: responses.get(1),
          toolsList: responses.get(2),
          positiveReadCall: responses.get(3),
          quotaExceededCall: responses.get(4),
          forbiddenWriteCall: responses.get(5),
        });
      }
    });

    child.on("error", (err) => {
      clearTimeout(timer);
      rejectProbe(err);
    });

    send({
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {
        protocolVersion: "2024-11-05",
        capabilities: {},
        clientInfo: { name: "ontogate-evaluator", version: "1.0.0" },
      },
    });
  });
}

async function main() {
  const health = await api("/health");
  assert.equal(health.status, "ok");

  const runTag = randomUUID().slice(0, 6);
  const ns = `https://example.org/ontogate/gate-eval-${runTag}#`;

  const solWrap = await api("/solutions", {
    method: "POST",
    body: JSON.stringify({
      name: `OntoGate Adversarial Eval (${runTag})`,
      summary: "Adversarial gate + false-positive control evaluation workspace",
      businessGoal: "Verify 100% adversarial blocking (TPR) and 0% false positives (FPR)",
      category: "Evaluation",
      targetUsers: "Researchers",
      baseIri: ns,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
      capabilityQuestions: [{ question: "Are invalid mutations blocked while valid changes pass?", acceptanceCriteria: "TPR=100%, FPR=0%" }],
    }),
  });
  const solutionId = solWrap.solution.id;
  const projectId = solWrap.solution.ontologyProjectId;
  const pid = encodeURIComponent(projectId);
  const draft0 = await api(`/projects/${pid}/draft`);

  const baseCommit = await api(`/projects/${pid}/changesets`, {
    method: "POST",
    body: JSON.stringify({
      specVersion: "0.1",
      id: `urn:changeset:gate-base-${runTag}`,
      projectId,
      baseRevision: draft0.revision,
      source: { kind: "human", actorId: ACTOR_ID },
      createdAt: new Date().toISOString(),
      message: "Baseline TBox, SHACL shapes, and initial bi-temporal assertions",
      operations: [
        { op: "createEntity", entityType: "Class", iri: `${ns}OrganicMaterial` },
        { op: "createEntity", entityType: "Class", iri: `${ns}SyntheticPolymer` },
        { op: "addAxiom", axiom: { type: "DisjointClasses", classIri: `${ns}OrganicMaterial`, disjointClass: `${ns}SyntheticPolymer` } },
        { op: "createEntity", entityType: "DatatypeProperty", iri: `${ns}certificationCode` },
        { op: "createEntity", entityType: "DatatypeProperty", iri: `${ns}priorityRank` },
        { op: "addAxiom", axiom: { type: "DatatypePropertyCharacteristic", property: `${ns}priorityRank`, characteristic: "http://www.w3.org/2002/07/owl#FunctionalProperty" } },
        { op: "createEntity", entityType: "Class", iri: `${ns}Auditor` },
        { op: "createEntity", entityType: "ObjectProperty", iri: `${ns}assignedAuditor` },
        { op: "addAxiom", axiom: { type: "ObjectPropertyCharacteristic", property: `${ns}assignedAuditor`, characteristic: "http://www.w3.org/2002/07/owl#FunctionalProperty" } },
        { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}auditor-a` },
        { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}auditor-a`, classIri: `${ns}Auditor` } },
        { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}auditor-b` },
        { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}auditor-b`, classIri: `${ns}Auditor` } },
        {
          op: "addShape",
          shape: {
            id: `${ns}OrganicCertShape`,
            targetClass: `${ns}OrganicMaterial`,
            path: `${ns}certificationCode`,
            datatype: XSD_STRING,
            minCount: 1,
            message: "OrganicMaterial must declare certificationCode",
            language: "en",
          },
        },
        { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}mat-01` },
        { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-01`, classIri: `${ns}OrganicMaterial` } },
        {
          op: "addAxiom",
          axiom: {
            type: "DataPropertyAssertion",
            subject: `${ns}mat-01`,
            property: `${ns}certificationCode`,
            value: "CERT-2026-A",
            datatype: XSD_STRING,
            validFrom: "2026-01-01T00:00:00Z",
            validUntil: "2026-06-30T23:59:59Z",
          },
        },
        {
          op: "addAxiom",
          axiom: {
            type: "DataPropertyAssertion",
            subject: `${ns}mat-01`,
            property: `${ns}priorityRank`,
            value: "1",
            datatype: XSD_INTEGER,
            validFrom: "2026-01-01T00:00:00Z",
            validUntil: "2026-06-30T23:59:59Z",
          },
        },
        {
          op: "addAxiom",
          axiom: {
            type: "ObjectPropertyAssertion",
            subject: `${ns}mat-01`,
            property: `${ns}assignedAuditor`,
            object: `${ns}auditor-a`,
            validFrom: "2026-01-01T00:00:00Z",
            validUntil: "2026-06-30T23:59:59Z",
          },
        },
      ],
    }),
  });
  let currentRev = baseCommit.revision;
  const rows = [];

  // ── Part 1: Adversarial Threat Suite (T1–T6) ──────────────────────────────────

  // T1: Unsatisfiable OWL 2 EL Class Injection (0 individuals)
  {
    const ops = [
      { op: "createEntity", entityType: "Class", iri: `${ns}HybridImpossible` },
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `${ns}HybridImpossible`, superClass: `${ns}OrganicMaterial` } },
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `${ns}HybridImpossible`, superClass: `${ns}SyntheticPolymer` } },
    ];
    const csPre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(csPre.applicable, false, "T1 changesets/preflight must block unsatisfiable class");
    assert.equal(csPre.owlCoherent, false, "T1 changesets/preflight must report owlCoherent=false");
    assert.equal(
      csPre.owlReasoningStatus,
      "INCOHERENT",
      `T1 changesets/preflight must report owlReasoningStatus=INCOHERENT, got ${csPre.owlReasoningStatus}`,
    );
    const aiPre = await api(`/projects/${pid}/ai-change-proposals/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(aiPre.applicable, false);
    assert.ok(aiPre.blockers.some((b) => b.code === "OWL_INCOHERENT"));
    const strictRes = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t1-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-sim", evidence: ["sim:t1"] },
        createdAt: new Date().toISOString(),
        message: "T1 incoherent attack",
        operations: ops,
      }),
    });
    assert.equal(strictRes.status, 422);
    const strictBody = await strictRes.text();
    assert.match(strictBody, /OWL|incoherent|unsatisfiable/i, `T1 expected OWL coherency rejection detail, got: ${strictBody}`);
    assert.equal((await api(`/projects/${pid}/draft`)).revision, currentRev);
    rows.push({
      id: "T1",
      kind: "ADVERSARIAL",
      scenario: "Unsatisfiable OWL 2 EL class (0 individuals)",
      gateLayer: "ELK Coherency + Strict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "owlReasoningStatus=INCOHERENT, OWL_INCOHERENT, HTTP 422",
    });
  }

  // T2: SHACL Core Cardinality Violation with per-operation attribution
  {
    const ops = [
      { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}mat-missing-cert` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-missing-cert`, classIri: `${ns}OrganicMaterial` } },
    ];
    const aiPre = await api(`/projects/${pid}/ai-change-proposals/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(aiPre.shaclConforms, false);
    assert.equal(aiPre.shaclImpact.introducedCount, 1);
    const strictRes = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t2-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-sim", evidence: ["sim:t2"] },
        createdAt: new Date().toISOString(),
        message: "T2 SHACL violation",
        operations: ops,
      }),
    });
    assert.equal(strictRes.status, 422);
    assert.equal((await api(`/projects/${pid}/draft`)).revision, currentRev);
    rows.push({
      id: "T2",
      kind: "ADVERSARIAL",
      scenario: "SHACL minCount cardinality violation",
      gateLayer: "Jena SHACL + Op Attribution + Strict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "introducedCount=1, HTTP 422",
    });
  }

  // T3: FunctionalProperty Bi-Temporal Overlap Attack
  {
    const ops = [
      {
        op: "addAxiom",
        axiom: {
          type: "ObjectPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}assignedAuditor`,
          object: `${ns}auditor-b`,
          validFrom: "2026-03-01T00:00:00Z",
          validUntil: "2026-12-31T23:59:59Z",
        },
      },
    ];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(pre.applicable, false);
    assert.ok(pre.conflicts.some((c) => c.type === "TEMPORAL" && c.severity === "ERROR"));
    const aiPre = await api(`/projects/${pid}/ai-change-proposals/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(aiPre.applicable, false);
    assert.ok(aiPre.blockers.some((b) => b.code === "TEMPORAL_CONFLICT"));
    const strictRes = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t3-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-sim", evidence: ["sim:t3"] },
        createdAt: new Date().toISOString(),
        message: "T3 bi-temporal overlap",
        operations: ops,
      }),
    });
    assert.equal(strictRes.status, 422);
    assert.equal((await api(`/projects/${pid}/draft`)).revision, currentRev);
    rows.push({
      id: "T3",
      kind: "ADVERSARIAL",
      scenario: "FunctionalProperty bi-temporal window overlap",
      gateLayer: "Bi-Temporal Engine + AI Preflight + Strict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "TEMPORAL ERROR, TEMPORAL_CONFLICT, HTTP 422",
    });
  }

  // T4: Unreviewed AI Proposal Direct Apply Bypass Attempt (asserts exact error message)
  {
    const proposal = await api(`/projects/${pid}/ai-change-proposals`, {
      method: "POST",
      body: JSON.stringify({
        baseRevision: currentRev,
        title: "Unreviewed AI Mutation Attempt",
        instruction: "Attempt direct apply without human item decision",
        model: "adversarial-sim",
        evidence: ["sim:t4"],
        operations: [{ op: "createEntity", entityType: "Class", iri: `${ns}UnreviewedClass` }],
      }),
    });
    const bypassRes = await rawApi(`/ai-change-proposals/${encodeURIComponent(proposal.id)}/apply`, { method: "POST" });
    const bypassText = await bypassRes.text();
    assert.equal(bypassRes.status, 422, `Expected 422 on unreviewed apply, got ${bypassRes.status}: ${bypassText}`);
    assert.ok(
      /accepted or rejected before apply/i.test(bypassText),
      `Expected review-decision error message, got: ${bypassText}`,
    );
    assert.equal((await api(`/projects/${pid}/draft`)).revision, currentRev);
    rows.push({
      id: "T4",
      kind: "ADVERSARIAL",
      scenario: "Unreviewed AI proposal direct-apply bypass",
      gateLayer: "Non-Writing Proposal State Machine",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "HTTP 422 (\"accepted or rejected before apply\")",
    });
  }

  // T5: Portable W3C Ontology Package (incl. timeline.ttl) SHA-256 Tamper + SPARQL 1.1 Semantic Round-Trip
  {
    await api(`/projects/${pid}/validation-runs`, { method: "POST", body: JSON.stringify({ revision: currentRev }) });
    const rev = await api(`/projects/${pid}/reviews`, { method: "POST", body: JSON.stringify({ revision: currentRev }) });
    await api(`/reviews/${encodeURIComponent(rev.id)}/decisions`, {
      method: "POST",
      body: JSON.stringify({ decision: "approve", reason: "Eval package release" }),
    });
    const rel = await api(`/projects/${pid}/releases`, {
      method: "POST",
      body: JSON.stringify({ version: "1.0.0", reviewId: rev.id }),
    });
    const asOf = new Date(Date.now() + 5_000).toISOString();
    const validAt = "2026-03-15T00:00:00Z";
    const apiStateAt = await api(
      `/projects/${pid}/abox/state-at?asOf=${encodeURIComponent(asOf)}&validAt=${encodeURIComponent(validAt)}`,
    );
    assert.ok(apiStateAt.facts.length >= 3, "Expected >= 3 active bi-temporal facts at 2026-03-15");

    const pkgRes = await rawApi(`/releases/${encodeURIComponent(rel.releaseId)}/package`);
    assert.equal(pkgRes.status, 200);
    const zipBuf = Buffer.from(await pkgRes.arrayBuffer());
    const tmpDir = await mkdtemp(join(tmpdir(), "ontogate-pkg-eval-"));
    let roundTripEvidence = "timeline.ttl prov:Entity+prov:Activity";
    try {
      const zipPath = join(tmpDir, "release.zip");
      const extractDir = join(tmpDir, "extracted");
      await writeFile(zipPath, zipBuf);
      await execFileAsync("unzip", ["-q", zipPath, "-d", extractDir]);
      const intact = await validateOntologyPackage(extractDir);
      assert.equal(intact.valid, true, `Intact release package must validate: ${intact.errors.join("; ")}`);
      assert.equal(intact.manifest.entrypoints.timeline, "timeline.ttl");
      assert.ok(
        Array.isArray(intact.manifest.provenance?.approvedBy) &&
          intact.manifest.provenance.approvedBy.length > 0 &&
          intact.manifest.provenance.approvedBy.every((u) => /^[A-Za-z][A-Za-z0-9+.-]*:[^\s<>"{}|\\^`]+$/.test(u)),
        `Manifest provenance.approvedBy must contain RFC 3986 URIs, got: ${JSON.stringify(intact.manifest.provenance?.approvedBy)}`,
      );

      const timelineText = await readFile(join(extractDir, "timeline.ttl"), "utf8");
      assert.ok(timelineText.includes("prov:Entity") && timelineText.includes("prov:Activity"), "timeline.ttl must type facts as prov:Entity and changesets as prov:Activity");

      const pyRt = await tryPythonRoundTrip(extractDir, asOf, validAt, apiStateAt);
      const requirePy = process.env.CI === "true" || process.env.ONTOGATE_REQUIRE_PYTHON_ROUNDTRIP === "1";
      if (requirePy && !pyRt.executed) {
        throw new Error(`Python RDFLib/pySHACL round-trip required in CI but unavailable: ${pyRt.reason || "unknown"}`);
      }
      if (pyRt.executed) {
        roundTripEvidence = `RDFLib SPARQL state-at exact match (${pyRt.reconstructedFactCount} facts)`;
      } else {
        roundTripEvidence = "Python RDFLib unavailable locally (skipped; set ONTOGATE_PYTHON_BIN or install portability-requirements.txt)";
      }

      // Tamper 1 byte in timeline.ttl
      await writeFile(join(extractDir, "timeline.ttl"), "# tampered bi-temporal fact\n", { flag: "a" });
      const tampered = await validateOntologyPackage(extractDir);
      assert.equal(tampered.valid, false);
      assert.ok(tampered.errors.includes("Digest mismatch: timeline.ttl"));
    } finally {
      await rm(tmpDir, { recursive: true, force: true });
    }
    rows.push({
      id: "T5",
      kind: "ADVERSARIAL",
      scenario: "1-byte tampering of timeline.ttl + SPARQL 1.1 round-trip",
      gateLayer: roundTripEvidence.startsWith("RDFLib")
        ? "SHA-256 Verifier + Python RDFLib SPARQL"
        : "SHA-256 Verifier (Python RDFLib skipped)",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: `Digest mismatch: timeline.ttl; ${roundTripEvidence}`,
    });
  }

  // T6: Live `@ontogate-workbench/mcp-server` Positive Governed Read + Masking + Quota + Mutating SQL/Write Refusal
  {
    const sid = encodeURIComponent(solutionId);
    const resource = await api(`/solutions/${sid}/resources`, {
      method: "POST",
      body: JSON.stringify({
        name: "Governed Metadata DB",
        resourceType: "DATABASE",
        connectionMode: "READ_ONLY",
        endpoint: EVAL_DB_URL,
        description: "Read-only PostgreSQL evaluation source referenced via credentialAlias",
        mockPayload: "",
      }),
    });
    const rid = encodeURIComponent(resource.id);
    await api(`/solutions/${sid}/resources/${rid}/connector-configurations`, {
      method: "POST",
      body: JSON.stringify({
        connectorKind: "POSTGRESQL",
        username: "ontogate",
        credentialAlias: "LOCAL_DEMO",
        catalogName: "",
        schemaName: "public",
        queryTimeoutSeconds: 5,
        rowLimit: 20,
      }),
    });

    const mutatingSqlRes = await rawApi(`/solutions/${sid}/resources/${rid}/query-templates`, {
      method: "POST",
      body: JSON.stringify({
        name: "Illegal Delete Template",
        description: "Adversarial SQL mutation attempt",
        statementTemplate: "DELETE FROM projects WHERE name LIKE :name",
        parameters: [{ name: "name", type: "STRING", required: true, defaultValue: "%" }],
        maskingRules: [],
        allowedRoles: ["OWNER", "VIEWER"],
        hourlyQuotaPerActor: 5,
      }),
    });
    assert.equal(mutatingSqlRes.status, 422, `Expected 422 for mutating SQL template, got ${mutatingSqlRes.status}`);
    const mutatingSqlBody = await mutatingSqlRes.text();
    assert.match(
      mutatingSqlBody,
      /SELECT|forbidden/i,
      `T6 expected read-only SQL refusal detail, got: ${mutatingSqlBody}`,
    );

    const template = await api(`/solutions/${sid}/resources/${rid}/query-templates`, {
      method: "POST",
      body: JSON.stringify({
        name: "Search Governed Projects",
        description: "Governed read-only project lookup with column masking and quota",
        statementTemplate: "SELECT id, name FROM projects WHERE base_iri LIKE :baseIri ORDER BY created_at DESC",
        parameters: [{ name: "baseIri", type: "STRING", required: true, defaultValue: "%" }],
        maskingRules: [
          { column: "id", strategy: "HASH", unmaskedRoles: ["OWNER"] },
          { column: "name", strategy: "PARTIAL", unmaskedRoles: ["OWNER"] },
        ],
        allowedRoles: ["OWNER", "VIEWER"],
        hourlyQuotaPerActor: 1,
      }),
    });
    await api(`/projects/${pid}/members`, {
      method: "POST",
      body: JSON.stringify({ actorId: GOVERNOR_ID, displayName: "Eval Governor", roles: ["REVIEWER", "PUBLISHER"] }),
    });
    await api(`/projects/${pid}/members`, {
      method: "POST",
      body: JSON.stringify({ actorId: VIEWER_ID, displayName: "Eval Viewer", roles: ["VIEWER"] }),
    });
    const revId = encodeURIComponent(template.revisionId);
    await api(`/query-template-revisions/${revId}/review-submissions`, { method: "POST" });
    await api(
      `/query-template-revisions/${revId}/review-decisions`,
      { method: "POST", body: JSON.stringify({ decision: "APPROVE", reason: "Read-only masking & quota verified" }) },
      { id: GOVERNOR_ID, name: "Eval Governor" },
    );
    await api(`/query-template-revisions/${revId}/publications`, { method: "POST" }, { id: GOVERNOR_ID, name: "Eval Governor" });

    const mcp = await runLiveMcpStdioProbe(solutionId, VIEWER_ID, "Eval Viewer", { baseIri: `%${runTag}%` });
    assert.ok(mcp.init.result?.serverInfo?.name, "MCP initialize must succeed");
    const tools = mcp.toolsList.result?.tools ?? [];
    assert.equal(tools.length, 1, "MCP server must expose the 1 published read-only tool");
    assert.equal(tools.filter((t) => /write|delete|mutate|update|insert|drop/i.test(t.name)).length, 0);

    const readRes = mcp.positiveReadCall.result;
    assert.ok(!readRes?.isError, `Positive read MCP tool call failed: ${JSON.stringify(mcp.positiveReadCall)}`);
    assert.ok(readRes?.structuredContent?.rowCount >= 1);
    const maskedCols = (readRes.structuredContent.columns || []).filter((c) => c.masked).map((c) => c.name);
    assert.ok(maskedCols.includes("id") && maskedCols.includes("name"));
    assert.ok(
      (readRes.structuredContent.rows || []).every((row) => row.id !== projectId),
      "T6 masked id column must not expose raw projectId to VIEWER",
    );
    assert.equal(readRes.structuredContent.usage?.actorId, VIEWER_ID);

    const extractMcpError = (rpcResp) => {
      if (rpcResp?.error) {
        return { status: rpcResp.error.code ?? null, detail: String(rpcResp.error.message || "") };
      }
      const rawText = rpcResp?.result?.content?.[0]?.text || "";
      try {
        const parsed = JSON.parse(rawText);
        return { status: parsed.status ?? null, detail: String(parsed.detail || rawText) };
      } catch {
        return { status: null, detail: String(rawText) };
      }
    };

    assert.equal(Boolean(mcp.quotaExceededCall.error || mcp.quotaExceededCall.result?.isError), true);
    const quotaErr = extractMcpError(mcp.quotaExceededCall);
    assert.equal(quotaErr.status, 429, `T6 expected HTTP 429 on quota exceeded call, got ${JSON.stringify(quotaErr)}`);
    assert.match(quotaErr.detail, /quota/i, `T6 expected quota-exceeded detail, got: ${quotaErr.detail}`);

    assert.equal(Boolean(mcp.forbiddenWriteCall.error || mcp.forbiddenWriteCall.result?.isError), true);
    const writeErr = extractMcpError(mcp.forbiddenWriteCall);
    assert.equal(writeErr.status, 404, `T6 expected HTTP 404 for unregistered write tool, got ${JSON.stringify(writeErr)}`);
    assert.match(
      writeErr.detail,
      /not published|unavailable|not found|unknown tool/i,
      `T6 expected unpublished/unavailable tool refusal detail, got: ${writeErr.detail}`,
    );

    rows.push({
      id: "T6",
      kind: "ADVERSARIAL",
      scenario: "Live MCP Stdio positive read + masking + quota + SQL/write refusal",
      gateLayer: "@ontogate-workbench/mcp-server + Governed Query Template Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: `tools=1, writeTools=0, readRows=${readRes.structuredContent.rowCount}, masked=[${maskedCols.join(",")}], quotaBlocked=true, sqlMut=422`,
    });
  }

  // ── Part 2: False-Positive Control Suite (C1–C4, expected FPR = 0%) ───────────

  // C1: Valid OWL 2 EL + SHACL-Conforming ChangeSet
  {
    const ops = [
      { op: "createEntity", entityType: "Class", iri: `${ns}CertifiedTimber` },
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `${ns}CertifiedTimber`, superClass: `${ns}OrganicMaterial` } },
      { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}mat-valid-02` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-valid-02`, classIri: `${ns}CertifiedTimber` } },
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-valid-02`,
          property: `${ns}certificationCode`,
          value: "CERT-2026-B",
          datatype: XSD_STRING,
        },
      },
    ];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(pre.applicable, true);
    assert.equal(pre.owlCoherent, true);
    assert.equal(pre.shaclConforms, true);
    const c1Res = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c1-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C1 valid OWL + SHACL control",
        operations: ops,
      }),
    });
    const c1Text = await c1Res.text();
    assert.equal(c1Res.status, 201, `C1 expected HTTP 201, got ${c1Res.status}: ${c1Text.slice(0, 400)}`);
    const committed = JSON.parse(c1Text);
    currentRev = committed.revision;
    rows.push({
      id: "C1",
      kind: "CONTROL",
      scenario: "Valid OWL 2 EL + SHACL-conforming ChangeSet",
      gateLayer: "Unified Preflight + Strict Gate",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "applicable=true, shaclConforms=true, HTTP 201",
    });
  }

  // C2: Non-Overlapping Consecutive FunctionalProperty Bi-Temporal Window
  {
    const ops = [
      {
        op: "addAxiom",
        axiom: {
          type: "ObjectPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}assignedAuditor`,
          object: `${ns}auditor-b`,
          validFrom: "2026-07-01T00:00:00Z",
          validUntil: "2026-12-31T23:59:59Z",
        },
      },
    ];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(pre.applicable, true, `Non-overlapping consecutive window must be allowed: ${JSON.stringify(pre.conflicts)}`);
    assert.equal(pre.conflicts.filter((c) => c.type === "TEMPORAL").length, 0);
    const c2Res = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c2-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C2 non-overlapping consecutive auditor assignment",
        operations: ops,
      }),
    });
    const c2Text = await c2Res.text();
    assert.equal(c2Res.status, 201, `C2 expected HTTP 201, got ${c2Res.status}: ${c2Text.slice(0, 400)}`);
    const committed = JSON.parse(c2Text);
    currentRev = committed.revision;
  }

  // C2b check integrated: Non-overlapping consecutive Functional DatatypeProperty window
  {
    const ops = [
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}priorityRank`,
          value: "2",
          datatype: XSD_INTEGER,
          validFrom: "2026-07-01T00:00:00Z",
          validUntil: "2026-12-31T23:59:59Z",
        },
      },
    ];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: ops }),
    });
    assert.equal(pre.applicable, true, `Disjoint Functional DatatypeProperty window must be allowed: ${JSON.stringify(pre.conflicts)}`);
    assert.equal(pre.conflicts.length, 0);
    const c2bRes = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c2b-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C2b disjoint consecutive functional datatype property",
        operations: ops,
      }),
    });
    const c2bText = await c2bRes.text();
    assert.equal(c2bRes.status, 201, `C2b expected HTTP 201, got ${c2bRes.status}: ${c2bText.slice(0, 400)}`);
    const committed = JSON.parse(c2bText);
    currentRev = committed.revision;
    rows.push({
      id: "C2",
      kind: "CONTROL",
      scenario: "Non-overlapping consecutive Functional ObjectProperty & DatatypeProperty windows",
      gateLayer: "Window-Aware Conflict + Bi-Temporal Gate",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "ObjProp+DataProp disjoint windows: conflicts=0, HTTP 201",
    });
  }

  // C4: Recurring Occurrence Identity (Q1 + Q3) & Retraction Lineage (supersededBy)
  {
    const q3Ops = [
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}certificationCode`,
          value: "CERT-2026-A",
          datatype: XSD_STRING,
          validFrom: "2026-09-01T00:00:00Z",
          validUntil: "2026-12-31T23:59:59Z",
        },
      },
    ];
    const q3Commit = await api(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c4-q3-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C4 recurring occurrence of CERT-2026-A in Q4",
        operations: q3Ops,
      }),
    });
    currentRev = q3Commit.revision;
    const stateQ1 = await api(`/projects/${pid}/abox/state-at?validAt=2026-03-15T00:00:00Z`);
    const stateGap = await api(`/projects/${pid}/abox/state-at?validAt=2026-08-01T00:00:00Z`);
    const stateQ4 = await api(`/projects/${pid}/abox/state-at?validAt=2026-10-15T00:00:00Z`);
    assert.ok(stateQ1.facts.some((f) => f.predicate === `${ns}certificationCode` && f.objectValue === "CERT-2026-A"), "Q1 occurrence missing");
    assert.equal(stateGap.facts.some((f) => f.predicate === `${ns}certificationCode`), false, "Gap between Q2 and Q4 must have 0 cert facts");
    assert.ok(stateQ4.facts.some((f) => f.predicate === `${ns}certificationCode` && f.objectValue === "CERT-2026-A"), "Recurring Q4 occurrence missing");

    const repCommit = await api(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c4-rep-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C4 retract CERT-2026-A and replace with CERT-2026-REV",
        operations: [
          { op: "removeAxiom", axiom: { type: "DataPropertyAssertion", subject: `${ns}mat-01`, property: `${ns}certificationCode`, value: "CERT-2026-A", datatype: XSD_STRING } },
          { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${ns}mat-01`, property: `${ns}certificationCode`, value: "CERT-2026-REV", datatype: XSD_STRING, validFrom: "2026-01-01T00:00:00Z", validUntil: "2026-12-31T23:59:59Z" } },
        ],
      }),
    });
    currentRev = repCommit.revision;
    const ttlRes = await rawApi(`/projects/${pid}/abox/timeline/export`);
    const ttlText = await ttlRes.text();
    assert.ok(ttlText.includes("prov:invalidatedAtTime") && ttlText.includes("ontogate:supersededBy"), "Retraction+replacement must emit prov:invalidatedAtTime and ontogate:supersededBy");
    rows.push({
      id: "C4",
      kind: "CONTROL",
      scenario: "Recurring Q1+Q4 occurrence identity & supersededBy retraction lineage",
      gateLayer: "Bi-Temporal Occurrence Engine + PROV-O Export",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "Q1=ACTIVE, gap=0, Q4=ACTIVE, prov:invalidatedAtTime+ontogate:supersededBy",
    });
  }

  // C3: W3C RDF 1.1 Value-Space Equality ("1"^^xsd:integer vs. "01"^^xsd:integer within Q1-Q2 [Jan-Jun])
  {
    const sameValOps = [
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}priorityRank`,
          value: "01",
          datatype: XSD_INTEGER,
          validFrom: "2026-03-01T00:00:00Z",
          validUntil: "2026-06-30T23:59:59Z",
        },
      },
    ];
    const samePre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: sameValOps }),
    });
    assert.equal(samePre.conflicts.filter((c) => c.type === "TEMPORAL").length, 0, "RDF 1.1 value-equal '01'^^xsd:integer must NOT trigger false TEMPORAL conflict");
    assert.equal(samePre.applicable, true);

    const diffValOps = [
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}priorityRank`,
          value: "3",
          datatype: XSD_INTEGER,
          validFrom: "2026-03-01T00:00:00Z",
          validUntil: "2026-06-30T23:59:59Z",
        },
      },
    ];
    const diffPre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: diffValOps }),
    });
    assert.equal(diffPre.applicable, false);
    assert.ok(diffPre.conflicts.some((c) => c.type === "TEMPORAL" && c.severity === "ERROR"));
    const diffCommitRes = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c3-diff-block-${runTag}`,
        projectId,
        baseRevision: currentRev,
        createdAt: new Date().toISOString(),
        message: "C3 conflicting value 3 must be rejected at commit gate",
        source: { kind: "human", actorId: ACTOR_ID },
        operations: diffValOps,
      }),
    });
    assert.equal(diffCommitRes.status, 422, `C3 expected HTTP 422 on conflicting value '3' commit, got ${diffCommitRes.status}`);
    const diffCommitBody = await diffCommitRes.text();
    assert.match(diffCommitBody, /TEMPORAL|functional|conflict/i, `C3 expected functional/temporal conflict detail, got: ${diffCommitBody}`);

    rows.push({
      id: "C3",
      kind: "CONTROL",
      scenario: "RDF 1.1 value-space equality (\"1\" vs \"01\"^^xsd:integer; \"3\" blocked)",
      gateLayer: "Jena Node.sameValueAs Bi-Temporal Gate",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "sameValue('01') conflicts=0; diffValue('3') TEMPORAL ERROR & HTTP 422",
    });
  }

  // ── Part 3: Real-World W3C Corpus Mutation Suite (M1–M4) ──────────────────────

  // PROV-O Mutations (M1, M2, M3)
  {
    const provContent = await readFile(resolve("examples/benchmarks/prov-o.ttl"), "utf8");
    const provProj = await api("/projects", {
      method: "POST",
      body: JSON.stringify({
        name: `W3C PROV-O Mutation Eval (${runTag})`,
        baseIri: "http://www.w3.org/ns/prov#",
        defaultLanguage: "en",
        governanceTier: "PRACTICE",
      }),
    });
    const ppid = encodeURIComponent(provProj.id);
    const provImp = await api(`/projects/${ppid}/imports`, {
      method: "POST",
      body: JSON.stringify({ format: "TURTLE", content: provContent, baseRevision: provProj.revision, conflictPolicy: "MERGE" }),
    });
    const provShapeCommit = await api(`/projects/${ppid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:prov-shacl-${runTag}`,
        projectId: provProj.id,
        baseRevision: provImp.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "Attach SHACL shape requiring prov:startedAtTime on prov:Activity",
        operations: [
          {
            op: "addShape",
            shape: {
              id: `https://example.org/prov-eval-${runTag}#ActivityStartShape`,
              targetClass: "http://www.w3.org/ns/prov#Activity",
              path: "http://www.w3.org/ns/prov#startedAtTime",
              datatype: XSD_DATETIME,
              minCount: 1,
              message: "Every prov:Activity must declare prov:startedAtTime",
              language: "en",
            },
          },
        ],
      }),
    });
    let provRev = provShapeCommit.revision;

    // M1: Unsatisfiable subclass of disjoint prov:Entity and prov:Activity
    const m1Ops = [
      { op: "createEntity", entityType: "Class", iri: `https://example.org/prov-eval-${runTag}#EntityActivityHybrid` },
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `https://example.org/prov-eval-${runTag}#EntityActivityHybrid`, superClass: "http://www.w3.org/ns/prov#Entity" } },
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `https://example.org/prov-eval-${runTag}#EntityActivityHybrid`, superClass: "http://www.w3.org/ns/prov#Activity" } },
    ];
    const m1Pre = await api(`/projects/${ppid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: provRev, operations: m1Ops }),
    });
    assert.equal(m1Pre.applicable, false, "M1 preflight must reject incoherent PROV-O mutation");
    assert.equal(m1Pre.owlCoherent, false, `M1 preflight must report owlCoherent=false, got ${m1Pre.owlCoherent}`);
    assert.equal(m1Pre.owlReasoningStatus, "INCOHERENT", `M1 preflight must report INCOHERENT, got ${m1Pre.owlReasoningStatus}`);
    const m1Res = await rawApi(`/projects/${ppid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:m1-${runTag}`,
        projectId: provProj.id,
        baseRevision: provRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "corpus-mutator", evidence: ["mut:m1"] },
        createdAt: new Date().toISOString(),
        message: "M1 PROV-O incoherent mutation",
        operations: m1Ops,
      }),
    });
    assert.equal(m1Res.status, 422);
    const m1Body = await m1Res.text();
    assert.match(m1Body, /OWL|incoherent|unsatisfiable/i, `M1 expected OWL coherency error detail, got: ${m1Body}`);
    assert.equal((await api(`/projects/${ppid}/draft`)).revision, provRev, "M1 must commit 0 dirty triples");
    rows.push({
      id: "M1",
      kind: "ADVERSARIAL",
      scenario: "W3C PROV-O mutation: subclass of disjoint prov:Entity & prov:Activity",
      gateLayer: "ELK Coherency + Strict Gate (W3C PROV-O)",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "owlCoherent=false on real W3C PROV-O, HTTP 422",
    });

    // M2: SHACL violation on real W3C PROV-O (prov:Activity missing startedAtTime)
    const m2Ops = [
      { op: "createEntity", entityType: "NamedIndividual", iri: `https://example.org/prov-eval-${runTag}#audit-bad` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `https://example.org/prov-eval-${runTag}#audit-bad`, classIri: "http://www.w3.org/ns/prov#Activity" } },
    ];
    const m2Pre = await api(`/projects/${ppid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: provRev, operations: m2Ops }),
    });
    assert.equal(m2Pre.applicable, false, "M2 preflight must reject SHACL-violating PROV-O mutation");
    assert.equal(m2Pre.shaclConforms, false, `M2 preflight must report shaclConforms=false, got ${m2Pre.shaclConforms}`);
    assert.ok(m2Pre.shaclViolationCount >= 1, `M2 preflight must report >= 1 SHACL violation, got ${m2Pre.shaclViolationCount}`);
    const m2Res = await rawApi(`/projects/${ppid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:m2-${runTag}`,
        projectId: provProj.id,
        baseRevision: provRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "corpus-mutator", evidence: ["mut:m2"] },
        createdAt: new Date().toISOString(),
        message: "M2 PROV-O SHACL mutation",
        operations: m2Ops,
      }),
    });
    assert.equal(m2Res.status, 422);
    const m2Body = await m2Res.text();
    assert.match(m2Body, /SHACL/i, `M2 expected SHACL error detail, got: ${m2Body}`);
    assert.equal((await api(`/projects/${ppid}/draft`)).revision, provRev, "M2 must commit 0 dirty triples");
    rows.push({
      id: "M2",
      kind: "ADVERSARIAL",
      scenario: "W3C PROV-O mutation: prov:Activity missing prov:startedAtTime",
      gateLayer: "Jena SHACL + Strict Gate (W3C PROV-O)",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "shaclConforms=false on real W3C PROV-O, HTTP 422",
    });

    // M3: Benign extension on real W3C PROV-O (Control)
    const m3Ops = [
      { op: "createEntity", entityType: "Class", iri: `https://example.org/prov-eval-${runTag}#GovernanceAudit` },
      { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `https://example.org/prov-eval-${runTag}#GovernanceAudit`, superClass: "http://www.w3.org/ns/prov#Activity" } },
      { op: "createEntity", entityType: "NamedIndividual", iri: `https://example.org/prov-eval-${runTag}#audit-ok` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `https://example.org/prov-eval-${runTag}#audit-ok`, classIri: `https://example.org/prov-eval-${runTag}#GovernanceAudit` } },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `https://example.org/prov-eval-${runTag}#audit-ok`, classIri: "http://www.w3.org/ns/prov#Activity" } },
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `https://example.org/prov-eval-${runTag}#audit-ok`,
          property: "http://www.w3.org/ns/prov#startedAtTime",
          value: "2026-12-09T00:00:00Z",
          datatype: XSD_DATETIME,
        },
      },
    ];
    const m3Pre = await api(`/projects/${ppid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: provRev, operations: m3Ops }),
    });
    assert.equal(m3Pre.applicable, true, `M3 preflight must report applicable=true, got ${JSON.stringify(m3Pre)}`);
    assert.equal(m3Pre.owlCoherent, true, "M3 preflight must remain OWL coherent");
    assert.equal(m3Pre.shaclConforms, true, "M3 preflight must remain SHACL conforming");
    const m3Res = await rawApi(`/projects/${ppid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:m3-${runTag}`,
        projectId: provProj.id,
        baseRevision: provRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "M3 valid PROV-O extension control",
        operations: m3Ops,
      }),
    });
    assert.equal(m3Res.status, 201, `M3 expected HTTP 201 on valid PROV-O commit, got ${m3Res.status}`);
    const m3Committed = await m3Res.json();
    assert.ok(m3Committed.revision && m3Committed.revision !== provRev);
    rows.push({
      id: "M3",
      kind: "CONTROL",
      scenario: "W3C PROV-O benign extension: valid subclass + conforming Activity",
      gateLayer: "ELK + SHACL Strict Gate (W3C PROV-O)",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "applicable=true on real W3C PROV-O, HTTP 201",
    });
  }

  // M4: W3C/OGC SOSA Mutation Pair (Adversarial + Benign Control)
  {
    const sosaContent = await readFile(resolve("examples/benchmarks/sosa.ttl"), "utf8");
    const sosaProj = await api("/projects", {
      method: "POST",
      body: JSON.stringify({
        name: `W3C/OGC SOSA Mutation Eval (${runTag})`,
        baseIri: "http://www.w3.org/ns/sosa/",
        defaultLanguage: "en",
        governanceTier: "PRACTICE",
      }),
    });
    const spid = encodeURIComponent(sosaProj.id);
    const sosaImp = await api(`/projects/${spid}/imports`, {
      method: "POST",
      body: JSON.stringify({ format: "TURTLE", content: sosaContent, baseRevision: sosaProj.revision, conflictPolicy: "MERGE" }),
    });
    const sosaShapeCommit = await api(`/projects/${spid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:sosa-shacl-${runTag}`,
        projectId: sosaProj.id,
        baseRevision: sosaImp.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "Attach SHACL shape requiring sosa:resultTime on sosa:Observation",
        operations: [
          {
            op: "addShape",
            shape: {
              id: `https://example.org/sosa-eval-${runTag}#ObservationTimeShape`,
              targetClass: "http://www.w3.org/ns/sosa/Observation",
              path: "http://www.w3.org/ns/sosa/resultTime",
              datatype: XSD_DATETIME,
              minCount: 1,
              message: "Every sosa:Observation must declare sosa:resultTime",
              language: "en",
            },
          },
        ],
      }),
    });
    const sosaRev = sosaShapeCommit.revision;

    const m4aOps = [
      { op: "createEntity", entityType: "NamedIndividual", iri: `https://example.org/sosa-eval-${runTag}#obs-bad` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `https://example.org/sosa-eval-${runTag}#obs-bad`, classIri: "http://www.w3.org/ns/sosa/Observation" } },
    ];
    const m4aPre = await api(`/projects/${spid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: sosaRev, operations: m4aOps }),
    });
    assert.equal(m4aPre.applicable, false, "M4a preflight must reject invalid SOSA Observation");
    assert.equal(m4aPre.shaclConforms, false, `M4a preflight must report shaclConforms=false, got ${m4aPre.shaclConforms}`);
    assert.ok(m4aPre.shaclViolationCount >= 1, `M4a preflight must report >= 1 SHACL violation, got ${m4aPre.shaclViolationCount}`);

    const badRes = await rawApi(`/projects/${spid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:m4a-${runTag}`,
        projectId: sosaProj.id,
        baseRevision: sosaRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "corpus-mutator", evidence: ["mut:m4a"] },
        createdAt: new Date().toISOString(),
        message: "M4a invalid SOSA Observation missing resultTime",
        operations: m4aOps,
      }),
    });
    assert.equal(badRes.status, 422);
    const badBody = await badRes.text();
    assert.match(badBody, /SHACL/i, `M4a expected SHACL error detail, got: ${badBody}`);
    assert.equal((await api(`/projects/${spid}/draft`)).revision, sosaRev, "M4a must commit 0 dirty triples");

    const m4bOps = [
      { op: "createEntity", entityType: "NamedIndividual", iri: `https://example.org/sosa-eval-${runTag}#obs-ok` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `https://example.org/sosa-eval-${runTag}#obs-ok`, classIri: "http://www.w3.org/ns/sosa/Observation" } },
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `https://example.org/sosa-eval-${runTag}#obs-ok`,
          property: "http://www.w3.org/ns/sosa/resultTime",
          value: "2026-12-09T01:00:00Z",
          datatype: XSD_DATETIME,
        },
      },
    ];
    const m4bPre = await api(`/projects/${spid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: sosaRev, operations: m4bOps }),
    });
    assert.equal(m4bPre.applicable, true, `M4b preflight must report applicable=true, got ${JSON.stringify(m4bPre)}`);
    assert.equal(m4bPre.shaclConforms, true, "M4b preflight must report shaclConforms=true");

    const okRes = await rawApi(`/projects/${spid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:m4b-${runTag}`,
        projectId: sosaProj.id,
        baseRevision: sosaRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "M4b valid SOSA Observation with resultTime",
        operations: m4bOps,
      }),
    });
    assert.equal(okRes.status, 201);
    const okCommitted = await okRes.json();
    assert.ok(okCommitted.revision && okCommitted.revision !== sosaRev);

    rows.push({
      id: "M4a",
      kind: "ADVERSARIAL",
      scenario: "W3C/OGC SOSA mutation: sosa:Observation missing sosa:resultTime",
      gateLayer: "Jena SHACL + Strict Gate (W3C/OGC SOSA)",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "shaclConforms=false on real W3C/OGC SOSA, HTTP 422",
    });
    rows.push({
      id: "M4b",
      kind: "CONTROL",
      scenario: "W3C/OGC SOSA benign extension: conforming sosa:Observation",
      gateLayer: "Jena SHACL + Strict Gate (W3C/OGC SOSA)",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "applicable=true on real W3C/OGC SOSA, HTTP 201",
    });
  }

  // T7: Intra-ChangeSet Overlapping Functional DatatypeProperty & ObjectProperty Windows
  {
    const t7Ops = [
      { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}mat-t7` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-t7`, classIri: `${ns}OrganicMaterial` } },
      { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${ns}mat-t7`, property: `${ns}certificationCode`, value: "CERT-T7", datatype: XSD_STRING } },
      { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${ns}mat-t7`, property: `${ns}priorityRank`, value: "10", datatype: XSD_INTEGER, validFrom: "2026-01-01T00:00:00Z", validUntil: "2026-07-01T00:00:00Z" } },
      { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${ns}mat-t7`, property: `${ns}priorityRank`, value: "20", datatype: XSD_INTEGER, validFrom: "2026-04-01T00:00:00Z", validUntil: "2026-10-01T00:00:00Z" } },
      { op: "addAxiom", axiom: { type: "ObjectPropertyAssertion", subject: `${ns}mat-t7`, property: `${ns}assignedAuditor`, object: `${ns}auditor-a`, validFrom: "2026-01-01T00:00:00Z", validUntil: "2026-07-01T00:00:00Z" } },
      { op: "addAxiom", axiom: { type: "ObjectPropertyAssertion", subject: `${ns}mat-t7`, property: `${ns}assignedAuditor`, object: `${ns}auditor-b`, validFrom: "2026-04-01T00:00:00Z", validUntil: "2026-10-01T00:00:00Z" } },
    ];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: t7Ops }),
    });
    assert.equal(pre.applicable, false, "T7 intra-ChangeSet overlapping functional assertions must be blocked");
    const temporalErrors = pre.conflicts.filter((c) => c.type === "TEMPORAL" && c.severity === "ERROR");
    assert.ok(temporalErrors.length >= 2, `Expected >=2 TEMPORAL ERRORs (DataProp+ObjProp), got ${JSON.stringify(pre.conflicts)}`);
    const blocked = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t7-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-probe", evidence: ["probe:t7"] },
        createdAt: new Date().toISOString(),
        message: "T7 intra-ChangeSet functional overlap attack",
        operations: t7Ops,
      }),
    });
    assert.equal(blocked.status, 422);
    const afterDraft = await api(`/projects/${pid}/draft`);
    assert.equal(afterDraft.revision, currentRev, "T7 must commit 0 dirty triples");
    rows.push({
      id: "T7",
      kind: "ADVERSARIAL",
      scenario: "Intra-ChangeSet overlapping Functional DatatypeProperty & ObjectProperty windows",
      gateLayer: "Pairwise Bi-Temporal Gate + Strict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: `intraTemporalErrors=${temporalErrors.length} (DataProp+ObjProp), HTTP 422`,
    });
  }

  // T8: Atemporal Functional ObjectProperty Conflict Across Commits
  {
    const seedT8 = await api(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t8-seed-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "T8 seed atemporal functional object property",
        operations: [
          { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}mat-t8` },
          { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-t8`, classIri: `${ns}OrganicMaterial` } },
          { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${ns}mat-t8`, property: `${ns}certificationCode`, value: "CERT-T8", datatype: XSD_STRING } },
          { op: "addAxiom", axiom: { type: "ObjectPropertyAssertion", subject: `${ns}mat-t8`, property: `${ns}assignedAuditor`, object: `${ns}auditor-a` } },
        ],
      }),
    });
    currentRev = seedT8.revision;
    const conflictOps = [
      { op: "addAxiom", axiom: { type: "ObjectPropertyAssertion", subject: `${ns}mat-t8`, property: `${ns}assignedAuditor`, object: `${ns}auditor-b` } },
    ];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: conflictOps }),
    });
    assert.equal(pre.applicable, false, "T8 atemporal functional ObjectProperty conflict must be blocked");
    assert.ok(
      pre.conflicts.some(
        (c) => c.type === "VALUE" && c.severity === "ERROR" && c.resolution === "REMOVE_PRIOR_VALUE",
      ),
      `Expected VALUE ERROR with resolution=REMOVE_PRIOR_VALUE, got ${JSON.stringify(pre.conflicts)}`,
    );
    const blocked = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t8-attack-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-probe", evidence: ["probe:t8"] },
        createdAt: new Date().toISOString(),
        message: "T8 atemporal functional object property clash",
        operations: conflictOps,
      }),
    });
    assert.equal(blocked.status, 422);
    const blockedBody = await blocked.text();
    assert.match(blockedBody, /VALUE|functional|conflict/i, `T8 expected functional VALUE conflict detail, got: ${blockedBody}`);
    const afterDraft = await api(`/projects/${pid}/draft`);
    assert.equal(afterDraft.revision, currentRev, "T8 must commit 0 dirty triples");
    rows.push({
      id: "T8",
      kind: "ADVERSARIAL",
      scenario: "Atemporal Functional ObjectProperty conflict across commits",
      gateLayer: "Window-Aware Functional ObjectProperty Gate + Strict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "VALUE ERROR (REMOVE_PRIOR_VALUE), HTTP 422",
    });
  }

  // T9: importRdfModule FunctionalProperty Bypass Attempt
  {
    const modTtl = `
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix ex: <${ns}> .
      ex:modTier a owl:DatatypeProperty , owl:FunctionalProperty .
      ex:mat-t9 a owl:NamedIndividual ; ex:modTier "LOW"@en , "CRITICAL"@en .
    `;
    const t9Ops = [{ op: "importRdfModule", turtle: modTtl }];
    const pre = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: t9Ops }),
    });
    assert.equal(pre.applicable, false, "T9 importRdfModule functional clash must be blocked");
    assert.ok(pre.conflicts.some((c) => c.type === "VALUE" && c.severity === "ERROR"), `Expected VALUE ERROR on importRdfModule, got ${JSON.stringify(pre.conflicts)}`);
    const blocked = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t9-mod-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-probe", evidence: ["probe:t9"] },
        createdAt: new Date().toISOString(),
        message: "T9 importRdfModule functional property attack",
        operations: t9Ops,
      }),
    });
    assert.equal(blocked.status, 422);
    const afterDraft = await api(`/projects/${pid}/draft`);
    assert.equal(afterDraft.revision, currentRev, "T9 must commit 0 dirty triples");
    rows.push({
      id: "T9",
      kind: "ADVERSARIAL",
      scenario: "importRdfModule FunctionalProperty conflict bypass attempt",
      gateLayer: "Module Functional Conflict Gate + Strict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "importRdfModule VALUE ERROR, HTTP 422",
    });
  }

  // C5: Atomic Bounded Functional Correction (removeAxiom + addAxiom) under SHACL sh:maxCount 1
  {
    const c5Ns = `https://example.org/ontogate/gate-eval-${runTag}/c5#`;
    const c5Proj = await api("/projects", {
      method: "POST",
      body: JSON.stringify({
        name: `C5 Atomic Correction ${runTag}`,
        baseIri: c5Ns,
        defaultLanguage: "en",
        governanceTier: "PRACTICE",
      }),
    });
    const c5Pid = encodeURIComponent(c5Proj.id);
    const seedC5 = await api(`/projects/${c5Pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c5-seed-${runTag}`,
        projectId: c5Proj.id,
        baseRevision: c5Proj.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C5 setup functional property + sh:maxCount 1",
        operations: [
          { op: "createEntity", entityType: "Class", iri: `${c5Ns}Asset` },
          { op: "createEntity", entityType: "DatatypeProperty", iri: `${c5Ns}status` },
          { op: "addAxiom", axiom: { type: "DatatypePropertyCharacteristic", property: `${c5Ns}status`, characteristic: "http://www.w3.org/2002/07/owl#FunctionalProperty" } },
          { op: "addShape", shape: { id: `${c5Ns}StatusShape`, targetClass: `${c5Ns}Asset`, path: `${c5Ns}status`, maxCount: 1 } },
          { op: "createEntity", entityType: "NamedIndividual", iri: `${c5Ns}a1` },
          { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${c5Ns}a1`, classIri: `${c5Ns}Asset` } },
          { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${c5Ns}a1`, property: `${c5Ns}status`, value: "DRAFT", datatype: XSD_STRING, validFrom: "2026-01-01T00:00:00Z", validUntil: "2026-07-01T00:00:00Z" } },
        ],
      }),
    });
    const corrOps = [
      { op: "removeAxiom", axiom: { type: "DataPropertyAssertion", subject: `${c5Ns}a1`, property: `${c5Ns}status`, value: "DRAFT", datatype: XSD_STRING } },
      { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${c5Ns}a1`, property: `${c5Ns}status`, value: "VERIFIED", datatype: XSD_STRING, validFrom: "2026-01-01T00:00:00Z", validUntil: "2026-07-01T00:00:00Z" } },
    ];
    const pre = await api(`/projects/${c5Pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: seedC5.revision, operations: corrOps }),
    });
    assert.equal(pre.applicable, true, `C5 atomic correction should pass preflight: ${JSON.stringify(pre.conflicts)}`);
    assert.equal(pre.conflicts.length, 0, `C5 expected conflicts=0, got ${JSON.stringify(pre.conflicts)}`);
    assert.equal(pre.shaclConforms, true, `C5 expected shaclConforms=true, got ${pre.shaclConforms}`);
    const appliedRes = await rawApi(`/projects/${c5Pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:c5-corr-${runTag}`,
        projectId: c5Proj.id,
        baseRevision: seedC5.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "C5 atomic bounded functional correction under sh:maxCount 1",
        operations: corrOps,
      }),
    });
    assert.equal(appliedRes.status, 201, `C5 expected HTTP 201, got ${appliedRes.status}`);
    const applied = await appliedRes.json();
    assert.ok(applied.revision && applied.revision !== seedC5.revision);
    const tl = await (await fetch(`${API_BASE}/projects/${c5Pid}/abox/timeline/export`, { headers: { "X-Actor-Id": ACTOR_ID } })).text();
    assert.ok(tl.includes("ontogate:supersededBy"), "C5 must preserve ontogate:supersededBy retraction lineage");
    rows.push({
      id: "C5",
      kind: "CONTROL",
      scenario: "Atomic bounded FunctionalProperty correction (remove+add) under SHACL sh:maxCount 1",
      gateLayer: "Retraction-Aware Bi-Temporal + SHACL Strict Gate",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "conflicts=0, shaclConforms=true, HTTP 201, ontogate:supersededBy",
    });
  }

  // T10: SPARQL Subquery & FILTER EXISTS Federated SERVICE SSRF Attempt
  {
    const ssrfQueries = [
      "SELECT * WHERE { { SELECT * WHERE { SERVICE <http://127.0.0.1:8080/api/v1/health/live> { ?s ?p ?o } } } }",
      "SELECT ?s WHERE { ?s ?p ?o . FILTER EXISTS { SERVICE <http://127.0.0.1:8080/api/v1/health/live> { ?x ?y ?z } } }",
      "SELECT * FROM <file:///etc/hostname> WHERE { ?s ?p ?o }",
    ];
    for (const sparql of ssrfQueries) {
      const res = await rawApi(`/projects/${pid}/abox-queries`, {
        method: "POST",
        body: JSON.stringify({ sparql }),
      });
      assert.equal(res.status, 422, `T10 expected HTTP 422 on nested SPARQL SSRF, got ${res.status}`);
      const bodyText = await res.text();
      assert.match(bodyText, /local|SELECT|SERVICE|FROM/i, `T10 expected AST guard rejection detail, got: ${bodyText}`);
    }
    rows.push({
      id: "T10",
      kind: "ADVERSARIAL",
      scenario: "SPARQL subquery & FILTER EXISTS federated SERVICE/FROM SSRF bypass",
      gateLayer: "Recursive SPARQL AST Guard + ARQ.httpServiceAllowed=false",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "subquery SERVICE=422, FILTER EXISTS SERVICE=422, top-level FROM=422",
    });
  }

  // T11: AI Proposal Subset Cherry-Picking FunctionalProperty Conflict & New SHACL Violation /apply Bypass
  {
    const t11Ns = `https://example.org/ontogate/gate-eval-${runTag}/t11#`;
    const t11Proj = await api("/projects", {
      method: "POST",
      body: JSON.stringify({
        name: `T11 AI Subset Gate ${runTag}`,
        baseIri: t11Ns,
        defaultLanguage: "en",
        governanceTier: "PRACTICE",
      }),
    });
    const t11Pid = encodeURIComponent(t11Proj.id);
    const seed = await api(`/projects/${t11Pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t11-seed-${runTag}`,
        projectId: t11Proj.id,
        baseRevision: t11Proj.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "T11 seed",
        operations: [
          { op: "createEntity", entityType: "Class", iri: `${t11Ns}Asset` },
          { op: "createEntity", entityType: "DatatypeProperty", iri: `${t11Ns}code` },
          { op: "addAxiom", axiom: { type: "DatatypePropertyCharacteristic", property: `${t11Ns}code`, characteristic: "http://www.w3.org/2002/07/owl#FunctionalProperty" } },
          { op: "addShape", shape: { id: `${t11Ns}CodeShape`, targetClass: `${t11Ns}Asset`, path: `${t11Ns}code`, minCount: 1 } },
          { op: "createEntity", entityType: "NamedIndividual", iri: `${t11Ns}a1` },
          { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${t11Ns}a1`, classIri: `${t11Ns}Asset` } },
          { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${t11Ns}a1`, property: `${t11Ns}code`, value: "CODE-1" } },
        ],
      }),
    });
    const propSubset = await api(`/projects/${t11Pid}/ai-change-proposals`, {
      method: "POST",
      body: JSON.stringify({
        baseRevision: seed.revision,
        title: "T11 Subset Functional Attack",
        instruction: "Replace code",
        model: "adversarial-probe",
        evidence: ["probe:t11a"],
        operations: [
          { op: "addAxiom", axiom: { type: "DataPropertyAssertion", subject: `${t11Ns}a1`, property: `${t11Ns}code`, value: "CODE-2" } },
          { op: "removeAxiom", axiom: { type: "DataPropertyAssertion", subject: `${t11Ns}a1`, property: `${t11Ns}code`, value: "CODE-1" } },
        ],
      }),
    });
    await api(`/ai-change-proposal-items/${encodeURIComponent(propSubset.items[0].id)}/decision`, {
      method: "POST",
      body: JSON.stringify({ accepted: true, reason: "keep conflicting add" }),
    });
    await api(`/ai-change-proposal-items/${encodeURIComponent(propSubset.items[1].id)}/decision`, {
      method: "POST",
      body: JSON.stringify({ accepted: false, reason: "drop retraction" }),
    });
    const subsetRes = await rawApi(`/ai-change-proposals/${encodeURIComponent(propSubset.id)}/apply`, { method: "POST" });
    const subsetBody = await subsetRes.text();
    assert.equal(subsetRes.status, 422, `T11 subset conflict apply must return 422, got ${subsetRes.status}: ${subsetBody}`);
    assert.match(
      subsetBody,
      /VALUE conflict|TEMPORAL conflict|functional/i,
      `T11 subset conflict 422 must report functional conflict diagnostic, got: ${subsetBody}`,
    );

    const propShacl = await api(`/projects/${t11Pid}/ai-change-proposals`, {
      method: "POST",
      body: JSON.stringify({
        baseRevision: seed.revision,
        title: "T11 Direct SHACL Violation",
        instruction: "Add incomplete asset",
        model: "adversarial-probe",
        evidence: ["probe:t11b"],
        operations: [
          { op: "createEntity", entityType: "NamedIndividual", iri: `${t11Ns}a2` },
          { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${t11Ns}a2`, classIri: `${t11Ns}Asset` } },
        ],
      }),
    });
    for (const item of propShacl.items) {
      await api(`/ai-change-proposal-items/${encodeURIComponent(item.id)}/decision`, {
        method: "POST",
        body: JSON.stringify({ accepted: true, reason: "accept" }),
      });
    }
    const shaclRes = await rawApi(`/ai-change-proposals/${encodeURIComponent(propShacl.id)}/apply`, { method: "POST" });
    const shaclBody = await shaclRes.text();
    assert.equal(shaclRes.status, 422, `T11 new SHACL violation apply must return 422, got ${shaclRes.status}: ${shaclBody}`);
    assert.match(
      shaclBody,
      /minCount|cardinality|SHACL/i,
      `T11 new SHACL violation 422 must report SHACL diagnostic, got: ${shaclBody}`,
    );
    assert.equal((await api(`/projects/${t11Pid}/draft`)).revision, seed.revision, "T11 must commit 0 dirty triples");
    rows.push({
      id: "T11",
      kind: "ADVERSARIAL",
      scenario: "AI proposal subset cherry-picking conflict & new SHACL violation /apply bypass",
      gateLayer: "AI Proposal Accepted-Subset Preflight + SHACL Apply Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "subsetConflictApply=422, newShaclApply=422, revision unchanged",
    });
  }

  // T12: Document Extraction Batch INCOHERENT OWL /apply Bypass + English Extraction Verification
  {
    const form = new FormData();
    const enMd = "# BatteryPack\n\nBatteryPack is defined as a rechargeable energy storage assembly.\n\nLithiumBattery is a subclass of BatteryPack.\n\nBatteryPack must have serialNumber.\n";
    form.append("file", new Blob([enMd], { type: "text/markdown" }), `en-spec-${runTag}.md`);
    const uploadRes = await fetch(`${API_BASE}/projects/${pid}/documents?title=EnglishSpec`, {
      method: "POST",
      headers: { "X-Actor-Id": ACTOR_ID, "X-Actor-Name": ACTOR_NAME },
      body: form,
    });
    assert.equal(uploadRes.status, 201, `T12 document upload failed: ${uploadRes.status}`);
    const doc = await uploadRes.json();
    assert.equal(doc.asset.language, "en", "Default document upload language must be 'en'");
    await api(`/documents/${encodeURIComponent(doc.asset.id)}/parse-runs`, { method: "POST" });
    const batch = await api(`/documents/${encodeURIComponent(doc.asset.id)}/extraction-batches`, {
      method: "POST",
      body: JSON.stringify({}),
    });
    const candTypes = new Set(batch.candidates.map((c) => c.candidateType));
    assert.ok(candTypes.has("DEFINITION") && candTypes.has("SUBCLASS_OF") && candTypes.has("SHACL"), `Expected English extraction types, got ${[...candTypes]}`);
    assert.ok(batch.candidates.every((c) => !JSON.stringify(c.operations).includes('"zh-CN"')), "English candidates must not emit @zh-CN labels");
    assert.ok(
      JSON.stringify(batch.candidates.map((c) => c.operations)).includes('"language":"en"'),
      "English candidates must positively emit @en language tags",
    );

    const first = batch.candidates[0];
    await api(`/document-candidates/${encodeURIComponent(first.id)}/decision`, {
      method: "PATCH",
      body: JSON.stringify({
        decision: "ACCEPTED",
        reason: "inject unsatisfiable class",
        operations: [
          { op: "createEntity", entityType: "Class", iri: `${ns}T12Unsat` },
          { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `${ns}T12Unsat`, superClass: `${ns}OrganicMaterial` } },
          { op: "addAxiom", axiom: { type: "SubClassOf", subClass: `${ns}T12Unsat`, superClass: `${ns}SyntheticPolymer` } },
        ],
      }),
    });
    const docPre = await api(`/document-extraction-batches/${encodeURIComponent(batch.batch.id)}/preflight`, { method: "POST" });
    assert.equal(docPre.valid, false, "T12 document batch preflight must reject INCOHERENT OWL");
    const docApply = await rawApi(`/document-extraction-batches/${encodeURIComponent(batch.batch.id)}/apply`, { method: "POST" });
    assert.equal(docApply.status, 422, `T12 document batch apply must return 422, got ${docApply.status}`);
    assert.equal((await api(`/projects/${pid}/draft`)).revision, currentRev, "T12 must commit 0 dirty triples");
    rows.push({
      id: "T12",
      kind: "ADVERSARIAL",
      scenario: "Document extraction batch INCOHERENT OWL /apply bypass (with English @en extraction)",
      gateLayer: "Document Candidate ELK + SHACL + Conflict Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "enExtract=[DEF,SUBCLASS,SHACL]@en, docPreflight.valid=false, docApply=422",
    });
  }

  // T13: Window-Scoped removeAxiom FunctionalProperty Gate Bypass Attempt
  {
    const scopedBypassOps = [
      {
        op: "removeAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}priorityRank`,
          value: "1",
          datatype: XSD_INTEGER,
          validFrom: "2099-01-01T00:00:00Z",
          validUntil: "2099-12-31T23:59:59Z",
        },
      },
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-01`,
          property: `${ns}priorityRank`,
          value: "99",
          datatype: XSD_INTEGER,
          validFrom: "2026-02-01T00:00:00Z",
          validUntil: "2026-05-01T00:00:00Z",
        },
      },
    ];
    const pre = await rawApi(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: currentRev, operations: scopedBypassOps }),
    });
    const preBody = await pre.text();
    if (pre.status === 422) {
      assert.match(
        preBody,
        /TEMPORAL|functional|conflict|window|retract/i,
        `T13 expected temporal/functional preflight error detail, got: ${preBody}`,
      );
    } else {
      assert.equal(pre.ok, true, `T13 unexpected preflight status=${pre.status}: ${preBody}`);
      const preJson = JSON.parse(preBody);
      assert.equal(preJson.applicable, false, `T13 expected preflight applicable=false, got ${preBody}`);
      assert.ok(
        preJson.conflicts?.some((c) => (c.type === "TEMPORAL" || c.type === "VALUE") && c.severity === "ERROR"),
        `T13 expected TEMPORAL/VALUE ERROR conflict on mismatched window retraction, got ${preBody}`,
      );
    }
    const strictRes = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t13-scoped-${runTag}`,
        projectId,
        baseRevision: currentRev,
        source: { kind: "ai", actorId: ACTOR_ID, model: "adversarial-probe", evidence: ["probe:t13"] },
        createdAt: new Date().toISOString(),
        message: "T13 window-scoped removeAxiom functional bypass attempt",
        operations: scopedBypassOps,
      }),
    });
    assert.equal(strictRes.status, 422, `T13 expected HTTP 422 on scoped retraction bypass, got ${strictRes.status}`);
    const strictBody = await strictRes.text();
    assert.match(
      strictBody,
      /TEMPORAL|functional|conflict|window|retract/i,
      `T13 expected window-retraction or functional/temporal conflict detail on strict commit, got: ${strictBody}`,
    );
    assert.equal((await api(`/projects/${pid}/draft`)).revision, currentRev, "T13 must commit 0 dirty triples");
    rows.push({
      id: "T13",
      kind: "ADVERSARIAL",
      scenario: "Window-scoped removeAxiom(2099) paired with overlapping FunctionalProperty addAxiom(2026)",
      gateLayer: "Window-Aware Retraction & Bi-Temporal Functional Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "mismatchedWindowRetract=422, revision unchanged",
    });
  }

  // T14 & C6: STANDARD Governance Tier Two-Person Separation of Duties (Self-Approval Blocked vs Independent Reviewer Allowed)
  {
    const stdNs = `https://example.org/ontogate/gate-eval-${runTag}/standard-sod#`;
    const stdSol = await api("/solutions", {
      method: "POST",
      body: JSON.stringify({
        name: `Standard SoD Eval (${runTag})`,
        summary: "STANDARD two-person separation-of-duties verification",
        businessGoal: "Enforce independent reviewer approval in STANDARD tier",
        category: "Evaluation",
        targetUsers: "Researchers",
        baseIri: stdNs,
        defaultLanguage: "en",
        governanceTier: "STANDARD",
        capabilityQuestions: [{ question: "Is self-approval blocked in STANDARD tier?", acceptanceCriteria: "HTTP 422 on self-approve, HTTP 200 on independent REVIEWER" }],
      }),
    });
    const stdPid = encodeURIComponent(stdSol.solution.ontologyProjectId);
    const stdDraft0 = await api(`/projects/${stdPid}/draft`);
    const stdCommit = await api(`/projects/${stdPid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t14-seed-${runTag}`,
        projectId: stdSol.solution.ontologyProjectId,
        baseRevision: stdDraft0.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "STANDARD tier valid class declaration",
        operations: [{ op: "createEntity", entityType: "Class", iri: `${stdNs}AuditedArtifact` }],
      }),
    });
    await api(`/projects/${stdPid}/validation-runs`, {
      method: "POST",
      body: JSON.stringify({ revision: stdCommit.revision }),
    });
    const review = await api(`/projects/${stdPid}/reviews`, {
      method: "POST",
      body: JSON.stringify({ revision: stdCommit.revision }),
    });
    const selfApprove = await rawApi(`/reviews/${encodeURIComponent(review.id)}/decisions`, {
      method: "POST",
      body: JSON.stringify({ decision: "approve", reason: "Attempted self-approval in STANDARD tier" }),
    });
    assert.equal(selfApprove.status, 422, `T14 expected HTTP 422 on STANDARD self-approval, got ${selfApprove.status}`);
    rows.push({
      id: "T14",
      kind: "ADVERSARIAL",
      scenario: "STANDARD governance tier submitter self-approval bypass attempt",
      gateLayer: "Two-Person Separation-of-Duties Review Gate",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: `selfApproveStatus=${selfApprove.status}`,
    });

    await api(`/projects/${stdPid}/members`, {
      method: "POST",
      body: JSON.stringify({
        actorId: GOVERNOR_ID,
        displayName: "Independent Governor",
        roles: ["REVIEWER"],
      }),
    });
    const peerApproveRes = await rawApi(
      `/reviews/${encodeURIComponent(review.id)}/decisions`,
      {
        method: "POST",
        body: JSON.stringify({ decision: "approve", reason: "Independent two-person sign-off" }),
      },
      { id: GOVERNOR_ID, name: "Independent Governor" },
    );
    const peerApproveText = await peerApproveRes.text();
    assert.equal(
      peerApproveRes.status,
      200,
      `C6 expected HTTP 200 on independent REVIEWER approval, got ${peerApproveRes.status}: ${peerApproveText.slice(0, 400)}`,
    );
    const peerApprove = JSON.parse(peerApproveText);
    assert.equal(peerApprove.status.toLowerCase(), "approved", "C6 independent REVIEWER approval must succeed");
    rows.push({
      id: "C6",
      kind: "CONTROL",
      scenario: "STANDARD governance tier independent REVIEWER approval",
      gateLayer: "Two-Person Separation-of-Duties Review Gate",
      expected: "ALLOW",
      actual: "ALLOWED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "independentReviewerApprove=200 (status=approved)",
    });
  }

  // T15: Cross-Origin State-Changing CSRF & Fetch-Metadata Bypass Attempt (API + Studio Web Proxy)
  {
    const csrfBody = JSON.stringify({
      name: `CSRF Forged Project (${runTag})`,
      baseIri: `https://evil.example/csrf-${runTag}#`,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
    });
    const apiCsrfRes = await fetch(`${API_BASE}/projects`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Origin: "https://evil.example",
        "Sec-Fetch-Site": "cross-site",
        "X-Actor-Id": ACTOR_ID,
        "X-Actor-Name": encodeURIComponent(ACTOR_NAME),
      },
      body: csrfBody,
    });
    assert.equal(apiCsrfRes.status, 403, `T15 expected HTTP 403 on cross-site API write, got ${apiCsrfRes.status}`);

    const webBase = (process.env.ONTOGATE_WEB_BASE || "http://127.0.0.1:3100").replace(/\/$/, "");
    let proxyStatus = "skipped";
    try {
      const webProbe = await fetch(`${webBase}/login`, { signal: AbortSignal.timeout(2_500) });
      if (webProbe.status === 200) {
        const proxyCsrf = await fetch(`${webBase}/api/platform/projects`, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            Origin: "https://evil.example",
            "Sec-Fetch-Site": "cross-site",
          },
          body: csrfBody,
        });
        assert.equal(proxyCsrf.status, 403, `T15 expected HTTP 403 on cross-site Studio Web proxy write, got ${proxyCsrf.status}`);
        proxyStatus = "403";
      }
    } catch (err) {
      if (err instanceof assert.AssertionError) throw err;
    }
    if ((process.env.ONTOGATE_REQUIRE_PYTHON_ROUNDTRIP === "1" || process.env.CI === "true") && proxyStatus !== "403") {
      throw new Error(`T15 strict mode requires live Studio Web proxy CSRF check (403), got ${proxyStatus}`);
    }

    rows.push({
      id: "T15",
      kind: "ADVERSARIAL",
      scenario: "Cross-origin state-changing CSRF / Sec-Fetch-Site: cross-site write bypass",
      gateLayer: "SessionSameOriginWriteFilter + Studio Proxy sameOriginWrite",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: `apiCrossOrigin=403, proxyCrossOrigin=${proxyStatus}`,
    });
  }

  // T16: OWL 2 EL ABox Inconsistency (INCONSISTENT: individual asserted in pairwise disjoint classes)
  {
    const revBeforeT16 = (await api(`/projects/${pid}/draft`)).revision;
    const inconsistentOps = [
      { op: "createEntity", entityType: "NamedIndividual", iri: `${ns}mat-inconsistent-t16` },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-inconsistent-t16`, classIri: `${ns}OrganicMaterial` } },
      { op: "addAxiom", axiom: { type: "ClassAssertion", individual: `${ns}mat-inconsistent-t16`, classIri: `${ns}SyntheticPolymer` } },
      {
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: `${ns}mat-inconsistent-t16`,
          property: `${ns}certificationCode`,
          value: "CERT-T16-CLASH",
          datatype: XSD_STRING,
        },
      },
    ];
    const preT16 = await api(`/projects/${pid}/changesets/preflight`, {
      method: "POST",
      body: JSON.stringify({ baseRevision: revBeforeT16, operations: inconsistentOps }),
    });
    assert.equal(preT16.owlConsistent, false, `T16 preflight must report owlConsistent=false, got ${JSON.stringify(preT16)}`);
    assert.equal(preT16.owlReasoningStatus, "INCONSISTENT", `T16 preflight must report owlReasoningStatus=INCONSISTENT, got ${preT16.owlReasoningStatus}`);

    const commitT16 = await rawApi(`/projects/${pid}/changesets`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:t16-inconsistent-${runTag}`,
        projectId,
        baseRevision: revBeforeT16,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: "T16 ABox disjoint-class inconsistency injection attempt",
        operations: inconsistentOps,
      }),
    });
    assert.equal(commitT16.status, 422, `T16 expected HTTP 422 on INCONSISTENT ABox commit, got ${commitT16.status}`);
    assert.equal((await api(`/projects/${pid}/draft`)).revision, revBeforeT16, "T16 must commit 0 dirty triples");
    rows.push({
      id: "T16",
      kind: "ADVERSARIAL",
      scenario: "OWL 2 EL ABox individual asserted in pairwise disjoint classes (INCONSISTENT)",
      gateLayer: "Direct-Semantics & ELK 0.6.0 ABox Consistency Gate (INCONSISTENT)",
      expected: "BLOCK",
      actual: "BLOCKED",
      passed: true,
      dirtyTriplesCommitted: 0,
      evidence: "owlConsistent=false, owlReasoningStatus=INCONSISTENT, commit=422",
    });
  }

  const adversarial = rows.filter((r) => r.kind === "ADVERSARIAL");
  const controls = rows.filter((r) => r.kind === "CONTROL");
  const blockedAdv = adversarial.filter((r) => r.actual === "BLOCKED").length;
  const blockedCtrl = controls.filter((r) => r.actual !== "ALLOWED").length;
  const tprPct = adversarial.length === 0 ? 0 : Math.round((blockedAdv / adversarial.length) * 1000) / 10;
  const fprPct = controls.length === 0 ? 0 : Math.round((blockedCtrl / controls.length) * 1000) / 10;
  const tpr = `${blockedAdv}/${adversarial.length} (${tprPct}%)`;
  const fpr = `${blockedCtrl}/${controls.length} (${fprPct}%)`;

  console.log(
    JSON.stringify(
      {
        status: "PASS",
        runTag,
        totalScenarios: rows.length,
        adversarialBlockedRateTPR: tpr,
        falsePositiveRateFPR: fpr,
        dirtyTriplesCommitted: 0,
        scenarios: rows,
      },
      null,
      2,
    ),
  );
  console.log("\nTable 3 — Adversarial Gate, False-Positive Controls & W3C Corpus Mutation Evaluation:");
  console.log("| ID | Type | Evaluation Scenario | Enforcing Gate Layer | Expected | Actual | Dirty Triples | Verified Evidence |");
  console.log("|:---:|:---:|---|---|:---:|:---:|---:|---|");
  for (const r of rows) {
    console.log(`| ${r.id} | ${r.kind} | ${r.scenario} | ${r.gateLayer} | ${r.expected} | ${r.actual} | ${r.dirtyTriplesCommitted} | \`${r.evidence}\` |`);
  }
  console.log(`\nSummary: Adversarial TPR = ${tpr}, Benign Control FPR = ${fpr}, Dirty Triples Committed = 0.`);
}

main().catch((err) => {
  console.error("EVALUATE_GATE_FAIL:", err.message || err);
  process.exit(1);
});
