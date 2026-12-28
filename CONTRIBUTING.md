# Contributing to OntoGate

Thank you for your interest in contributing to **OntoGate**! This guide describes how to set up a local development environment, verify changes against all automated gates, and submit pull requests.

## Prerequisites

- **Java 21** and **Maven 3.9+** (or Docker with `maven:3.9.11-eclipse-temurin-21`)
- **Node.js 22+** and **npm 10+**
- **Docker** and **Docker Compose** (for PostgreSQL 17 and full-stack verification)

## Repository Layout

- `services/ontogate-api/` — Java 21 + Spring Boot + Apache Jena + OWL API + ELK + Flyway backend
- `services/mcp-server/` — Node.js Model Context Protocol (Stdio & Streamable HTTP) read-only server
- `studio-web/` — React 19 + Next/Vinext 6-stage ontology engineering workbench UI
- `contracts/` — OpenAPI 3.1 contract (`platform-api.openapi.yaml`) and JSON Schemas
- `vocab/` — Persistent FAIR RDF vocabularies (`ontogate-bitemporal.{ttl,rdf,jsonld}` and `ontogate-provenance.{ttl,rdf,jsonld}`)
- `examples/` — Cross-domain Ontology Packages, SHACL shapes, and interoperability fixtures
- `results/` — Persisted raw evaluation and benchmark JSON artifacts (`benchmark-latest.json`)
- `scripts/` — Validation, reproducibility (`reproduce-paper-examples.mjs`), and benchmark scripts

## Architectural Invariants

All contributions must preserve OntoGate's core governance guarantees:

1. **No Direct AI Graph Mutation**: LLM and document extraction workflows must stage non-writing proposals with provenance before human review and atomic ChangeSet commit.
2. **Strict OpenAPI Contract Alignment**: Every REST endpoint in `io.ontogate.ontology.api`, `ABoxTimelineController`, and `GraphAnalyticsController` must remain documented 1-to-1 in `contracts/platform-api.openapi.yaml` (enforced by `OpenApiControllerCoverageIntegrationTest`).
3. **Read-Only Agent Runtime**: MCP tools exposed by `services/mcp-server` must strictly remain read-only, immutable-revision bound, and role/quota enforced.
4. **Zero Hardcoded Domain Fixtures**: Production UI and backend code must remain domain-agnostic; domain examples belong exclusively under `examples/` and test suites.
5. **Apache-2.0 License Compatibility**: Do not introduce GPL/AGPL dependencies into Maven (`pom.xml`) or npm (`package.json`) manifests.

## Running Verification Suites

```bash
# 1. Validate reference ontology packages and semantic change sets
npm run validate:examples

# 2. Run schema and contract tests
npm run test:contracts

# 3. Run MCP server unit & protocol tests
npm run test:mcp

# 4. Typecheck, build, and test the Studio Web UI
npm --prefix studio-web run typecheck
npm --prefix studio-web test

# 5. Run Java backend tests
npm run test:api
```

## Submitting Pull Requests

1. Fork the repository and create a descriptive feature branch from `main`.
2. Ensure all five verification suites above pass with zero errors.
3. Keep pull requests focused, include unit or integration tests for new behavior, and update `CHANGELOG.md` when adding user-facing features.
4. By contributing, you agree that your contributions will be licensed under the [Apache License 2.0](./LICENSE).
