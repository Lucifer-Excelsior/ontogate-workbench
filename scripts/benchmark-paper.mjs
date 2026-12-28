#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/**
 * OntoGate Empirical Scalability, Expressive EL++ Baseline Decomposition & Open Corpus Benchmark (Zero API Keys)
 *
 * Reproducibly measures wall-clock latency using non-parametric summaries
 * (Median P50, Interquartile Range [Q1–Q3], and Max) with explicit discarded warm-up runs across:
 *
 *   Part A — Expressive OWL 2 EL (EL++) Scaling Tiers (N = 50, 200, 500, 1000, 2500, 5000 entities)
 *            combining SubClassOf trees, pairwise DisjointClasses, existential restrictions (owl:someValuesFrom),
 *            conjunctive definitions (owl:intersectionOf), SubObjectPropertyOf, owl:TransitiveProperty,
 *            ABox ObjectPropertyAssertion + bi-temporal DataPropertyAssertion graphs, and proportional
 *            SHACL Core shapes (minCount, maxCount, datatype, regex pattern):
 *            1. Atomic ChangeSet commit (R = 5 warm repeats across isolated projects, Median [Q1–Q3])
 *            2. Unified All-Layer Preflight Gate (TEMPORAL overlap + ELK + SHACL, n = 10 warm runs)
 *            3. Bi-Temporal `state-at` Time-Travel Query (n = 10 warm runs)
 *            4. Deterministic TBox Graph Analytics (2-hop Smoothed Adamic-Adar, n = 10 warm runs)
 *            5. Layered Validation Gate (Jena RDF + ELK OWL 2 EL + Jena SHACL, n = 10 warm runs) WITH
 *               paired direct library decomposition (shaclDurationMs + owlDurationMs vs. wrapper overhead)
 *            6. Portable W3C Bi-Temporal Export (`timeline.ttl`, n = 10 warm runs, Median [Q1–Q3] & KiB)
 *            7. Immutable Release Package ZIP (`POST /releases` + `GET /package`, R = 5 warm repeats, Median [Q1–Q3] & KiB)
 *
 *   Part B — Real-World Official W3C, OBO Foundry & OWL 2 DL Benchmark Ontologies (345 to 11,705 triples):
 *            Imports six unmodified official ontologies — W3C PROV-O (`prov-o.ttl`), W3C/OGC SOSA (`sosa.ttl`),
 *            W3C/OGC SSN (`ssn.ttl`), Manchester Pizza OWL 2 DL (`pizza.owl`), OBO Foundry Symptom Ontology
 *            (`symp.owl`, 8,763 triples, pure OWL 2 EL `COHERENT_COMPLETE`), and OBO Foundry Relation Ontology
 *            (`ro.owl`, 11,705 triples) — plus a 7th companion SHACL Core + disjoint-ABox `INCONSISTENT`
 *            diagnostic fixture over W3C PROV-O, reporting Median [Q1–Q3] across R = 5 warm imports and
 *            n = 10 warm validation & analytics runs.
 */

import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { chmod, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import os from "node:os";
import { dirname, join, resolve } from "node:path";
import { performance } from "node:perf_hooks";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);
const API_BASE = (process.env.PLATFORM_API_BASE_URL || "http://127.0.0.1:8080/api/v1").replace(/\/$/, "");
const ACTOR_ID = process.env.ONTOGATE_ACTOR_ID || "urn:user:benchmark-runner";
const ACTOR_NAME = process.env.ONTOGATE_ACTOR_NAME || "OntoGate Benchmark Runner";
const IS_SMOKE = process.env.ONTOGATE_BENCHMARK_SMOKE === "1";
const PYTHON_BIN = process.env.ONTOGATE_PYTHON_BIN || "python3";
const API_CONTAINER = process.env.ONTOGATE_API_CONTAINER || "ontogate-ontogate-api-1";
const PG_CONTAINER = process.env.ONTOGATE_PG_CONTAINER || "ontogate-postgres-1";
const JVM_BASELINE_CP = process.env.ONTOGATE_JVM_BASELINE_CP || "";
const ISOLATE_TIERS = process.env.ONTOGATE_BENCHMARK_ISOLATE_TIERS === "1";
const parsedRepeats = Number(process.env.ONTOGATE_BENCHMARK_REPEATS || (IS_SMOKE ? "2" : "10"));
const REPEATS = Number.isFinite(parsedRepeats) ? Math.max(IS_SMOKE ? 1 : 5, Math.floor(parsedRepeats)) : 10;
const WRITE_REPEATS = Math.min(REPEATS, Math.max(IS_SMOKE ? 1 : 5, Number(process.env.ONTOGATE_BENCHMARK_WRITE_REPEATS || (IS_SMOKE ? "1" : "5"))));
const WARMUP_RUNS = IS_SMOKE ? 0 : 1;
const READ_WARMUP_RUNS = IS_SMOKE ? 0 : 3;
const OUTPUT_PATH = resolve(process.env.ONTOGATE_BENCHMARK_OUT || "results/benchmark-latest.json");
const SCALES = (process.env.ONTOGATE_BENCHMARK_SCALES || "50,200,500,1000,2500,5000")
  .split(",")
  .map((s) => Number(s.trim()))
  .filter((n) => Number.isFinite(n) && n >= 10);

const RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
const XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
const OWL_TRANSITIVE = "http://www.w3.org/2002/07/owl#TransitiveProperty";
const OWL_FUNCTIONAL = "http://www.w3.org/2002/07/owl#FunctionalProperty";

async function api(path, options = {}) {
  const response = await fetch(`${API_BASE}${path}`, {
    ...options,
    headers: {
      "X-Actor-Id": ACTOR_ID,
      "X-Actor-Name": encodeURIComponent(ACTOR_NAME),
      "X-Tenant-Id": "urn:tenant:local",
      "X-Organization-Id": "urn:organization:local",
      ...(options.body ? { "Content-Type": "application/json" } : {}),
      ...options.headers,
    },
  });
  const text = await response.text();
  if (!response.ok) {
    throw new Error(`${options.method || "GET"} ${path} failed (${response.status}): ${text.slice(0, 600)}`);
  }
  return text ? JSON.parse(text) : null;
}

async function timed(fn) {
  const start = performance.now();
  const value = await fn();
  return { value, ms: Number((performance.now() - start).toFixed(2)) };
}

function quantile(sorted, p) {
  if (sorted.length === 0) return 0;
  const idx = (sorted.length - 1) * p;
  const lo = Math.floor(idx);
  const hi = Math.ceil(idx);
  if (lo === hi) return sorted[lo];
  return Number((sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - lo)).toFixed(2));
}

function summarize(rawSamples) {
  const sorted = [...rawSamples].sort((a, b) => a - b);
  const n = sorted.length;
  const min = n > 0 ? sorted[0] : 0;
  const max = n > 0 ? sorted[n - 1] : 0;
  const rawMean = n > 0 ? rawSamples.reduce((acc, v) => acc + v, 0) / n : 0;
  const mean = Number(rawMean.toFixed(2));
  const variance = n > 1 ? rawSamples.reduce((acc, v) => acc + (v - rawMean) ** 2, 0) / (n - 1) : 0;
  const stddev = Number(Math.sqrt(variance).toFixed(2));
  return {
    min,
    mean,
    stddev,
    median: quantile(sorted, 0.5),
    q1: quantile(sorted, 0.25),
    q3: quantile(sorted, 0.75),
    p95: quantile(sorted, 0.95),
    max,
    samples: rawSamples,
  };
}

function pickSummary(stat) {
  return {
    min: stat.min,
    mean: stat.mean,
    stddev: stat.stddev,
    median: stat.median,
    q1: stat.q1,
    q3: stat.q3,
    p95: stat.p95,
    max: stat.max,
    samples: stat.samples,
  };
}

