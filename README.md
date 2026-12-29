# OntoGate

**An Open-Source Workbench for Governed Ontology Engineering, Bi-Temporal Fact Tracking, and Read-Only MCP Runtime**

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](./LICENSE)
[![OntoGate CI](https://github.com/Lucifer-Excelsior/ontogate-workbench/actions/workflows/ci.yml/badge.svg)](https://github.com/Lucifer-Excelsior/ontogate-workbench/actions/workflows/ci.yml)
[![DOI](https://zenodo.org/badge/DOI/10.5281/zenodo.25748896.svg)](https://doi.org/10.5281/zenodo.25748896)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](./services/ontogate-api/pom.xml)
[![Node.js 22](https://img.shields.io/badge/Node.js-22%2B-339933.svg)](./package.json)
[![W3C Standards](https://img.shields.io/badge/W3C-RDF%201.1%20%7C%20OWL%202%20EL%20%7C%20SHACL%20%7C%20SPARQL%201.1%20%7C%20PROV--O%20%7C%20OWL--Time-0ea5e9.svg)](#architecture)
[![MCP Ready](https://img.shields.io/badge/MCP-Read--Only%20Runtime-6366f1.svg)](#mcp-agent-integration)

---

## Overview

**OntoGate** is a local-first, standards-compliant ontology engineering workbench designed for **reproducible, auditable knowledge engineering in the era of Large Language Models (LLMs) and AI agents**. Built on **Apache Jena 6.1 (ARQ, SHACL, TDB2)**, **OWL API 5.5**, and the **ELK 0.6.0 OWL 2 EL reasoner**, OntoGate brings software-engineering discipline—preflight conflict gates, non-writing AI proposals, bi-temporal fact versioning, deterministic structural analytics, immutable W3C release bundles, and read-only Model Context Protocol (MCP) tools—into a unified 6-stage open-source platform.

### Key Capabilities

- **Non-Writing AI Proposals & Evidence-Bound Extraction**: Neither LLMs nor document parsers can directly mutate the RDF/OWL graph. All candidate operations carry model/document provenance (`PROV-O`), undergo candidate deduplication and item-level human review, and commit atomically via versioned Semantic ChangeSets.
- **Layered Preflight Conflict, Four-State ELK Coherency & Monotonic Fixpoint SHACL Gates**: Before committing or releasing, ChangeSets, RDF imports, and materialization runs are verified **by default** (`enforceGate=true`) against RDF 1.1 syntax, XSD lexical/range datatype consistency (exempting `owl:AnnotationProperty` ranges per W3C OWL 2 Direct Semantics §2 and traversing `rdfs:subPropertyOf` closures), **ELK 0.6.0 OWL 2 EL** global consistency and TBox class coherency—reporting an explicit four-state `owlReasoningStatus` (`COHERENT_COMPLETE`, `COHERENT_INCOMPLETE`, `INCOHERENT`, `INCONSISTENT`) governed by ELK's native `IncompletenessMonitor` combined with a strict mathematical ELK 0.6.0 completeness allowlist plus uncapped `owlProfileViolationTotalCount`—**Jena SHACL Core** shapes over a monotonic fixpoint OWL 2 EL / OWL-RL / RDFS entailment closure (guaranteeing cross-engine parity with Python `OWL-RL` + `pySHACL`), and **W3C RDF 1.1 value-space (`Node.sameValueAs`)** window-aware value/type/bi-temporal overlap and OWL property-characteristic checks (`Functional`, `InverseFunctional`, `Irreflexive`, `Asymmetric`).
- **FAIR Portable Bi-Temporal ABox Timeline (`timeline.ttl` & `https://w3id.org/ontogate-workbench/ns/bitemporal#`)**: Tracks both domain validity (`valid_from` / `valid_until`) and system transaction time (`recorded_at` / `recorded_until`) on ABox assertions—supporting recurring multi-window cycles (`A(Q1) -> B(Q2) -> A(Q3)`), window-scoped retractions, entity IRI rename/merge preservation, `ontogate:supersededBy` lineage, $O(N)$ batched JDBC commits, point-in-time `state-at` historical reconstruction, and standards-compliant **W3C Turtle 1.1 export** ([`vocab/ontogate-bitemporal.ttl`](./vocab/ontogate-bitemporal.ttl)) using **RDF 1.1 Reification + W3C PROV-O + W3C OWL-Time**, verified via parameterized Python `RDFLib` SPARQL 1.1 semantic round-trip.
- **Deterministic 2-Hop TBox Graph Analytics**: Zero-randomness structural inspection of TBox topology, computing degree centrality, weakly connected communities, and degree-prioritized 2-hop Smoothed Adamic-Adar link suggestions (`truncated`-aware).
- **Configurable Research & Enterprise Governance Tiers**: Supports both `PRACTICE` mode (single-researcher self-approval with full audit trails) and `STANDARD` mode (strict two-person separation of duties with workspace role management).
- **Portable W3C Ontology Packages**: Exports immutable ZIP bundles containing `ontology.ttl` (TBox/ABox unioned with active materialized triples), `shapes.ttl`, PROV-O `provenance.ttl`, bi-temporal `timeline.ttl`, and a SHA-256 `manifest.json` embedding cryptographic `qualityEvidence` gate attestation (`findingsSha256`, policy version, and blocker/warning/waived counts; schema `https://w3id.org/ontogate-workbench/spec/ontology-package/0.1/schema.json`; static reference packages under `examples/*` also include optional `examples.jsonld` graphs), independently verified in CI with Python (`RDFLib`, `OWL-RL`, `pySHACL`).
- **Read-Only MCP Runtime (`@ontogate-workbench/mcp-server`)**: Exposes published, immutable, role- and quota-governed read-only query tools to Claude Desktop, Cursor, or any MCP (Revision 2025-11-25) client over Stdio or Streamable HTTP.

---

## Code Metadata (*SoftwareX* C1–C9)

| Nr. | Code Metadata Description | OntoGate Specification |
| :---: | :--- | :--- |
| **C1** | Current code version | `v1.0.2` |
| **C2** | Permanent link to code/repository used for this code version | [`https://doi.org/10.5281/zenodo.25748896`](https://doi.org/10.5281/zenodo.25748896) *(Zenodo archival snapshot of tag [`v1.0.2`](https://github.com/Lucifer-Excelsior/ontogate-workbench/tree/v1.0.2); concept DOI [`10.5281/zenodo.25711315`](https://doi.org/10.5281/zenodo.25711315))* |
| **C3** | Permanent link to Reproducible Capsule | `None` *(reproducible locally via zero-API-key Docker Compose; FAIR `w3id.org` PURL namespace pending [`perma-id/w3id.org#7687`](https://github.com/perma-id/w3id.org/pull/7687))* |
| **C4** | Legal Code License | Apache License 2.0 (`Apache-2.0`) |
| **C5** | Code versioning system used | `git` |
| **C6** | Software code languages, tools, and services used | Java 21 (Spring Boot 3.5.16, Apache Jena 6.1.0 ARQ/SHACL/TDB2, OWL API 5.5.1, ELK 0.6.0, Flyway), TypeScript / React 19 (Next/Vinext), Node.js 22 (`@modelcontextprotocol/sdk`), Python 3.12+ (`rdflib`, `owlrl`, `pyshacl`), PostgreSQL 17.10, Docker Compose |
| **C7** | Compilation requirements, operating environments & dependencies | Linux, macOS, or Windows (WSL2); Docker 24+ & Docker Compose v2 (or JDK 21 + Maven 3.9 + Node.js >= 22.13 + PostgreSQL 17 + Python 3.12+) |
| **C8** | If available, link to developer documentation/manual | [`README.md`](https://github.com/Lucifer-Excelsior/ontogate-workbench/blob/v1.0.2/README.md), [`docs/ARCHITECTURE.md`](https://github.com/Lucifer-Excelsior/ontogate-workbench/blob/v1.0.2/docs/ARCHITECTURE.md), [`contracts/platform-api.openapi.yaml`](https://github.com/Lucifer-Excelsior/ontogate-workbench/blob/v1.0.2/contracts/platform-api.openapi.yaml), [`SECURITY.md`](https://github.com/Lucifer-Excelsior/ontogate-workbench/blob/v1.0.2/SECURITY.md) |
| **C9** | Support email for questions | `yinzheng@caict.ac.cn` (Zheng Yin, CAICT) & GitHub Issues (`https://github.com/Lucifer-Excelsior/ontogate-workbench/issues`) |

---

## Architecture

```mermaid
flowchart LR
    subgraph UI["Stage 01-06 Workbench (@ontogate-workbench/studio-web)"]
        W1["01 Workspace, Roles & RDF Import"]
        W2["02 Ontology Studio · Analytics · Bi-Temporal Timeline"]
        W3["03 Document Evidence & PROV-O"]
        W4["04 Sources · Mappings · TDB2 Materialization"]
        W5["05 Quality Gate & Immutable Releases"]
        W6["06 SPARQL & MCP Runtime"]
    end

    subgraph API["Governed Core Engine (ontogate-api · Java 21 / Spring Boot)"]
        GATE["Layered Preflight & Validation Gate<br/>(Jena RDF · ELK OWL 2 EL · Fixpoint SHACL · Temporal Gate)"]
        CS["Atomic ChangeSet &<br/>Bi-Temporal Timeline Engine"]
        GA["Deterministic TBox<br/>Graph Analytics"]
        DOC["Multi-Format Document Parser<br/>& PROV-O Provenance"]
        MAT["Read-Only Schema Discovery<br/>& Dual-Store Materializer"]
        REL["Review Queue &<br/>SHA-256 Package Exporter"]
    end

    subgraph STORE["Storage & Verification"]
        PG[("PostgreSQL 17<br/>(V1 Baseline Schema, Audit, Temporal Index)")]
        TDB[("Apache Jena TDB2<br/>(Prefix-Isolated RDF/OWL/SHACL Graphs)")]
    end

    subgraph AGENTS["External AI Agents"]
        MCP["@ontogate-workbench/mcp-server<br/>(Stdio / Streamable HTTP · Read-Only)"]
    end

    UI -->|"/api/platform/*"| API
    GATE --> CS
    DOC --> GATE
    MAT --> PG
    MAT --> TDB
    CS --> PG
    CS --> TDB
    GA --> TDB
    REL --> PG
    REL --> TDB
    MCP -->|"Immutable Published Revisions"| API
```

### Repository Structure

```text
ontogate/
├── services/ontogate-api/   # Java 21 + Spring Boot + Apache Jena + OWL API + ELK + V1 Flyway baseline
├── services/mcp-server/     # Node.js Model Context Protocol (Stdio & Streamable HTTP) server
├── studio-web/              # React 19 + Next/Vinext 6-stage interactive workbench UI
├── contracts/               # Converged OpenAPI 3.1 contract (178 paths) + FAIR w3id.org JSON Schemas
├── vocab/                   # Formal OWL/RDFS vocabularies (`vocab/ontogate-bitemporal.ttl` & `vocab/ontogate-provenance.ttl`)
├── examples/                # Cross-domain Ontology Packages, SHACL shapes, and 6 SHA-256 benchmark ontologies
├── results/                 # Persisted raw benchmark JSON artifacts & environment fingerprints
├── scripts/                 # Validators, reproducibility runner, multi-run benchmark, adversarial eval, Python verifiers
├── tests/                   # Contract, schema, and package integrity test suites
├── CITATION.cff             # Machine-readable academic citation metadata
└── docker-compose.yml       # Single-command PostgreSQL 17 + API + Workbench stack
```

---

## Comparison with Existing Ontology Engineering Tools

| Capability | Protégé Desktop | WebProtégé | VocBench 3 | ROBOT / ODK (CLI) | LinkML Stack | RDF4J `ShaclSail` / Jena `RDFPatch` | TerminusDB | TopBraid EDG | **OntoGate (Apache-2.0)** |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| OWL 2 Reasoning + SHACL Validation | Bundled HermiT + ELK/SHACL4P plugins | Basic hierarchy (no native SHACL) | Built-in SHACL + RDF4J/GraphDB OWL-RL/QL Sail | Built-in ELK/HermiT + SPARQL `verify`/`report` (+ ODK `pySHACL`) | Schema → OWL/SHACL + `linkml-validate` | Transactional `ShaclSail` + RDFS/OWL-Horst (no ELK TBox coherency) | JSON-LD schema + WOQL rules (no OWL 2 EL/SHACL Core) | Built-in | **Built-in (4-State ELK Coherency + Fixpoint Jena SHACL)** |
| Default-On Pre-Commit & Release Gate | Post-hoc | Post-hoc | Staging validation moderation + `ShaclSail` | CI Makefile / ODK pipeline | CLI / CI validator | Transactional Sail commit gate / `RDFPatch` log | Transactional schema commit gate | Workflow checks | **Default-On Atomic Gate (`enforceGate=true` + Post-Materialization Release Gate)** |
| Bi-Temporal ABox Timeline (`valid` + `recorded` + W3C RDF) | No | Change history | Transaction-time history (RDF4J History) | No | No | Transaction-time patch log (recorded only) | Branch/commit history (recorded only) | Audit history | **Native Dual-Interval Bi-Temporal Engine + Portable `timeline.ttl`** |
| Non-Writing AI Proposals with PROV-O Provenance | Plugin/External | External | External | External | `OntoGPT` grounded extraction (CLI) | No | External | Assisted | **Enforced by Architecture (Item-Level Human Review + Model Connections)** |
| Deterministic TBox Graph Analytics (Zero Randomness) | Visualization plugins | No | Visualization | No | No | SPARQL graph queries | WOQL graph queries | Built-in | **Built-in (Disjoint-Safe 2-Hop Smoothed Adamic-Adar / Centrality)** |
| Immutable SHA-256 W3C Ontology Package ZIP | Manual export | Export only | Export only | OBO release artifacts | Generated artifacts | Snapshot / patch export | Git-like commit packs | Yes | **Yes (`ontology`/`shapes`/`provenance`/`timeline`/`manifest`, `pySHACL` CI verified)** |
| Governed Read-Only MCP Server for AI Agents | No | No | No | No | External (`OAK` / agent tools) | No | External | Commercial APIs | **Native (`@ontogate-workbench/mcp-server`, SQL/Alias Masking + Quotas)** |
| Full OWL 2 DL Reasoning / Distributed Cluster Scale | Full OWL 2 DL (HermiT/Pellet; desktop) | No | External Sail / GraphDB cluster | Full OWL 2 DL (HermiT/ELK batch CLI) | Via ROBOT/OWL tools | Clusterable triplestore (no OWL 2 DL) | Clustered commit store (no OWL 2 DL) | Enterprise server | **OWL 2 EL complete + 4-state diagnostic; single-node (≤50k triples)** |
| Open-Source License & Local-First Zero-Key Setup | BSD-2-Clause | BSD-2-Clause | BSD-3-Clause | BSD-3-Clause | Apache-2.0 | EDL-1.0 (BSD-3-Clause) / Apache-2.0 | Apache-2.0 | Proprietary | **Apache-2.0 · Zero API Keys** |

*(Positioning against Semantic Web infrastructure baselines: Command-line pipelines such as **ROBOT / ODK** excel at batch OBO release automation, full OWL 2 DL HermiT reasoning, and SPARQL/`pySHACL` quality reports; **VocBench 3** provides mature collaborative SKOS/OWL editorial workflows with staging moderation backed by RDF4J `ShaclSail` or GraphDB OWL-RL/QL; **LinkML + OntoGPT/OAK** offers schema-first modeling and CLI extraction; **TerminusDB** provides Git-like branch/commit document-graph versioning and WOQL schema gates; and storage engines such as **Eclipse RDF4J `ShaclSail` / Ontotext GraphDB** and **Apache Jena Fuseki + Delta (`RDFPatch`)** enforce transactional store-level SHACL constraints or patch logs at cluster scale. OntoGate complements these ecosystems by unifying **interactive 6-stage authoring, pre-commit 4-state ELK TBox coherency + OWL-RL/EL fixpoint SHACL parity, dual-interval (`valid` × `recorded`) portable W3C bi-temporal ABox timelines, non-writing AI/document proposal review, and role/masking/quota-governed read-only MCP agent consumption** in a single local-first workbench.)*

---

## Workbench Preview

| Stage 02 — Governed OWL/SHACL Authoring & Live TBox Topology | Stage 05 — Four-State ELK 0.6.0 & Fixpoint SHACL Quality Gate |
| :---: | :---: |
| ![OntoGate Stage 02 Ontology Studio](./docs/images/studio-ontology.png) | ![OntoGate Stage 05 Verification & CQ Quality Gate](./docs/images/studio-quality-gate.png) |

---

## Six-Stage Golden-Path Workbench

| Stage | Route(s) | Core Workflow |
| :---: | :--- | :--- |
| **01** | `/` | Create a unified `Solution + Project` workspace (`PRACTICE` or `STANDARD` tier), manage collaborator roles (`OWNER`, `MODELER`, `REVIEWER`, `PUBLISHER`, `OPERATOR`, `VIEWER`), or import `.ttl` / `.owl` / `.rdf` / `.jsonld` / `.nt` files with preflight checks. |
| **02** | `/ontology` | Author OWL classes, object/datatype properties (with domain & XSD range), ABox object/literal assertions, and SHACL Property Shapes; inspect/edit/deprecate entities; compute TBox graph analytics; run bi-temporal `state-at` time travel; export RDF or diff revisions; review & apply non-writing AI proposals. |
| **03** | `/documents` | Upload PDF, DOCX, HTML, Markdown, or text documents; parse traceable evidence blocks; extract and deduplicate ontology candidates; copy or download W3C PROV-O Turtle provenance; preflight and apply atomically. |
| **04** | `/data-sources`, `/mappings`, `/materializations` | Register governed `READ_ONLY` or offline `MOCK` data sources; run OpenAPI/database/JSON schema discovery; author `SCALAR`/`RELATIONSHIP` semantic mappings; run Jena TDB2 materialization plans with expandable SHACL quarantine diagnostics; execute read-only SPARQL 1.1 queries. |
| **05** | `/quality`, `/releases` | Run layered RDF + ELK OWL 2 EL + SHACL verification; author Competency Questions and regression tests; submit & approve reviews (with two-person SoD enforcement in `STANDARD`); publish and download SHA-256 W3C Ontology Package ZIPs. |
| **06** | `/runtime`, `/model-connections` | Execute zero-DB workspace SPARQL 1.1 queries over Jena TDB2; author parameterized read-only SQL query templates over `DATABASE` sources with column masking rules; review, publish, and invoke tools; copy `@ontogate-workbench/mcp-server` configuration; wire external or zero-key deterministic LLM connections into Stage 02/03 proposals and extraction. |
| **Auth** | `/login` | Sign in to `SESSION` / `OIDC` / `DEMO` deployments, inspect active organization identity, sessions, invitations, and audit logs, and navigate via skip-to-main-content (`11` routes total). |

---

## Quick Start (Zero External API Keys Required)

### Prerequisites
- **Docker & Docker Compose** (recommended for full stack)
- **Node.js `>= 22.13.0`** (for local validation, reproducibility, benchmark, and MCP scripts)
- **`unzip`** (used by `npm run evaluate:gate` T5 to inspect Release ZIP packages)
- **Google Chrome / Chromium** (optional; required only for `npm run test:e2e`)
- **Python 3.12+ with `scripts/portability-requirements.txt`** (optional locally; required for `scripts/verify-portability.py` and full T5 RDFLib round-trip, or run via Docker `python:3.12-slim`)

### 1. Install Sub-Package Dependencies & Start the Full Stack
```bash
npm run bootstrap
docker compose up -d --build
```
- **Workbench UI**: `http://localhost:3100`
- **REST API**: `http://127.0.0.1:8080/api/v1`
- **Health Check**: `http://127.0.0.1:8080/api/v1/health`

### 2. Reproduce End-to-End Paper Examples
```bash
npm run reproduce:examples
```
Executes a live end-to-end scenario against PostgreSQL 17 + `ontogate-api` without any LLM API key: creates a `PRACTICE` project, commits a TBox and bi-temporal ABox assertion, triggers and verifies a `TEMPORAL` preflight overlap conflict, executes `state-at` historical time travel, computes deterministic TBox graph analytics, passes the ELK + SHACL quality gate, approves the revision, and publishes an immutable Ontology Package.

### 3. Run the Expressive $\mathcal{EL}^{++}$ Scalability, Baseline Decomposition & Open Corpus Benchmark
```bash
# Optional: set ONTOGATE_BENCHMARK_ISOLATE_TIERS=1 to reset Docker Compose volumes between scaling tiers & real-world corpora
npm run benchmark:paper
```
Measures live wall-clock latency (**Median, Interquartile Range `[Q1–Q3]`, `P95`, `min`, `mean`, and `stddev` in JSON**) with **3 explicit discarded warm-up runs for low-latency reads (`state-at`, `graph-analytics`) and 1 discarded warm-up per validation/preflight/write metric** across $n = 10$ warm read/validation runs and $R = 5$ warm isolated write/release/import runs, plus a genuinely cold-JVM $N=50$ first-validation probe (`coldSeed` committed with `enforceGate=false`) across expressive $\mathcal{EL}^{++}$ scaling tiers ($N \in \{50, 200, 500, 1000, 2500, 5000\}$ entities combining `SubClassOf`, pairwise `DisjointClasses`, existential `owl:someValuesFrom` restrictions, uncapped conjunctive `owl:intersectionOf` definitions, `SubObjectPropertyOf`, `owl:TransitiveProperty`, ABox `ObjectPropertyAssertion` + bi-temporal `DataPropertyAssertion` graphs, and uncapped proportional SHACL Core shapes up to `1,218` SHACL triples), decomposing total validation latency into **pure `ELK + Jena SHACL` engine time vs. Jena→OWL-API conversion + monotonic fixpoint entailment closure vs. HTTP/Tx wrapper overhead**, alongside **monotonic per-call request-thread allocation (`ThreadMXBean.getThreadAllocatedBytes`, excluding parallel ELK worker threads) and process-wide live JVM heap (`MemoryMXBean`)**, a **same-JVM standalone peer baseline (`StandaloneJvmKrBaselineCli`: zero-Spring / zero-HTTP / zero-PG17 / zero-TDB2 Apache Jena materialized RDFS + `ShaclValidator` + OWL-API `ELK 0.6.0` on separated `ontology.ttl` and `shapes.ttl`)**, an external **Python `RDFLib + pySHACL` baseline validating the exact same separated `ontology.ttl` (`data_graph`) and `shapes.ttl` (`shacl_graph`)** extracted from the minted Release ZIP (separating pure in-memory `RDFS` validation at $n = 10$, symmetric in-memory `OWL-RL` validation at $n = 10$ across all $N$ tiers, and `Parse + RDFS` latency), and six unmodified, offline-bundled W3C, OBO Foundry (`symp.owl`, 8,763 triples, `COHERENT_COMPLETE`; `ro.owl`, 11,705 triples, `COHERENT_INCOMPLETE`), and OWL 2 DL benchmark ontologies (`examples/benchmarks/`, SHA-256 pinned) plus a 7th companion SHACL + disjoint-ABox `INCONSISTENT` diagnostic fixture. Raw per-run samples, `storeStateBeforeTier`, and dynamically detected container/Python runtime versions are persisted to [`results/benchmark-latest.json`](./results/benchmark-latest.json).

<!-- BENCHMARK_TABLES_START -->
#### Table 2A — Expressive $\mathcal{EL}^{++}$ Scaling Benchmark & Honest Engine vs. Bridge Decomposition
*(Synchronized verbatim from [`results/benchmark-latest.json`](./results/benchmark-latest.json); Apple M5 Pro, 18 cores (12 container vCPUs visible to ELK), 64 GB RAM, Docker Compose PostgreSQL 17.10 + `ontogate-api` OpenJDK 21.0.13.1 (`-Xmx1536m`), Python 3.14.7 (`rdflib 7.1.4`, `owlrl 7.1.4`, `pyshacl 0.30.1`); executed with `ONTOGATE_BENCHMARK_ISOLATE_TIERS=1` (`interTierStoreIsolation=isolated_compose_volumes_reset_per_tier`, `storeStateBeforeTier={projectCount:0, namedGraphCount:0}` per tier); Cold first $N=50$ validation `640.31 ms` at `12 s` container JVM uptime (`coldSeed` committed with `enforceGate=false`); Read/Validation $n = 10$ warm runs, Write/Release $R = 5$ warm runs, 3 read / 1 write & validation warm-up discarded; standalone same-JVM peer baseline (`Jena SHACL + ELK 0.6.0`) and external `pySHACL` both use separated `ontology.ttl` & `shapes.ttl` with symmetric $n = 10$ across all $N$ tiers—noting that `owlrl` additionally expands tautological OWL-RL axiomatic triples omitted by OntoGate's targeted positive Horn SHACL pre-closure; component medians reported independently across paired samples.)*

| Entities ($N$) | RDF / SHACL Triples | Commit Median [IQR] (ms) | All-Layer Preflight Median [IQR] (ms) | `state-at` Median [IQR] (ms) | Analytics Median [IQR] (ms) | Full Gate Median [IQR] (ms) | Pure ELK+SHACL / Bridge+Entailment / Wrapper (ms) | Alloc (Live Heap) MiB · Standalone JVM (SHACL+ELK / Parse+All ms) · `pySHACL` (In-Mem RDFS / OWL-RL / Parse+RDFS ms) | `timeline.ttl` / Release ZIP Median (ms · KiB) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 50 (15C / 38I) | 381 / 34 | 147.34 [120.43–161.55] | 26.41 [23.44–27.02] | 5.33 [4.72–6.18] | 5 [4.5–5.29] | 27.79 [25.55–28.12] | 10.24 (9.7+0.58) / 11.09 / +6.43 | 7.12 (150.18) MiB · JVM: 30.91 (3.48+26.73) / 33.57 · pySHACL: 24.62 / 178.82 (n=10) / 28.78 | 16.53 (214.1) / 51.7 (12.8) |
| 200 (60C / 148I) | 1448 / 66 | 300.6 [285.97–333.12] | 40.86 [39.39–42.55] | 6.21 [5.44–6.37] | 6.71 [6.11–7.01] | 44.99 [41.1–49.46] | 13.46 (11.97+1.48) / 23.78 / +6.48 | 26.45 (142.83) MiB · JVM: 45.44 (7.7+37.92) / 50.5 · pySHACL: 106.43 / 808.08 (n=10) / 129.19 | 30.46 (836.3) / 127.26 (39.8) |
| 500 (143C / 376I) | 3581 / 130 | 576.21 [543.5–819.4] | 96.09 [91.76–108.92] | 7.21 [6.99–7.45] | 9.88 [9.55–10.26] | 98.92 [93.38–106.27] | 23.82 (17.85+5) / 68.5 / +7.71 | 72.03 (137.06) MiB · JVM: 75.35 (16.77+59.56) / 79.63 · pySHACL: 297.26 / 2829.59 (n=10) / 329.23 | 72.59 (2112.3) / 223.28 (95.3) |
| 1000 (290C / 748I) | 7173 / 258 | 1237.87 [1112.13–1371.4] | 271.73 [255.32–285.04] | 12.77 [10.56–14.5] | 20.48 [19.09–21.85] | 231.63 [221.49–252.52] | 48.84 (31.74+17.53) / 173.19 / +10.41 | 165.87 (114.55) MiB · JVM: 125.69 (35.17+84.72) / 133.18 · pySHACL: 722.12 / 6543.23 (n=10) / 787.71 | 142.91 (4227.2) / 453.01 (188.2) |
| 2500 (718C / 1876I) | 17893 / 610 | 3247.71 [3095.2–3395.47] | 836.35 [791.36–877.7] | 17.29 [15.96–18.67] | 79.46 [71.7–90.71] | 820.6 [798.05–830.68] | 148.56 (82.99+65.85) / 652.06 / +19.62 | 509.44 (191.59) MiB · JVM: 344.62 (131.69+207.21) / 372.42 · pySHACL: 1890.32 / 18819.65 (n=10) / 2079.9 | 371.66 (10595.7) / 1340.55 (472.5) |
| 5000 (1440C / 3748I) | 35798 / 1218 | 17917.78 [17866.52–18195.65] | 2325.74 [2168.36–2560.4] | 32.08 [30.23–34.2] | 294.42 [270.02–328.63] | 2230.01 [2156.24–2250.64] | 349.38 (160.03+183.3) / 1827.64 / +36.88 | 1185.82 (250.4) MiB · JVM: 628.22 (314.54+329.77) / 659.44 · pySHACL: 4085.84 / 40729.03 (n=10) / 4499.28 | 756.57 (21189.9) / 3683.27 (949.9) |

#### Table 2B — Official Real-World W3C, OBO Foundry & OWL 2 DL Diagnostic Benchmark
*(Import $R = 5$ warm runs with `?enforceGate=false` so diagnostic corpora such as `pizza.owl` and the PROV-O disjoint-ABox clash fixture are ingested unaltered for four-state verification benchmarking; each corpus runs against a fresh isolated volume (`storeStateBeforeTier={projectCount:0, namedGraphCount:0}`); Validation & Analytics $n = 10$ warm runs; 1 warm-up discarded on write/import and validation gate runs, 3 warm-ups discarded on read/analytics endpoints.)*

| Ontology | Triples (SHACL) | Classes / Edges | Import Median [IQR] (ms) | Validation Median [IQR] (ms) | Pure ELK+SHACL / Bridge (ms) | Analytics Median [IQR] (ms) | OWL Reasoning Status | Unsatisfiable / Uncapped Profile Violations | Gate Status |
|---|---:|---:|---:|---:|---:|---:|:---:|---:|:---:|
| W3C PROV-O (Official) | 1146 | 31 / 92 | 73.57 [71.04–88.31] | 46.29 [42.56–58.99] | 10.93 (10.93+0) / 27.59 | 8.46 [7.92–8.88] | `COHERENT_INCOMPLETE` | 0 / 36 | PASSED |
| W3C/OGC SOSA (Official) | 345 | 16 / 25 | 49.28 [47.06–53.93] | 21.48 [19.12–24.57] | 4.59 (4.59+0) / 10.92 | 6.09 [6.02–6.47] | `COHERENT_INCOMPLETE` | 0 / 10 | PASSED |
| W3C/OGC SSN (Official) | 520 | 11 / 3 | 60.64 [57.6–66.02] | 41.99 [30.81–47.86] | 7.32 (7.32+0) / 24.91 | 5.03 [4.95–5.21] | `COHERENT_INCOMPLETE` | 0 / 202 | PASSED |
| Manchester Pizza OWL 2 DL (Official) | 1944 | 99 / 267 | 84.12 [71.6–84.91] | 63.5 [61.55–76.74] | 12.16 (12.16+0) / 43.95 | 10.44 [9.66–12.09] | `INCOHERENT` | 2 / 65 | FAILED |
| OBO Symptom Ontology (Official OWL 2 EL) | 8763 | 1020 / 898 | 200.2 [197.32–235.18] | 143.31 [121–184.03] | 33.14 (33.14+0) / 97.86 | 23.67 [20.84–30.25] | `COHERENT_COMPLETE` | 0 / 0 | PASSED |
| OBO Relation Ontology (Official Medium-Scale) | 11705 | 58 / 124 | 230.41 [224.12–240.35] | 208.87 [180.94–220.15] | 25.62 (25.62+0) / 166.39 | 29.05 [26.59–33.61] | `COHERENT_INCOMPLETE` | 0 / 512 | PASSED |
| W3C PROV-O + SHACL & Disjoint ABox Clash (Diagnostic) | 1156 (7 sh) | 31 / 92 | 53.36 [49.98–54.69] | 27.62 [25.8–29.71] | 0.28 (0+0.28) / 21.11 | 6.39 [6.04–6.86] | `INCONSISTENT` | 0 / 36 | FAILED |

*(Diagnostic fidelity note: All four `owlReasoningStatus` values are exercised empirically in Table 2B: unmodified OBO Symptom Ontology (`symp.owl`, 8,763 triples, 1,020 classes, CC0 1.0) achieves full `COHERENT_COMPLETE` certification with 0 profile violations; W3C PROV-O, SOSA, SSN, and the medium-scale OBO Relation Ontology (`ro.owl`, 11,705 triples, CC0 1.0—with `owl:AnnotationProperty` `rdfs:range` exempted per W3C OWL 2 Direct Semantics §2 so ELK 0.6.0 classifies the full hierarchy in `25.62 ms`) pass consistency/coherency while honestly reporting `COHERENT_INCOMPLETE` with uncapped profile-violation counts; Manchester Pizza fails the gate with `INCOHERENT` by catching its 2 intentional unsatisfiable tutorial classes (`IceCream`, `CheeseyVegetableTopping`); and the companion PROV-O + SHACL + disjoint-ABox diagnostic fixture exercises non-zero Jena SHACL validation (`0.28 ms`) alongside pre-ELK Direct-Semantics `INCONSISTENT` detection (`0 ms` ELK short-circuit).)*
<!-- BENCHMARK_TABLES_END -->

#### Table 2C — Official W3C SHACL Core Test Suite (98 Approved Third-Party Tests)
*(Offline snapshot of [`w3c/data-shapes`](https://github.com/w3c/data-shapes/tree/1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439/data-shapes-test-suite/tests/core) pinned at commit `1dcbcbdf` under `examples/benchmarks/w3c-shacl-core/`, reproduced via `npm run evaluate:shacl-w3c` → [`results/w3c-shacl-core-latest.json`](./results/w3c-shacl-core-latest.json) and independently cross-checked via `python scripts/verify-w3c-shacl-parity.py`.)*

| Validation Configuration | `sh:conforms` Pass | `sh:conforms` + Violation Count | Exact RDF Report Isomorphism | Transparent Attribution of Divergences |
|---|---:|---:|---:|---|
| **OntoGate Layer-4 SHACL Core (No Pre-Closure)** | **98 / 98 (100.0%)** | **98 / 98 (100.0%)** | **96 / 98 (98.0%)** | Only 2 upstream Apache Jena 6.1 report-serialization quirks (`path/path-sequence-002` binary `P_Seq` list nesting; `property/uniqueLang-001` extra `sh:value`) |
| **OntoGate Full Layer-4 (OWL 2 EL / OWL-RL Pre-Closure)** | **97 / 98 (99.0%)** | **94 / 98 (95.9%)** | **92 / 98 (93.9%)** | Exact 4 additional divergences are the 4 `sh:closed true` tests (`closed-001`, `closed-002`, `personexample`, `shacl-shacl`) where OWL 2 RL `eq-ref` (`r owl:sameAs r`) triggers closed-shape violations (`4`, `3`, `7`, `12` results) |
| External `pySHACL 0.30.1` (`inference="none"`) | 97 / 98 (99.0%) | 97 / 98 (99.0%) | — | Fails `property/uniqueLang-002` (`"1"^^xsd:boolean` vs. lexical `"true"^^xsd:boolean`) |
| External `pySHACL 0.30.1` (`inference="owlrl"`) | 96 / 98 (98.0%) | 93 / 98 (94.9%) | — | Matches OntoGate Full Layer-4 on **97 / 98** tests down to exact violation counts (`4`, `3`, `7`, `12` on the same 4 `sh:closed` tests), differing only on `property/uniqueLang-002` where OntoGate matches W3C |

> **Benchmark Methodology Disclosure**:
> - **Request-Thread Allocation Scope**: `allocatedMiB` captures the monotonic per-request delta from `ThreadMXBean.getThreadAllocatedBytes()` on the HTTP request thread and **excludes allocations performed on parallel ELK worker threads**; process-wide live heap occupancy (`MemoryMXBean.getHeapMemoryUsage().getUsed()`) is reported alongside it.
> - **Same-JVM Peer Baseline, Inter-Tier Store Isolation & CPython Concurrency Context**: OntoGate executes inside a multi-threaded JVM (**ELK 0.6.0** parallel worker pool + **Apache Jena SHACL**), whereas the external Python baseline (**RDFLib** / **OWL-RL** / **pySHACL**) executes single-threaded in CPython. To eliminate runtime asymmetry and inter-tier state accumulation, Table 2A runs each tier and corpus on an isolated fresh Docker Compose volume (`ONTOGATE_BENCHMARK_ISOLATE_TIERS=1`, `storeStateBeforeTier={projectCount:0, namedGraphCount:0}`) and reports BOTH a **same-JVM standalone peer baseline** (`StandaloneJvmKrBaselineCli`: zero-HTTP/zero-Spring/zero-PG17/zero-TDB2 Apache Jena materialized RDFS + `ShaclValidator` + OWL-API `ELK 0.6.0`, `628.22 ms` median at $N=5{,}000$) AND symmetric $n = 10$ CPython `pySHACL` `RDFS`/`OWL-RL` baselines alongside OntoGate's decomposed pure-engine, bridge/entailment, and wrapper latencies (`2,230.01 ms` full gate at $N=5{,}000$, honestly exposing that per-call Jena→OWL-API serialization and monotonic fixpoint entailment dominate end-to-end validation latency and are prime targets for future incremental caching).

### 4. Run the Deterministic Governance Conformance, False-Positive Control & W3C Corpus Mutation Matrix
```bash
# Default Docker Compose stack (ontogate-api connects to sibling postgres:5432; set ONTOGATE_EVAL_DB_URL=jdbc:postgresql://127.0.0.1:25432/ontogate if running ontogate-api natively on host, and ONTOGATE_PYTHON_BIN / ONTOGATE_REQUIRE_PYTHON_ROUNDTRIP=1 to enforce Python RDFLib round-trip):
npm run evaluate:gate
```
Executes a **27-scenario deterministic functional conformance matrix** end-to-end against PostgreSQL 17 + `ontogate-api` (with **default-on `enforceGate=true`**—zero caller opt-in parameters) + Studio Web proxy + a live spawned `@ontogate-workbench/mcp-server` Stdio JSON-RPC 2.0 process + independent parameterized Python `RDFLib` / `pySHACL` SPARQL 1.1 round-trip verification: **19 adversarial threat conformance scenarios** (`T1`–`T16` covering TBox incoherency, SHACL cardinality, bi-temporal overlaps, unreviewed AI proposals, `timeline.ttl` tampering, MCP write/SQL/quota refusal, intra-batch clashes, atemporal clashes, `importRdfModule` clashes, nested SPARQL `SERVICE`/`FROM` SSRF, AI subset cherry-picking, document batch incoherency, window-scoped `removeAxiom` functional-gate bypass, `STANDARD` two-person self-approval bypass, cross-origin CSRF / `Sec-Fetch-Site: cross-site` write rejection across API & Studio Web proxy, and `T16` OWL 2 EL ABox disjoint-class `INCONSISTENT` clash + `M1`, `M2`, `M4a` W3C PROV-O & SOSA corpus mutations) and **8 benign false-positive controls** (`C1`–`C6` + `M3`, `M4b`) — achieving **19/19 adversarial boundaries blocked**, **0/8 benign false positives**, and **0 dirty triples committed** (reported as exact deterministic pass/block counts):

#### Table 3 — Deterministic Governance Conformance, False-Positive Control & W3C Corpus Mutation Matrix

| ID | Type | Evaluation Scenario | Enforcing Gate Layer | Expected | Actual | Dirty Triples | Verified Evidence |
|:---:|:---:|---|---|:---:|:---:|---:|---|
| **T1** | ADVERSARIAL | Unsatisfiable OWL 2 EL class (0 individuals) | ELK Coherency + Strict Gate | BLOCK | **BLOCKED** | 0 | `owlReasoningStatus=INCOHERENT, OWL_INCOHERENT, HTTP 422` |
| **T2** | ADVERSARIAL | SHACL `minCount` cardinality violation | Jena SHACL + Op Attribution + Strict Gate | BLOCK | **BLOCKED** | 0 | `introducedCount=1, HTTP 422` |
| **T3** | ADVERSARIAL | FunctionalProperty bi-temporal window overlap | Bi-Temporal Engine + AI Preflight + Strict Gate | BLOCK | **BLOCKED** | 0 | `TEMPORAL ERROR, TEMPORAL_CONFLICT, HTTP 422` |
| **T4** | ADVERSARIAL | Unreviewed AI proposal direct-apply bypass | Non-Writing Proposal State Machine | BLOCK | **BLOCKED** | 0 | `HTTP 422 ("accepted or rejected before apply")` |
| **T5** | ADVERSARIAL | 1-byte tampering of `timeline.ttl` + SPARQL 1.1 round-trip | SHA-256 Verifier + Python `RDFLib` SPARQL | BLOCK | **BLOCKED** | 0 | `Digest mismatch: timeline.ttl; RDFLib SPARQL state-at exact match (3 facts)` |
| **T6** | ADVERSARIAL | Live MCP Stdio positive read + masking + quota + SQL/write refusal | `@ontogate-workbench/mcp-server` + Governed Query Template Gate | BLOCK | **BLOCKED** | 0 | `tools=1, writeTools=0, readRows=1, masked=[id,name], quotaBlocked=true, sqlMut=422` |
| **T7** | ADVERSARIAL | Intra-ChangeSet overlapping Functional DatatypeProperty & ObjectProperty windows | Pairwise Bi-Temporal Gate + Strict Gate | BLOCK | **BLOCKED** | 0 | `intraTemporalErrors=2 (DataProp+ObjProp), HTTP 422` |
| **T8** | ADVERSARIAL | Atemporal Functional ObjectProperty conflict across commits | Window-Aware Functional ObjectProperty Gate + Strict Gate | BLOCK | **BLOCKED** | 0 | `VALUE ERROR (REMOVE_PRIOR_VALUE), HTTP 422` |
| **T9** | ADVERSARIAL | `importRdfModule` FunctionalProperty conflict bypass attempt | Module Functional Conflict Gate + Strict Gate | BLOCK | **BLOCKED** | 0 | `importRdfModule VALUE ERROR, HTTP 422` |
| **T10** | ADVERSARIAL | SPARQL subquery & `FILTER EXISTS` federated `SERVICE`/`FROM` SSRF bypass | Recursive SPARQL AST Guard + `ARQ.httpServiceAllowed=false` | BLOCK | **BLOCKED** | 0 | `subquery SERVICE=422, FILTER EXISTS SERVICE=422, top-level FROM=422` |
| **T11** | ADVERSARIAL | AI proposal subset cherry-picking conflict & new SHACL violation `/apply` bypass | AI Proposal Accepted-Subset Preflight + SHACL Apply Gate | BLOCK | **BLOCKED** | 0 | `subsetConflictApply=422, newShaclApply=422, revision unchanged` |
| **T12** | ADVERSARIAL | Document extraction batch INCOHERENT OWL `/apply` bypass (with English `@en` extraction) | Document Candidate ELK + SHACL + Conflict Gate | BLOCK | **BLOCKED** | 0 | `enExtract=[DEF,SUBCLASS,SHACL]@en, docPreflight.valid=false, docApply=422` |
| **T13** | ADVERSARIAL | Window-scoped `removeAxiom(2099)` paired with overlapping `FunctionalProperty` `addAxiom(2026)` | Window-Aware Retraction & Bi-Temporal Functional Gate | BLOCK | **BLOCKED** | 0 | `mismatchedWindowRetract=422, revision unchanged` |
| **T14** | ADVERSARIAL | `STANDARD` governance tier submitter self-approval bypass attempt | Two-Person Separation-of-Duties Review Gate | BLOCK | **BLOCKED** | 0 | `selfApproveStatus=422` |
| **T15** | ADVERSARIAL | Cross-origin state-changing CSRF / `Sec-Fetch-Site: cross-site` write bypass | `SessionSameOriginWriteFilter` + Studio Proxy `sameOriginWrite` | BLOCK | **BLOCKED** | 0 | `apiCrossOrigin=403, proxyCrossOrigin=403` |
| **T16** | ADVERSARIAL | OWL 2 EL ABox individual asserted in pairwise disjoint classes (`INCONSISTENT`) | Direct-Semantics & ELK 0.6.0 ABox Consistency Gate (INCONSISTENT) | BLOCK | **BLOCKED** | 0 | `owlConsistent=false, owlReasoningStatus=INCONSISTENT, commit=422` |
| **C1** | CONTROL | Valid OWL 2 EL + SHACL-conforming ChangeSet | Unified Preflight + Strict Gate | ALLOW | **ALLOWED** | 0 | `applicable=true, shaclConforms=true, HTTP 201` |
| **C2** | CONTROL | Non-overlapping consecutive Functional ObjectProperty & DatatypeProperty windows | Window-Aware Conflict + Bi-Temporal Gate | ALLOW | **ALLOWED** | 0 | `ObjProp+DataProp disjoint windows: conflicts=0, HTTP 201` |
| **C3** | CONTROL | RDF 1.1 value-space equality (`"1"` vs `"01"^^xsd:integer`; `"3"` blocked) | Jena `Node.sameValueAs` Bi-Temporal Gate | ALLOW | **ALLOWED** | 0 | `sameValue('01') conflicts=0; diffValue('3') TEMPORAL ERROR & HTTP 422` |
| **C4** | CONTROL | Recurring Q1+Q4 occurrence identity & `supersededBy` retraction lineage | Bi-Temporal Occurrence Engine + PROV-O Export | ALLOW | **ALLOWED** | 0 | `Q1=ACTIVE, gap=0, Q4=ACTIVE, prov:invalidatedAtTime+ontogate:supersededBy` |
| **C5** | CONTROL | Atomic bounded `FunctionalProperty` correction (`remove+add`) under SHACL `sh:maxCount 1` | Retraction-Aware Bi-Temporal + SHACL Strict Gate | ALLOW | **ALLOWED** | 0 | `conflicts=0, shaclConforms=true, HTTP 201, ontogate:supersededBy` |
| **C6** | CONTROL | `STANDARD` governance tier independent `REVIEWER` approval | Two-Person Separation-of-Duties Review Gate | ALLOW | **ALLOWED** | 0 | `independentReviewerApprove=200 (status=approved)` |
| **M1** | ADVERSARIAL | W3C PROV-O mutation: subclass of disjoint `prov:Entity` & `prov:Activity` | ELK Coherency + Strict Gate (W3C PROV-O) | BLOCK | **BLOCKED** | 0 | `owlCoherent=false on real W3C PROV-O, HTTP 422` |
| **M2** | ADVERSARIAL | W3C PROV-O mutation: `prov:Activity` missing `prov:startedAtTime` | Jena SHACL + Strict Gate (W3C PROV-O) | BLOCK | **BLOCKED** | 0 | `shaclConforms=false on real W3C PROV-O, HTTP 422` |
| **M3** | CONTROL | W3C PROV-O benign extension: valid subclass + conforming Activity | ELK + SHACL Strict Gate (W3C PROV-O) | ALLOW | **ALLOWED** | 0 | `applicable=true on real W3C PROV-O, HTTP 201` |
| **M4a** | ADVERSARIAL | W3C/OGC SOSA mutation: `sosa:Observation` missing `sosa:resultTime` | Jena SHACL + Strict Gate (W3C/OGC SOSA) | BLOCK | **BLOCKED** | 0 | `shaclConforms=false on real W3C/OGC SOSA, HTTP 422` |
| **M4b** | CONTROL | W3C/OGC SOSA benign extension: conforming `sosa:Observation` | Jena SHACL + Strict Gate (W3C/OGC SOSA) | ALLOW | **ALLOWED** | 0 | `applicable=true on real W3C/OGC SOSA, HTTP 201` |

*(For authenticated multi-user security guarantees under `SESSION` / `OIDC` identity mode, PostgreSQL concurrency row-locking, and cross-engine formal semantics—including forged `X-Actor-Id` rejection (`HTTP 401`), CSRF protection (`HTTP 403`), and self-approval blocking (`HTTP 422`)—see `SessionGovernanceThreatModelIntegrationTest`, `SecurityAndLifecycleHardeningIntegrationTest`, `FormalSemanticsAndSecuritySuiteTest`, `GovernanceSoundnessIntegrationTest`, `OntoGateConcurrencyAndBaselineSchemaPostgresTest`, and [SECURITY.md](./SECURITY.md). Architectural scope boundaries and threats to validity are detailed in [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md#7-limitations--threats-to-validity).)*

### 5. Run Automated Verification, Browser E2E & Portability Suites
```bash
# Validate reference Ontology Packages & Semantic ChangeSets
npm run validate:examples

# Run contract, schema, and package integrity unit tests
npm run test:contracts

# Run Model Context Protocol (MCP) server test suite
npm run test:mcp

# Build and run Studio Web unit/SSR tests + production bundle budgets
npm run test:web

# Run live 6-stage UI↔API form contract suite against running stack
npm run test:ui-contracts

# Run real headless Chrome CDP E2E across all 11 routes + 4 lazy /ontology sub-panels + RDF_XML/JSON_LD exports + 5-viewport reflow + zero dangling aria-controls
npm run test:e2e

# Run official 98-test W3C SHACL Core conformance suite & Python pySHACL cross-engine parity check
npm run evaluate:shacl-w3c
python scripts/verify-w3c-shacl-parity.py

# Run Java 21 backend integration, threat-model & OpenAPI contract coverage tests (H2 + live PostgreSQL 17 concurrency)
npm run test:api
npm run test:api:postgres

# Independent Python RDFLib / OWL-RL / pySHACL portability & bi-temporal SPARQL 1.1 check
docker run --rm -v "$PWD:/workspace" -w /workspace python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016 sh -c \
  'pip install --quiet -r scripts/portability-requirements.txt && python scripts/verify-portability.py examples/industry-chain/ontology-package contracts/ontology-package.schema.json --as-of 2026-07-24T08:00:00Z --valid-at 2026-06-01T00:00:00Z'
```

---

## MCP Agent Integration

Publish a read-only query template in Stage 06 (`/runtime`), then attach any MCP (Revision 2025-11-25) client (e.g., Claude Desktop or Cursor) to `@ontogate-workbench/mcp-server`:

```json
{
  "mcpServers": {
    "ontogate": {
      "command": "node",
      "args": ["/absolute/path/to/ontogate/services/mcp-server/src/stdio.mjs"],
      "env": {
        "PLATFORM_API_URL": "http://127.0.0.1:8080/api/v1/",
        "MCP_SOLUTION_ID": "<your-solution-id>",
        "MCP_ACTOR_ID": "urn:user:local-owner",
        "MCP_ACTOR_NAME": "Local Maintainer"
      }
    }
  }
}
```

The MCP server dynamically discovers published tools from `/api/v1/solutions/{solutionId}/tool-catalog`, re-verifies publication status before invocation, enforces role/masking/quota policies, and blocks arbitrary graph mutations.

---

## Core REST API Surface & OpenAPI 3.1 Contract

OntoGate's REST API is specified in [`contracts/platform-api.openapi.yaml`](./contracts/platform-api.openapi.yaml) (**178 paths / 226 operations across 18 `@RestController`s**), with **100% controller route coverage and 100% non-`204` `2xx` JSON and RFC 7807 `4xx` `application/problem+json` response schema coverage** enforced automatically by `OpenApiControllerCoverageIntegrationTest` and `GovernanceSoundnessIntegrationTest`. Representative endpoints:

- `POST /api/v1/solutions` — Atomically provision a governed workspace (`Solution` + linked OWL `Project`)
- `POST /api/v1/projects/{id}/changesets/preflight` & `POST /api/v1/projects/{id}/changesets` (`enforceGate=true` by default) — Unified all-layer dry-run gate (conflicts + ELK coherency + fixpoint SHACL) and atomic OWL/ABox revision commit
- `GET /api/v1/projects/{id}/abox/facts`, `GET /api/v1/projects/{id}/abox/state-at`, & `GET /api/v1/projects/{id}/abox/timeline/export` — Bi-temporal fact timeline, historical `state-at` reconstruction, and portable W3C `timeline.ttl` Turtle export (`https://w3id.org/ontogate-workbench/ns/bitemporal#`)
- `GET /api/v1/projects/{id}/graph-analytics` — Deterministic TBox centrality, communities, and degree-prioritized 2-hop Smoothed Adamic-Adar link suggestions
- `POST /api/v1/projects/{id}/documents` & `GET /api/v1/document-extraction-batches/{batchId}/provenance` — Document evidence pipeline & PROV-O Turtle export
- `POST /api/v1/projects/{id}/validation-runs` — Layered RDF + ELK OWL 2 EL + Jena SHACL verification
- `POST /api/v1/projects/{id}/reviews`, `POST /api/v1/projects/{id}/releases`, `GET /api/v1/releases/{releaseId}/package` — Governed review and immutable SHA-256 ZIP package download
- `GET /api/v1/solutions/{id}/tool-catalog` — Published read-only MCP tool descriptors

---

## Citation

If you use OntoGate in academic research, please cite it via [CITATION.cff](./CITATION.cff) or Zenodo DOI [`10.5281/zenodo.25748896`](https://doi.org/10.5281/zenodo.25748896) (concept DOI [`10.5281/zenodo.25711315`](https://doi.org/10.5281/zenodo.25711315)).

## Contributing & Security

- Contribution guidelines and architectural invariants: [CONTRIBUTING.md](./CONTRIBUTING.md)
- Release history: [CHANGELOG.md](./CHANGELOG.md)
- Security architecture, threat model (`LOCAL` vs. `SESSION`/`OIDC` + `STANDARD`), and vulnerability reporting: [SECURITY.md](./SECURITY.md)

## License

Licensed under the [Apache License 2.0](./LICENSE). Third-party dependency attributions are listed in [THIRD_PARTY_LICENSES.md](./THIRD_PARTY_LICENSES.md).