async function statsMs(fn, runs = REPEATS, extractors = {}, warmupRuns = WARMUP_RUNS) {
  for (let w = 0; w < warmupRuns; w += 1) {
    await fn();
  }
  const samples = [];
  const extracted = Object.fromEntries(Object.keys(extractors).map((k) => [k, []]));
  let lastValue = null;
  for (let i = 0; i < runs; i += 1) {
    const r = await timed(fn);
    samples.push(r.ms);
    lastValue = r.value;
    for (const [k, fnEx] of Object.entries(extractors)) {
      extracted[k].push(Number((fnEx(r.value, r.ms) ?? 0).toFixed(2)));
    }
  }
  const summary = summarize(samples);
  const extraSummaries = Object.fromEntries(
    Object.entries(extracted).map(([k, arr]) => [k, summarize(arr)]),
  );
  return { value: lastValue, ...summary, extra: extraSummaries };
}

function fmtMedIqr(stat) {
  return `${stat.median} [${stat.q1}–${stat.q3}]`;
}

function buildOntologyOperations(ns, totalEntities) {
  const classCount = Math.max(8, Math.round((totalEntities * 0.25) / 4) * 4);
  const definedClassCount = Math.max(2, Math.floor(classCount * 0.15));
  const individualCount = Math.max(4, totalEntities - classCount);
  const ops = [];

  ops.push({ op: "createEntity", entityType: "Class", iri: `${ns}GovernedEntity` });
  ops.push({ op: "setAnnotation", iri: `${ns}GovernedEntity`, predicate: RDFS_LABEL, value: "Governed Entity", language: "en" });

  // Transitive + SubObjectPropertyOf meronymic hierarchy (pure EL++)
  ops.push({ op: "createEntity", entityType: "ObjectProperty", iri: `${ns}partOf` });
  ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyCharacteristic", property: `${ns}partOf`, characteristic: OWL_TRANSITIVE } });
  ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: `${ns}partOf`, domain: `${ns}GovernedEntity` } });
  ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: `${ns}partOf`, range: `${ns}GovernedEntity` } });

  ops.push({ op: "createEntity", entityType: "ObjectProperty", iri: `${ns}directPartOf` });
  ops.push({ op: "addAxiom", axiom: { type: "SubObjectPropertyOf", subProperty: `${ns}directPartOf`, superProperty: `${ns}partOf` } });

  // Functional bi-temporal status + identifier datatype properties
  ops.push({ op: "createEntity", entityType: "DatatypeProperty", iri: `${ns}status` });
  ops.push({ op: "setAnnotation", iri: `${ns}status`, predicate: RDFS_LABEL, value: "status", language: "en" });
  ops.push({ op: "addAxiom", axiom: { type: "DatatypePropertyCharacteristic", property: `${ns}status`, characteristic: OWL_FUNCTIONAL } });
  ops.push({ op: "createEntity", entityType: "DatatypeProperty", iri: `${ns}identifier` });
  ops.push({ op: "setAnnotation", iri: `${ns}identifier`, predicate: RDFS_LABEL, value: "identifier", language: "en" });

  ops.push({
    op: "addShape",
    shape: {
      id: `${ns}GovernedEntityStatusShape`,
      targetClass: `${ns}GovernedEntity`,
      path: `${ns}status`,
      datatype: XSD_STRING,
      minCount: 1,
      pattern: "^(ACTIVE|VERIFIED)$",
      message: "Every GovernedEntity must carry a valid ACTIVE or VERIFIED status.",
      language: "en",
    },
  });
  ops.push({
    op: "addShape",
    shape: {
      id: `${ns}GovernedEntityIdShape`,
      targetClass: `${ns}GovernedEntity`,
      path: `${ns}identifier`,
      datatype: XSD_STRING,
      minCount: 1,
      minLength: 3,
      message: "Every GovernedEntity must declare a non-empty identifier.",
      language: "en",
    },
  });

  // 4 top-level disjoint branches; each branch forms a balanced 3-ary taxonomy tree (realistic depth 3–6)
  for (let c = 0; c < classCount; c += 1) {
    const iri = `${ns}Concept_${c}`;
    ops.push({ op: "createEntity", entityType: "Class", iri });
    ops.push({ op: "setAnnotation", iri, predicate: RDFS_LABEL, value: `Concept ${c}`, language: "en" });
    const branch = c % 4;
    const localIdx = Math.floor(c / 4);
    const superIri =
      localIdx === 0
        ? `${ns}GovernedEntity`
        : `${ns}Concept_${Math.floor((localIdx - 1) / 3) * 4 + branch}`;
    ops.push({ op: "addAxiom", axiom: { type: "SubClassOf", subClass: iri, superClass: superIri } });
  }
  for (let a = 0; a < 4; a += 1) {
    for (let b = a + 1; b < 4; b += 1) {
      ops.push({ op: "addAxiom", axiom: { type: "DisjointClasses", classIri: `${ns}Concept_${a}`, disjointClass: `${ns}Concept_${b}` } });
    }
  }

  // Domain/range & subPropertyOf object-property network within compatible branches ((l + 4) shares branch l % 4)
  const linkCount = Math.min(classCount, Math.max(8, Math.floor(classCount * 0.6)));
  for (let l = 0; l < linkCount; l += 1) {
    const propIri = `${ns}link_${l}`;
    ops.push({ op: "createEntity", entityType: "ObjectProperty", iri: propIri });
    ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: propIri, domain: `${ns}Concept_${l % classCount}` } });
    ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: propIri, range: `${ns}Concept_${(l + 4) % classCount}` } });
    if (l >= 4) {
      ops.push({ op: "addAxiom", axiom: { type: "SubObjectPropertyOf", subProperty: propIri, superProperty: `${ns}link_${l % 4}` } });
    }
  }

  // Uncapped proportional SHACL shapes scaling genuinely with TBox size up to N=5000
  const proportionalShapes = Math.max(2, Math.floor(classCount * 0.12));
  for (let s = 0; s < proportionalShapes; s += 1) {
    const targetIdx = (s * 4) % classCount;
    ops.push({
      op: "addShape",
      shape: {
        id: `${ns}ConceptBranchShape_${s}`,
        targetClass: `${ns}Concept_${targetIdx}`,
        path: `${ns}directPartOf`,
        classIri: `${ns}GovernedEntity`,
        maxCount: 2,
        message: `Concept_${targetIdx} instances may declare at most two directPartOf links.`,
        language: "en",
      },
    });
  }

  // Expressive EL++ TBox module: existential restrictions (owl:someValuesFrom) & conjunctive equivalences (owl:intersectionOf)
  const ttlLines = [
    "@prefix owl: <http://www.w3.org/2002/07/owl#> .",
    "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .",
    `@prefix ex: <${ns}> .`,
  ];
  const existentialCount = Math.min(classCount, Math.max(6, Math.floor(classCount * 0.5)));
  for (let e = 0; e < existentialCount; e += 1) {
    const propLocal = `link_${e % linkCount}`;
    const fillerLocal = `Concept_${(e + 4) % classCount}`;
    ttlLines.push(
      `ex:Concept_${e} rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:${propLocal} ; owl:someValuesFrom ex:${fillerLocal} ] .`,
    );
  }
  for (let d = 0; d < definedClassCount; d += 1) {
    const baseLocal = `Concept_${d % classCount}`;
    const propLocal = `link_${d % linkCount}`;
    const fillerLocal = `Concept_${(d + 4) % classCount}`;
    ttlLines.push(
      `ex:DefinedProfile_${d} a owl:Class ; rdfs:label "Defined Profile ${d}"@en ; owl:equivalentClass [ a owl:Class ; owl:intersectionOf ( ex:${baseLocal} [ a owl:Restriction ; owl:onProperty ex:${propLocal} ; owl:someValuesFrom ex:${fillerLocal} ] ) ] .`,
    );
  }
  ops.push({ op: "importRdfModule", turtle: ttlLines.join("\n") });

  // ABox individuals with ClassAssertion, ObjectPropertyAssertion (8-level meronymic assemblies + branch-safe existential links), and bi-temporal DataPropertyAssertion
  for (let i = 0; i < individualCount; i += 1) {
    const indIri = `${ns}item_${i}`;
    const conceptIdx = i % classCount;
    ops.push({ op: "createEntity", entityType: "NamedIndividual", iri: indIri });
    ops.push({ op: "addAxiom", axiom: { type: "ClassAssertion", individual: indIri, classIri: `${ns}GovernedEntity` } });
    ops.push({ op: "addAxiom", axiom: { type: "ClassAssertion", individual: indIri, classIri: `${ns}Concept_${conceptIdx}` } });
    if (i % 8 !== 7 && i + 1 < individualCount) {
      ops.push({
        op: "addAxiom",
        axiom: { type: "ObjectPropertyAssertion", subject: indIri, property: `${ns}directPartOf`, object: `${ns}item_${i + 1}` },
      });
    }
    if (i + 4 < individualCount && conceptIdx < linkCount) {
      ops.push({
        op: "addAxiom",
        axiom: { type: "ObjectPropertyAssertion", subject: indIri, property: `${ns}link_${conceptIdx}`, object: `${ns}item_${i + 4}` },
      });
    }
    ops.push({
      op: "addAxiom",
      axiom: { type: "DataPropertyAssertion", subject: indIri, property: `${ns}identifier`, value: `ENT-${String(i).padStart(5, "0")}`, datatype: XSD_STRING },
    });
    ops.push({
      op: "addAxiom",
      axiom: {
        type: "DataPropertyAssertion",
        subject: indIri,
        property: `${ns}status`,
        value: i % 2 === 0 ? "ACTIVE" : "VERIFIED",
        datatype: XSD_STRING,
        validFrom: "2026-01-01T00:00:00Z",
        validUntil: "2026-06-30T23:59:59Z",
      },
    });
  }

  return {
    ops,
    classCount: classCount + definedClassCount + 1,
    individualCount,
    shaclShapeCount: proportionalShapes + 2,
    existentialAxiomCount: existentialCount,
    intersectionAxiomCount: definedClassCount,
  };
}

async function createAndCommitScaleProject(runTag, totalEntities, sampleIdx, enforceGate = true) {
  const ns = `https://example.org/ontogate/bench-${runTag}-${totalEntities}-r${sampleIdx}#`;
  const project = await api("/projects", {
    method: "POST",
    body: JSON.stringify({
      name: `OntoGate Benchmark N=${totalEntities} (${runTag}#${sampleIdx})`,
      baseIri: ns,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
    }),
  });
  const pid = encodeURIComponent(project.id);
  const built = buildOntologyOperations(ns, totalEntities);
  const commit = await timed(() =>
    api(`/projects/${pid}/changesets${enforceGate ? "" : "?enforceGate=false"}`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: `urn:changeset:bench-${runTag}-${totalEntities}-r${sampleIdx}`,
        projectId: project.id,
        baseRevision: project.revision,
        source: { kind: "human", actorId: ACTOR_ID },
        createdAt: new Date().toISOString(),
        message: `Benchmark expressive EL++ + SHACL load (N=${totalEntities})`,
        operations: built.ops,
      }),
    }),
  );
  return { ns, project, pid, built, commit };
}

function parseXmxMiB(text) {
  if (!text) return null;
  const match = String(text).match(/-Xmx(\d+)([kmgKMG]?)/);
  if (!match) return null;
  const amount = Number(match[1]);
  if (!Number.isFinite(amount) || amount <= 0) return null;
  const unit = (match[2] || "").toLowerCase();
  if (unit === "g") return amount * 1024;
  if (unit === "m") return amount;
  if (unit === "k") return Math.round(amount / 1024);
  return Math.round(amount / (1024 * 1024));
}

async function detectRuntimeVersions() {
  const out = {
    javaVersion: "21 (Eclipse Temurin)",
    jvmMaxHeapMiB: parseXmxMiB(`${process.env.JAVA_OPTS || ""} ${process.env.JAVA_TOOL_OPTIONS || ""}`),
    postgresVersion: "17",
    pythonVersion: null,
    rdflibVersion: null,
    owlrlVersion: null,
    pyshaclVersion: null,
  };
  try {
    const ready = await api("/health/ready");
    const reportedHeap = ready?.components?.jvm?.metrics?.maxHeapMiB;
    if (typeof reportedHeap === "number" && Number.isFinite(reportedHeap) && reportedHeap > 0) {
      out.jvmMaxHeapMiB = Math.round(reportedHeap);
    }
  } catch {
    // optional telemetry field
  }
  try {
    const { stdout } = await execFileAsync(
      PYTHON_BIN,
      [
        "-c",
        "import json, platform, rdflib, owlrl, pyshacl; print(json.dumps({'python': platform.python_version(), 'rdflib': rdflib.__version__, 'owlrl': getattr(owlrl, '__version__', '7.x'), 'pyshacl': pyshacl.__version__}))",
      ],
      { env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" }, timeout: 10_000 },
    );
    const py = JSON.parse(stdout.trim());
    out.pythonVersion = py.python;
    out.rdflibVersion = py.rdflib;
    out.owlrlVersion = py.owlrl;
    out.pyshaclVersion = py.pyshacl;
  } catch {
    // Python optional in smoke runs
  }
  try {
    const { stdout, stderr } = await execFileAsync("docker", ["exec", API_CONTAINER, "java", "-version"], { timeout: 5_000 });
    const first = String(stdout || stderr || "")
      .trim()
      .split("\n")
      .map((line) => line.trim())
      .find((line) => line.length > 0 && !line.startsWith("Picked up "));
    if (first) out.javaVersion = first;
  } catch {
    // ignore when running outside Docker container name
  }
  if (out.jvmMaxHeapMiB === null) {
    try {
      const { stdout } = await execFileAsync(
        "docker",
        [
          "exec",
          API_CONTAINER,
          "sh",
          "-c",
          'tr "\\0" " " < /proc/1/cmdline 2>/dev/null; printf " %s %s\\n" "${JAVA_OPTS:-}" "${JAVA_TOOL_OPTIONS:-}"',
        ],
        { timeout: 5_000 },
      );
      const parsedFromFlags = parseXmxMiB(stdout);
      if (parsedFromFlags !== null) {
        out.jvmMaxHeapMiB = parsedFromFlags;
      } else {
        const flagsRes = await execFileAsync(
          "docker",
          [
            "exec",
            API_CONTAINER,
            "sh",
            "-c",
            'java ${JAVA_OPTS:-} ${JAVA_TOOL_OPTIONS:-} -XX:+PrintFlagsFinal -version 2>&1',
          ],
          { timeout: 10_000 },
        );
        const maxHeapMatch = String(flagsRes.stdout || flagsRes.stderr || "").match(/MaxHeapSize\s*[:=]\s*(\d+)/);
        if (maxHeapMatch) {
          out.jvmMaxHeapMiB = Math.round(Number(maxHeapMatch[1]) / (1024 * 1024));
        }
      }
    } catch {
      // ignore when not running inside Docker container
    }
  }
  try {
    const { stdout } = await execFileAsync("docker", ["exec", PG_CONTAINER, "postgres", "--version"], { timeout: 5_000 });
    if (stdout?.trim()) out.postgresVersion = stdout.trim();
  } catch {
    // keep default "17"
  }
  return out;
}

async function readStoreState() {
  let namedGraphCount = null;
  let projectCount = null;
  try {
    const ready = await api("/health/ready");
    const ng = ready?.components?.tdb2?.metrics?.namedGraphCount;
    if (typeof ng === "number" && Number.isFinite(ng)) {
      namedGraphCount = ng;
    }
    const reconCount = ready?.components?.storageReconciliation?.metrics?.projectCount;
    if (typeof reconCount === "number" && Number.isFinite(reconCount)) {
      projectCount = reconCount;
    }
  } catch {
    // optional telemetry
  }
  try {
    const projects = await api("/projects");
    if (Array.isArray(projects)) {
      projectCount = projects.length;
    }
  } catch {
    // keep fallback from /health/ready
  }
  return { projectCount, namedGraphCount };
}

async function resetStoreForIsolatedTier() {
  if (!ISOLATE_TIERS) return;
  await execFileAsync("docker", ["compose", "down", "-v"], { timeout: 120_000 });
  await execFileAsync("docker", ["compose", "up", "-d", "--wait"], { timeout: 180_000 });
  for (let i = 0; i < 40; i += 1) {
    try {
      const ready = await api("/health/ready");
      if (ready?.status === "READY") return;
    } catch {
      // wait for stack readiness
    }
    await new Promise((r) => setTimeout(r, 1500));
  }
  throw new Error("OntoGate API did not reach READY after isolated tier volume reset");
}

async function measureStandaloneJvmBaseline(releaseId) {
  if (IS_SMOKE || process.env.ONTOGATE_SKIP_JVM_BASELINE === "1") return null;
  const tmpDir = await mkdtemp(join(os.tmpdir(), "ontogate-jvm-bench-"));
  const containerZipPath = `/tmp/ontogate-jvm-bench-${randomUUID().slice(0, 8)}.zip`;
  let copiedToContainer = false;
  try {
    const headers = {
      "X-Actor-Id": ACTOR_ID,
      "X-Actor-Name": encodeURIComponent(ACTOR_NAME),
      "X-Tenant-Id": "urn:tenant:local",
      "X-Organization-Id": "urn:organization:local",
    };
    const pkgRes = await fetch(`${API_BASE}/releases/${encodeURIComponent(releaseId)}/package`, { headers });
    assert.equal(pkgRes.status, 200);
    const zipPath = join(tmpDir, "release.zip");
    await writeFile(zipPath, new Uint8Array(await pkgRes.arrayBuffer()));
    await chmod(zipPath, 0o644);

    let stdout;
    let stderr = "";
    if (JVM_BASELINE_CP) {
      ({ stdout, stderr } = await execFileAsync(
        "java",
        ["-Xmx1536m", "-cp", JVM_BASELINE_CP, "io.ontogate.ontology.benchmark.StandaloneJvmKrBaselineCli", zipPath, String(REPEATS)],
        { timeout: 900_000, maxBuffer: 16 * 1024 * 1024 },
      ));
    } else {
      await execFileAsync("docker", ["cp", zipPath, `${API_CONTAINER}:${containerZipPath}`], { timeout: 30_000 });
      copiedToContainer = true;
      ({ stdout, stderr } = await execFileAsync(
        "docker",
        [
          "exec",
          API_CONTAINER,
          "java",
          "-Xmx1536m",
          "-cp",
          "/app/classes:/app/lib/*",
          "io.ontogate.ontology.benchmark.StandaloneJvmKrBaselineCli",
          containerZipPath,
          String(REPEATS),
        ],
        { timeout: 900_000, maxBuffer: 16 * 1024 * 1024 },
      ));
    }
    const jsonLine = String(stdout || "")
      .trim()
      .split("\n")
      .map((line) => line.trim())
      .filter((line) => line.startsWith("{") && line.endsWith("}"))
      .at(-1);
    if (!jsonLine) {
      throw new Error(
        `StandaloneJvmKrBaselineCli produced no JSON output: stdout=${String(stdout || "").slice(0, 300)} stderr=${String(stderr || "").slice(-400)}`,
      );
    }
    const parsed = JSON.parse(jsonLine);
    return {
      parseMs: summarize(parsed.parseSamples),
      inMemoryJenaShaclMs: summarize(parsed.inMemoryJenaShaclSamples),
      inMemoryElkMs: summarize(parsed.inMemoryElkSamples),
      inMemoryCombinedJvmMs: summarize(parsed.inMemoryCombinedJvmSamples),
      parseAndCombinedJvmMs: summarize(parsed.parseAndCombinedJvmSamples),
      separatedGraphs: Boolean(parsed.separatedGraphs),
      runtime: parsed.runtime || null,
    };
  } catch (err) {
    const msg = String(err?.stderr || err?.message || err);
    if (
      msg.includes("ClassNotFoundException") ||
      msg.includes("Could not find or load main class") ||
      msg.includes("No such container") ||
      msg.includes("ENOENT")
    ) {
      return null;
    }
    throw err;
  } finally {
    if (copiedToContainer) {
      try {
        await execFileAsync("docker", ["exec", API_CONTAINER, "rm", "-f", containerZipPath], { timeout: 10_000 });
      } catch {
        // ignore cleanup failure
      }
    }
    await rm(tmpDir, { recursive: true, force: true });
  }
}

async function measureExternalPyShaclBaseline(pid, revision, releaseId) {
  if (IS_SMOKE || process.env.ONTOGATE_SKIP_PYSHACL_BASELINE === "1") return null;
  const tmpDir = await mkdtemp(join(os.tmpdir(), "ontogate-pyshacl-bench-"));
  try {
    const headers = {
      "X-Actor-Id": ACTOR_ID,
      "X-Actor-Name": encodeURIComponent(ACTOR_NAME),
      "X-Tenant-Id": "urn:tenant:local",
      "X-Organization-Id": "urn:organization:local",
    };
    const draft = await api(`/projects/${pid}/draft`);
    const pkgRes = await fetch(`${API_BASE}/releases/${encodeURIComponent(releaseId)}/package`, { headers });
    assert.equal(pkgRes.status, 200);
    const zipPath = join(tmpDir, "release.zip");
    await writeFile(zipPath, new Uint8Array(await pkgRes.arrayBuffer()));
    const pyScript = `
import json, time, zipfile, rdflib, pyshacl
zp = ${JSON.stringify(zipPath)}
runs = ${REPEATS}

with zipfile.ZipFile(zp, "r") as zf:
    ont_bytes = zf.read("ontology.ttl")
    shapes_bytes = zf.read("shapes.ttl")

def parse_once():
    t0 = time.perf_counter()
    og = rdflib.Graph()
    og.parse(data=ont_bytes, format="turtle")
    sg = rdflib.Graph()
    sg.parse(data=shapes_bytes, format="turtle")
    return og, sg, round((time.perf_counter() - t0) * 1000.0, 2)

def clone_graph(src):
    dst = rdflib.Graph()
    for t in src:
        dst.add(t)
    return dst

def validate_in_memory(ont_g, shapes_g, inference_mode):
    work_g = clone_graph(ont_g)
    t0 = time.perf_counter()
    conforms, _, _ = pyshacl.validate(work_g, shacl_graph=shapes_g, inference=inference_mode)
    assert conforms, f"External pySHACL baseline ({inference_mode}) must conform"
    return round((time.perf_counter() - t0) * 1000.0, 2)

# 1 discarded warm-up
ont_g, shapes_g, _ = parse_once()
validate_in_memory(ont_g, shapes_g, "rdfs")

parse_samples = []
in_mem_rdfs_samples = []
parse_and_rdfs_samples = []
for _ in range(runs):
    _, _, p_ms = parse_once()
    v_ms = validate_in_memory(ont_g, shapes_g, "rdfs")
    parse_samples.append(p_ms)
    in_mem_rdfs_samples.append(v_ms)
    parse_and_rdfs_samples.append(round(p_ms + v_ms, 2))

validate_in_memory(ont_g, shapes_g, "owlrl")
owlrl_runs = runs
in_mem_owlrl_samples = [validate_in_memory(ont_g, shapes_g, "owlrl") for _ in range(owlrl_runs)]

print(json.dumps({
    "parseSamples": parse_samples,
    "inMemoryRdfsSamples": in_mem_rdfs_samples,
    "parseAndRdfsSamples": parse_and_rdfs_samples,
    "inMemoryOwlRlSamples": in_mem_owlrl_samples,
    "owlRlRepeats": owlrl_runs,
    "separatedGraphs": True,
    "ontologyStatements": ${draft.ontologyStatementCount},
    "shapeStatements": ${draft.shapeStatementCount},
}))
`;
    const { stdout } = await execFileAsync(PYTHON_BIN, ["-c", pyScript], {
      env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" },
      timeout: 900_000,
    });
    const parsed = JSON.parse(stdout.trim());
    return {
      parseMs: summarize(parsed.parseSamples),
      inMemoryRdfsValidateMs: summarize(parsed.inMemoryRdfsSamples),
      parseAndRdfsValidateMs: summarize(parsed.parseAndRdfsSamples),
      inMemoryOwlRlValidateMs: summarize(parsed.inMemoryOwlRlSamples),
      owlRlRepeats: parsed.owlRlRepeats,
      separatedGraphs: Boolean(parsed.separatedGraphs),
    };
  } catch (err) {
    const msg = String(err?.stderr || err?.message || err);
    if (msg.includes("No module named") || msg.includes("ENOENT")) {
      return null;
    }
    throw err;
  } finally {
    await rm(tmpDir, { recursive: true, force: true });
  }
}

async function benchmarkScale(runTag, totalEntities) {
  const storeStateBeforeTier = await readStoreState();
  if (WARMUP_RUNS > 0) {
    await createAndCommitScaleProject(runTag, totalEntities, "warmup");
  }
  const commitSamples = [];
  let active = null;
  for (let r = 0; r < WRITE_REPEATS; r += 1) {
    const res = await createAndCommitScaleProject(runTag, totalEntities, r);
    commitSamples.push(res.commit.ms);
    active = res;
  }
  const commitStats = summarize(commitSamples);
  const { ns, pid, built, commit } = active;
  const revision = commit.value.revision;
  const statementCount = commit.value.ontologyStatementCount;
  const shapeCount = commit.value.shapeStatementCount;
  assert.ok(shapeCount > 18, "Benchmark must execute against proportional non-trivial SHACL shapes");

  // Unified All-Layer Preflight Gate (TEMPORAL overlap + ELK + SHACL)
  const preflight = await statsMs(
    () =>
      api(`/projects/${pid}/changesets/preflight`, {
        method: "POST",
        body: JSON.stringify({
          baseRevision: revision,
          operations: [
            {
              op: "addAxiom",
              axiom: {
                type: "DataPropertyAssertion",
                subject: `${ns}item_0`,
                property: `${ns}status`,
                value: "CONFLICTING_STATE",
                datatype: XSD_STRING,
                validFrom: "2026-03-01T00:00:00Z",
                validUntil: "2026-12-31T23:59:59Z",
              },
            },
          ],
        }),
      }),
    REPEATS,
    {
      shaclDirectMs: (v) => v.shaclDurationMs,
      owlDirectMs: (v) => v.owlDurationMs,
    },
  );
  assert.ok(preflight.value.conflicts.some((c) => c.type === "TEMPORAL"), "Preflight must detect TEMPORAL conflict");
  assert.equal(preflight.value.shaclConforms, false, "Preflight must also detect SHACL regex violation on CONFLICTING_STATE");

  // Bi-Temporal state-at query
  const stateAt = await statsMs(() => api(`/projects/${pid}/abox/state-at?validAt=2026-03-15T00:00:00Z`), REPEATS, {}, READ_WARMUP_RUNS);
  assert.ok(stateAt.value.facts.length >= built.individualCount);

  // Deterministic 2-hop TBox Graph Analytics
  const analytics = await statsMs(() => api(`/projects/${pid}/graph-analytics`), REPEATS, {}, READ_WARMUP_RUNS);

  // Layered Validation Gate WITH honest pure-engine vs. conversion/entailment vs. wrapper decomposition + JVM heap
  const validation = await statsMs(
    () =>
      api(`/projects/${pid}/validation-runs`, {
        method: "POST",
        body: JSON.stringify({ revision }),
      }),
    REPEATS,
    {
      pureShaclMs: (v) => v.shaclValidatorDurationMs ?? v.shaclDurationMs ?? 0,
      shaclEntailmentMs: (v) => v.shaclEntailmentDurationMs ?? 0,
      pureElkMs: (v) => v.elkReasonerDurationMs ?? v.owlDurationMs ?? 0,
      owlConversionMs: (v) => v.owlConversionDurationMs ?? 0,
      pureEngineMs: (v) => (v.shaclValidatorDurationMs ?? 0) + (v.elkReasonerDurationMs ?? 0),
      bridgeAndEntailmentMs: (v) => (v.shaclEntailmentDurationMs ?? 0) + (v.owlConversionDurationMs ?? 0),
      shaclDirectMs: (v) => v.shaclDurationMs ?? 0,
      owlDirectMs: (v) => v.owlDurationMs ?? 0,
      directLibraryMs: (v) => (v.shaclDurationMs ?? 0) + (v.owlDurationMs ?? 0),
      wrapperOverheadMs: (v, ms) => Math.max(0, ms - ((v.shaclDurationMs ?? 0) + (v.owlDurationMs ?? 0))),
      usedHeapMiB: (v) => v.usedHeapMiB ?? 0,
      allocatedMiB: (v) => v.allocatedMiB ?? 0,
    },
  );
  assert.equal(validation.value.status, "passed");
  assert.equal(validation.value.owlConsistent, true);
  assert.equal(validation.value.owlCoherent, true);
  assert.equal(validation.value.shaclConforms, true);

  // W3C Bi-Temporal RDF Export (RDF 1.1 Reification + PROV-O + OWL-Time Turtle serialization)
  const timelineExport = await statsMs(async () => {
    const res = await fetch(`${API_BASE}/projects/${pid}/abox/timeline/export`, {
      headers: {
        "X-Actor-Id": ACTOR_ID,
        "X-Actor-Name": encodeURIComponent(ACTOR_NAME),
        "X-Tenant-Id": "urn:tenant:local",
        "X-Organization-Id": "urn:organization:local",
      },
    });
    assert.equal(res.status, 200);
    const ttl = await res.text();
    assert.ok(ttl.includes("BiTemporalFact"), "Exported timeline.ttl must contain ontogate:BiTemporalFact");
    return Buffer.byteLength(ttl, "utf8");
  });

  // Governed Solo Review + Immutable Release Package ZIP across WRITE_REPEATS warm runs
  const review = await api(`/projects/${pid}/reviews`, {
    method: "POST",
    body: JSON.stringify({ revision }),
  });
  await api(`/reviews/${encodeURIComponent(review.id)}/decisions`, {
    method: "POST",
    body: JSON.stringify({ decision: "approve", reason: "Benchmark release verification" }),
  });

  let releaseSeq = 0;
  const releaseExport = await statsMs(
    async () => {
      const ver = `1.0.${releaseSeq}`;
      releaseSeq += 1;
      const rel = await api(`/projects/${pid}/releases`, {
        method: "POST",
        body: JSON.stringify({ version: ver, reviewId: review.id }),
      });
      const pkgRes = await fetch(`${API_BASE}/releases/${encodeURIComponent(rel.releaseId)}/package`, {
        headers: {
          "X-Actor-Id": ACTOR_ID,
          "X-Actor-Name": encodeURIComponent(ACTOR_NAME),
          "X-Tenant-Id": "urn:tenant:local",
          "X-Organization-Id": "urn:organization:local",
        },
      });
      assert.equal(pkgRes.status, 200);
      const bytes = new Uint8Array(await pkgRes.arrayBuffer());
      assert.equal(bytes[0], 0x50);
      assert.equal(bytes[1], 0x4b);
      return { releaseId: rel.releaseId, packageBytes: bytes.length };
    },
    WRITE_REPEATS,
  );

  // Measure external pySHACL and same-JVM standalone peer baselines using separated ontology.ttl & shapes.ttl
  const pyshaclBaseline = await measureExternalPyShaclBaseline(pid, revision, releaseExport.value.releaseId);
  const standaloneJvmBaseline = await measureStandaloneJvmBaseline(releaseExport.value.releaseId);

  const directLibraryMedian = validation.extra.directLibraryMs.median;
  const governanceWrapperOverhead = validation.extra.wrapperOverheadMs.median;

  return {
    entities: totalEntities,
    classes: built.classCount,
    individuals: built.individualCount,
    shaclShapes: built.shaclShapeCount,
    existentialRestrictions: built.existentialAxiomCount,
    conjunctiveDefinitions: built.intersectionAxiomCount,
    rdfTriples: statementCount,
    shaclTriples: shapeCount,
    storeStateBeforeTier,
    commit: commitStats,
    preflight: pickSummary(preflight),
    stateAt: pickSummary(stateAt),
    graphAnalytics: pickSummary(analytics),
    validation: {
      min: validation.min,
      mean: validation.mean,
      stddev: validation.stddev,
      median: validation.median,
      q1: validation.q1,
      q3: validation.q3,
      p95: validation.p95,
      max: validation.max,
      pureShaclMedian: validation.extra.pureShaclMs.median,
      pureElkMedian: validation.extra.pureElkMs.median,
      pureEngineMedian: validation.extra.pureEngineMs.median,
      shaclEntailmentMedian: validation.extra.shaclEntailmentMs.median,
      owlConversionMedian: validation.extra.owlConversionMs.median,
      bridgeAndEntailmentMedian: validation.extra.bridgeAndEntailmentMs.median,
      shaclDirectMedian: validation.extra.shaclDirectMs.median,
      owlDirectMedian: validation.extra.owlDirectMs.median,
      directLibraryMedian,
      directLibraryIqr: [validation.extra.directLibraryMs.q1, validation.extra.directLibraryMs.q3],
      governanceWrapperOverhead,
      governanceWrapperOverheadIqr: [validation.extra.wrapperOverheadMs.q1, validation.extra.wrapperOverheadMs.q3],
      usedHeapMiBMedian: validation.extra.usedHeapMiB.median,
      allocatedMiBMedian: validation.extra.allocatedMiB.median,
      phaseSamples: {
        pureElkMs: validation.extra.pureElkMs.samples,
        pureShaclMs: validation.extra.pureShaclMs.samples,
        shaclEntailmentMs: validation.extra.shaclEntailmentMs.samples,
        owlConversionMs: validation.extra.owlConversionMs.samples,
        shaclDirectMs: validation.extra.shaclDirectMs.samples,
        owlDirectMs: validation.extra.owlDirectMs.samples,
        directLibraryMs: validation.extra.directLibraryMs.samples,
        wrapperOverheadMs: validation.extra.wrapperOverheadMs.samples,
        usedHeapMiB: validation.extra.usedHeapMiB.samples,
        allocatedMiB: validation.extra.allocatedMiB.samples,
      },
      pyshaclInMemoryRdfsMedianMs: pyshaclBaseline?.inMemoryRdfsValidateMs.median ?? null,
      pyshaclInMemoryOwlRlMedianMs: pyshaclBaseline?.inMemoryOwlRlValidateMs.median ?? null,
      pyshaclParseAndRdfsMedianMs: pyshaclBaseline?.parseAndRdfsValidateMs.median ?? null,
      pyshaclInProcessParseRdfsMedianMs: pyshaclBaseline?.parseAndRdfsValidateMs.median ?? null,
      pyshaclCliMedianMs: pyshaclBaseline?.parseAndRdfsValidateMs.median ?? null,
      pyshaclBaseline,
      standaloneJvmJenaShaclMedianMs: standaloneJvmBaseline?.inMemoryJenaShaclMs.median ?? null,
      standaloneJvmElkMedianMs: standaloneJvmBaseline?.inMemoryElkMs.median ?? null,
      standaloneJvmCombinedMedianMs: standaloneJvmBaseline?.inMemoryCombinedJvmMs.median ?? null,
      standaloneJvmParseAndCombinedMedianMs: standaloneJvmBaseline?.parseAndCombinedJvmMs.median ?? null,
      standaloneJvmBaseline,
      samples: validation.samples,
    },
    timelineExport: {
      ...pickSummary(timelineExport),
      bytes: timelineExport.value,
      kib: Number((timelineExport.value / 1024).toFixed(1)),
    },
    releaseZip: {
      ...pickSummary(releaseExport),
      bytes: releaseExport.value.packageBytes,
      kib: Number((releaseExport.value.packageBytes / 1024).toFixed(1)),
    },
  };
}

const REAL_WORLD_ONTOLOGIES = [
  {
    name: "W3C PROV-O (Official)",
    baseIri: "http://www.w3.org/ns/prov#",
    format: "TURTLE",
    file: "examples/benchmarks/prov-o.ttl",
  },
  {
    name: "W3C/OGC SOSA (Official)",
    baseIri: "http://www.w3.org/ns/sosa/",
    format: "TURTLE",
    file: "examples/benchmarks/sosa.ttl",
  },
  {
    name: "W3C/OGC SSN (Official)",
    baseIri: "http://www.w3.org/ns/ssn/",
    format: "TURTLE",
    file: "examples/benchmarks/ssn.ttl",
  },
  {
    name: "Manchester Pizza OWL 2 DL (Official)",
    baseIri: "http://www.co-ode.org/ontologies/pizza/pizza.owl#",
    format: "RDFXML",
    file: "examples/benchmarks/pizza.owl",
  },
  {
    name: "OBO Symptom Ontology (Official OWL 2 EL)",
    baseIri: "http://purl.obolibrary.org/obo/",
    format: "RDFXML",
    file: "examples/benchmarks/symp.owl",
  },
  {
    name: "OBO Relation Ontology (Official Medium-Scale)",
    baseIri: "http://purl.obolibrary.org/obo/",
    format: "RDFXML",
    file: "examples/benchmarks/ro.owl",
  },
  {
    name: "W3C PROV-O + SHACL & Disjoint ABox Clash (Diagnostic)",
    baseIri: "http://www.w3.org/ns/prov#",
    format: "TURTLE",
    file: "examples/benchmarks/prov-o.ttl",
    companionDiagnosticTurtle: `
@prefix owl: <http://www.w3.org/2002/07/owl#> .
@prefix prov: <http://www.w3.org/ns/prov#> .
@prefix sh: <http://www.w3.org/ns/shacl#> .
@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
@prefix ex: <http://www.w3.org/ns/prov#diag-> .

ex:ActivityStartedAtShape a sh:NodeShape ;
  sh:targetClass prov:Activity ;
  sh:property [
    sh:path prov:startedAtTime ;
    sh:datatype xsd:dateTime ;
    sh:minCount 1 ;
    sh:message "prov:Activity requires prov:startedAtTime (xsd:dateTime)"@en
  ] .

ex:clashingIndividual a owl:NamedIndividual , prov:Entity , prov:Activity .
`,
  },
];

async function importIntoFreshProject(runTag, spec, content, tagSuffix) {
  const project = await api("/projects", {
    method: "POST",
    body: JSON.stringify({
      name: `Real-World ${spec.name} (${runTag}-${tagSuffix})`,
      baseIri: spec.baseIri,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
    }),
  });
  const pid = encodeURIComponent(project.id);
  const effectiveContent = spec.companionDiagnosticTurtle ? `${content}\n${spec.companionDiagnosticTurtle}` : content;
  const imp = await timed(() =>
    api(`/projects/${pid}/imports?enforceGate=false`, {
      method: "POST",
      body: JSON.stringify({
        format: spec.format,
        content: effectiveContent,
        baseRevision: project.revision,
        conflictPolicy: "MERGE",
      }),
    }),
  );
  return { pid, imp };
}

async function benchmarkRealWorld(runTag, spec) {
  const storeStateBeforeTier = await readStoreState();
  const buf = await readFile(resolve(spec.file));
  const sha256 = createHash("sha256").update(buf).digest("hex");
  const content = buf.toString("utf8");

  if (WARMUP_RUNS > 0) {
    await importIntoFreshProject(runTag, spec, content, "warmup");
  }
  const importSamples = [];
  let active = null;
  for (let r = 0; r < WRITE_REPEATS; r += 1) {
    const imported = await importIntoFreshProject(runTag, spec, content, `r${r}`);
    importSamples.push(imported.imp.ms);
    active = imported;
  }
  const importStats = summarize(importSamples);
  const { pid, imp } = active;

  const val = await statsMs(
    () =>
      api(`/projects/${pid}/validation-runs`, {
        method: "POST",
        body: JSON.stringify({}),
      }),
    REPEATS,
    {
      pureElkMs: (v) => v.elkReasonerDurationMs ?? 0,
      pureShaclMs: (v) => v.shaclValidatorDurationMs ?? 0,
      pureEngineMs: (v) => (v.elkReasonerDurationMs ?? 0) + (v.shaclValidatorDurationMs ?? 0),
      bridgeAndEntailmentMs: (v) => (v.owlConversionDurationMs ?? 0) + (v.shaclEntailmentDurationMs ?? 0),
      shaclDirectMs: (v) => v.shaclDurationMs,
      owlDirectMs: (v) => v.owlDurationMs,
      directLibraryMs: (v) => (v.shaclDurationMs ?? 0) + (v.owlDurationMs ?? 0),
    },
  );
  const ga = await statsMs(() => api(`/projects/${pid}/graph-analytics`), REPEATS, {}, READ_WARMUP_RUNS);
  const unsatCount = val.value.owlDiagnostics.filter((d) => d.startsWith("Unsatisfiable class:")).length;
  if (spec.companionDiagnosticTurtle) {
    assert.equal(val.value.owlConsistent, false, "PROV-O diagnostic clash must report owlConsistent=false");
    assert.equal(val.value.owlReasoningStatus, "INCONSISTENT", "PROV-O diagnostic clash must report INCONSISTENT");
    assert.equal(val.value.shaclConforms, false, "PROV-O diagnostic shape must detect missing prov:startedAtTime");
    assert.equal(val.value.status, "failed", "PROV-O diagnostic clash must FAIL validation gate");
  } else if (spec.file.endsWith("pizza.owl")) {
    assert.equal(val.value.owlReasoningStatus, "INCOHERENT", "pizza.owl must be detected as INCOHERENT");
    assert.ok(unsatCount >= 1, `pizza.owl must report >= 1 unsatisfiable class, got ${unsatCount}`);
  } else if (spec.file.endsWith("prov-o.ttl")) {
    assert.ok(ga.value.nodeCount >= 25, `prov-o.ttl must report >= 25 classes, got ${ga.value.nodeCount}`);
  } else if (spec.file.endsWith("symp.owl")) {
    assert.equal(val.value.owlReasoningStatus, "COHERENT_COMPLETE", `symp.owl must achieve COHERENT_COMPLETE, got ${val.value.owlReasoningStatus}`);
    assert.equal(val.value.owlProfileViolationTotalCount, 0, `symp.owl must report 0 OWL 2 EL profile violations`);
    assert.equal(val.value.status, "passed", `symp.owl must PASS validation gate`);
  } else if (spec.file.endsWith("ro.owl")) {
    assert.ok(imp.value.parsedStatementCount >= 10_000, `ro.owl must parse >= 10,000 triples, got ${imp.value.parsedStatementCount}`);
    assert.equal(val.value.owlConsistent, true, "ro.owl must be OWL consistent (AnnotationProperty range carries no Direct Semantics contradiction)");
    assert.equal(val.value.owlCoherent, true, "ro.owl must be coherent");
    assert.equal(val.value.owlReasoningStatus, "COHERENT_INCOMPLETE", `ro.owl must achieve COHERENT_INCOMPLETE, got ${val.value.owlReasoningStatus}`);
    assert.equal(val.value.status, "passed", "ro.owl must PASS validation gate");
  }
  return {
    ontology: spec.name,
    file: spec.file,
    sha256,
    triples: imp.value.parsedStatementCount,
    workspaceGraphTriples: imp.value.ontologyStatementCount,
    shapeTriples: imp.value.shapeStatementCount ?? 0,
    classes: ga.value.nodeCount,
    edges: ga.value.edgeCount,
    storeStateBeforeTier,
    import: importStats,
    validation: {
      min: val.min,
      mean: val.mean,
      stddev: val.stddev,
      median: val.median,
      q1: val.q1,
      q3: val.q3,
      p95: val.p95,
      max: val.max,
      pureElkMedian: val.extra.pureElkMs.median,
      pureShaclMedian: val.extra.pureShaclMs.median,
      pureEngineMedian: val.extra.pureEngineMs.median,
      bridgeAndEntailmentMedian: val.extra.bridgeAndEntailmentMs.median,
      shaclDirectMedian: val.extra.shaclDirectMs.median,
      owlDirectMedian: val.extra.owlDirectMs.median,
      directLibraryMedian: val.extra.directLibraryMs.median,
      phaseSamples: {
        pureElkMs: val.extra.pureElkMs.samples,
        pureShaclMs: val.extra.pureShaclMs.samples,
        pureEngineMs: val.extra.pureEngineMs.samples,
        bridgeAndEntailmentMs: val.extra.bridgeAndEntailmentMs.samples,
        shaclDirectMs: val.extra.shaclDirectMs.samples,
        owlDirectMs: val.extra.owlDirectMs.samples,
        directLibraryMs: val.extra.directLibraryMs.samples,
      },
      samples: val.samples,
    },
    analytics: pickSummary(ga),
    owlConsistent: val.value.owlConsistent,
    owlCoherent: val.value.owlCoherent,
    owlReasoningStatus: val.value.owlReasoningStatus,
    owlProfileViolationTotalCount: val.value.owlProfileViolationTotalCount,
    owlProfileViolationSampleCount: val.value.owlProfileViolations.length,
    unsatisfiableCount: unsatCount,
    status: val.value.status,
  };
}

async function main() {
  const health = await api("/health");
  assert.equal(health.status, "ok", "OntoGate API must report healthy status");
  const ready = await api("/health/ready");
  assert.equal(ready.status, "READY", "OntoGate API must report READY before cold probe");

  const runTag = randomUUID().slice(0, 6);
  // Cold-first validation probe before global JVM / ELK / Jena SHACL warm-up
  // Commit seed with enforceGate=false so POST /validation-runs exercises ELK + Jena SHACL truly cold.
  const coldSeed = await createAndCommitScaleProject(`${runTag}cold`, 50, 0, false);
  const coldVal = await timed(() =>
    api(`/projects/${coldSeed.pid}/validation-runs`, {
      method: "POST",
      body: JSON.stringify({ revision: coldSeed.commit.value.revision }),
    }),
  );
  await benchmarkScale(`${runTag}w`, 20);

  const scalingResults = [];
  for (const n of SCALES) {
    if (ISOLATE_TIERS) {
      await resetStoreForIsolatedTier();
    }
    scalingResults.push(await benchmarkScale(runTag, n));
  }
  const realWorldResults = [];
  for (const spec of REAL_WORLD_ONTOLOGIES) {
    if (ISOLATE_TIERS) {
      await resetStoreForIsolatedTier();
    }
    realWorldResults.push(await benchmarkRealWorld(runTag, spec));
  }

  const cpus = os.cpus();
  const runtimeVersions = await detectRuntimeVersions();
  const totalProjectsCreated =
    1 +
    ((WARMUP_RUNS > 0 ? 1 : 0) + WRITE_REPEATS) +
    SCALES.length * ((WARMUP_RUNS > 0 ? 1 : 0) + WRITE_REPEATS) +
    REAL_WORLD_ONTOLOGIES.length * ((WARMUP_RUNS > 0 ? 1 : 0) + WRITE_REPEATS);
  const environment = {
    recordedAt: new Date().toISOString(),
    platform: `${os.platform()} ${os.release()} (${os.arch()})`,
    cpuModel: cpus[0]?.model || "unknown",
    cpuCount: cpus.length,
    totalMemoryGb: Number((os.totalmem() / (1024 ** 3)).toFixed(1)),
    nodeVersion: process.version,
    ...runtimeVersions,
    apiContainer: API_CONTAINER,
    pgContainer: PG_CONTAINER,
    readRepeatsPerMetric: REPEATS,
    writeRepeatsPerMetric: WRITE_REPEATS,
    warmupDiscardedPerMetric: WARMUP_RUNS,
    readWarmupDiscardedPerMetric: READ_WARMUP_RUNS,
    jvmUptimeSecondsBeforeColdProbe: ready?.components?.jvm?.metrics?.uptimeSeconds ?? null,
    elkAvailableProcessors: ready?.components?.jvm?.metrics?.availableProcessors ?? null,
    coldFirstValidationN50Ms: coldVal.ms,
    coldSeedEnforceGate: false,
    interTierStoreIsolation: ISOLATE_TIERS
      ? "isolated_compose_volumes_reset_per_tier"
      : "cumulative_shared_store_tracked_per_tier",
    allocationMetricScope:
      "Request-thread ThreadMXBean.getThreadAllocatedBytes delta (excludes parallel ELK worker threads); live heap via MemoryMXBean.getHeapMemoryUsage().getUsed()",
    concurrencyComparisonNote:
      "OntoGate executes multi-threaded JVM reasoning (ELK 0.6.0 worker pool + Apache Jena SHACL); external Python baseline executes single-threaded CPython (rdflib/owlrl/pyshacl), and standalone in-JVM peer baseline executes zero-Spring/zero-HTTP/zero-PG17/zero-TDB2 Jena SHACL + ELK 0.6.0 on the exact separated Release ZIP graphs.",
    cumulativeBenchmarkProjectsCreated: totalProjectsCreated,
  };

  const artifact = { status: "PASS", apiBase: API_BASE, runTag, environment, scalingResults, realWorldResults };
  await mkdir(dirname(OUTPUT_PATH), { recursive: true });
  await writeFile(OUTPUT_PATH, `${JSON.stringify(artifact, null, 2)}\n`, "utf8");

  console.log(JSON.stringify(artifact, null, 2));

  console.log(`\nTable 2A — Expressive EL++ Scaling Benchmark & Honest Engine vs. Bridge Decomposition (Read n = ${REPEATS}, Write R = ${WRITE_REPEATS} warm runs, ${READ_WARMUP_RUNS} read / ${WARMUP_RUNS} write warm-up discarded; external pySHACL and standalone in-JVM Jena SHACL + ELK 0.6.0 peer baseline both use separated ontology.ttl & shapes.ttl with symmetric n = ${REPEATS} across all N tiers; allocatedMiB measures request-thread ThreadMXBean allocation excluding parallel ELK worker threads; component medians reported independently):`);
  console.log("| Entities ($N$) | RDF / SHACL Triples | Commit Median [IQR] (ms) | All-Layer Preflight Median [IQR] (ms) | `state-at` Median [IQR] (ms) | Analytics Median [IQR] (ms) | Full Gate Median [IQR] (ms) | Pure ELK+SHACL / Bridge+Entailment / Wrapper (ms) | Alloc / Live Heap (MiB) · Standalone JVM (SHACL+ELK / Parse+All ms) · `pySHACL` (In-Mem RDFS / OWL-RL / Parse+RDFS ms) | `timeline.ttl` / Release ZIP Median (ms · KiB) |");
  console.log("|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|");
  for (const r of scalingResults) {
    const jvmStr = r.validation.standaloneJvmBaseline
      ? `${r.validation.standaloneJvmCombinedMedianMs} (${r.validation.standaloneJvmJenaShaclMedianMs}+${r.validation.standaloneJvmElkMedianMs}) / ${r.validation.standaloneJvmParseAndCombinedMedianMs}`
      : "n/a";
    const pyStr = r.validation.pyshaclBaseline
      ? `${r.validation.pyshaclInMemoryRdfsMedianMs} / ${r.validation.pyshaclInMemoryOwlRlMedianMs} (n=${r.validation.pyshaclBaseline.owlRlRepeats}) / ${r.validation.pyshaclParseAndRdfsMedianMs}`
      : "n/a";
    console.log(
      `| ${r.entities} (${r.classes}C / ${r.individuals}I) | ${r.rdfTriples} / ${r.shaclTriples} | ${fmtMedIqr(r.commit)} | ${fmtMedIqr(r.preflight)} | ${fmtMedIqr(r.stateAt)} | ${fmtMedIqr(r.graphAnalytics)} | ${fmtMedIqr(r.validation)} | ${r.validation.pureEngineMedian} (${r.validation.pureElkMedian}+${r.validation.pureShaclMedian}) / ${r.validation.bridgeAndEntailmentMedian} / +${r.validation.governanceWrapperOverhead} | ${r.validation.allocatedMiBMedian} (${r.validation.usedHeapMiBMedian}) MiB · JVM: ${jvmStr} · pySHACL: ${pyStr} | ${r.timelineExport.median} (${r.timelineExport.kib}) / ${r.releaseZip.median} (${r.releaseZip.kib}) |`,
    );
  }

  console.log(`\nTable 2B — Official Real-World W3C, OBO Foundry & OWL 2 DL Diagnostic Benchmark (Import R = ${WRITE_REPEATS}, Validation & Analytics n = ${REPEATS} warm runs; ${WARMUP_RUNS} warm-up discarded on import/validation, ${READ_WARMUP_RUNS} warm-ups discarded on analytics reads):`);
  console.log("| Ontology | Triples | Classes / Edges | Import Median [IQR] (ms) | Validation Median [IQR] (ms) | Pure ELK+SHACL / Bridge (ms) | Analytics Median [IQR] (ms) | OWL Reasoning Status | Unsatisfiable / Uncapped Profile Violations | Gate Status |");
  console.log("|---|---:|---:|---:|---:|---:|---:|:---:|---:|:---:|");
  for (const r of realWorldResults) {
    const tripleCell = r.shapeTriples > 0 ? `${r.triples} (${r.shapeTriples} sh)` : `${r.triples}`;
    console.log(
      `| ${r.ontology} | ${tripleCell} | ${r.classes} / ${r.edges} | ${fmtMedIqr(r.import)} | ${fmtMedIqr(r.validation)} | ${r.validation.pureEngineMedian} (${r.validation.pureElkMedian}+${r.validation.pureShaclMedian}) / ${r.validation.bridgeAndEntailmentMedian} | ${fmtMedIqr(r.analytics)} | \`${r.owlReasoningStatus}\` | ${r.unsatisfiableCount} / ${r.owlProfileViolationTotalCount} | ${r.status.toUpperCase()} |`,
    );
  }
  console.log(`\nSaved raw benchmark artifact + environment fingerprint to: ${OUTPUT_PATH}`);
}

main().catch((err) => {
  console.error("BENCHMARK_FAIL:", err.message || err);
  process.exit(1);
});
