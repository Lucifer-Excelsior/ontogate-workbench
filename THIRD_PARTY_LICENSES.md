# Third-Party Licenses

OntoGate is distributed under the **Apache License 2.0**. No GPL-only or AGPL runtime dependencies are bundled. All direct and notable transitive runtime, build, and benchmark dependencies are disclosed below:

| Component | Purpose | License |
| :--- | :--- | :--- |
| Spring Boot (`3.5.x`) & Spring Framework | Backend REST API, security, and dependency injection | Apache-2.0 |
| Apache Jena (`6.1.0`: ARQ, SHACL, TDB2) | RDF 1.1 graph store, SPARQL 1.1, SHACL Core validation | Apache-2.0 |
| OWL API (`5.5.1`) | OWL 2 axiom parsing and profile checking | Dual-licensed Apache-2.0 / LGPL-3.0 (used under **Apache-2.0**) |
| ELK Reasoner (`0.6.0`) | OWL 2 EL classification, consistency & coherency checking | Apache-2.0 |
| PostgreSQL JDBC Driver (`42.7.x`) | Relational metadata, audit, and bi-temporal storage | BSD-2-Clause |
| Flyway | Relational schema migrations | Apache-2.0 |
| Apache PDFBox (`3.0.x`) / Apache POI (`5.5.x`) / jsoup (`1.22.x`) | Document evidence parsing (PDF, DOCX, HTML) | Apache-2.0 / MIT |
| Apache Commons Lang3, Commons IO, Commons Compress & Codec / Apache Thrift / Jackson | Utility, RDF binary/JSON serialization & archive handling | Apache-2.0 |
| Spring Security Crypto (`spring-security-crypto`) & OAuth2 JOSE (`spring-security-oauth2-jose`) | Password hashing (BCrypt) & OIDC JWT verification | Apache-2.0 |
| Micrometer (`micrometer-registry-prometheus`) & Spring Boot Actuator | Readiness/liveness probes & Prometheus JVM metrics | Apache-2.0 |
| Nimbus JOSE + JWT (`com.nimbusds:nimbus-jose-jwt`) | OIDC / JWT signature & claim verification | Apache-2.0 |
| Logback (`logback-parent 1.5.x`) / Eclipse Jakarta APIs & Eclipse RDF4J transitive libs | JVM logging, Jakarta Servlet/Annotation APIs & RDF utilities (runtime) | Jakarta APIs: dual-licensed **EPL-2.0 OR GPL-2.0-with-Classpath-Exception** (used under **EPL-2.0**); Logback (`logback-parent 1.5.x`): dual-licensed **EPL-2.0 / LGPL-2.1** (used under **EPL-2.0**); Eclipse RDF4J: EDL-1.0 (BSD-3-Clause) |
| `fontconfig` & `ttf-dejavu` (`services/ontogate-api/Dockerfile` Alpine runtime) | Container font configuration & DejaVu glyphs for headless PDF/document parsing | MIT-Modern-Variant (`fontconfig`) & Bitstream Vera / DejaVu Fonts License (`ttf-dejavu`) |
| React (`19.3.x`) / Vinext (`1.4.x`) / Vite (`8.4.x`) | Web workbench UI runtime & bundling | MIT / ISC |
| Geist Sans & Geist Mono Webfonts (`studio-web/public/fonts/*.woff2`, `OFL-1.1.txt`) | Self-hosted bundled Latin UI & monospace typography | SIL Open Font License 1.1 (`OFL-1.1`, Vercel, Inc.) |
| Cloudflare Wrangler / Miniflare / Workerd | Studio Web Worker build & edge-proxy dev toolchain | Apache-2.0 / MIT |
| `@vercel/og` (`1.0.x`), `satori` (`0.33.x`), `@resvg/resvg-wasm` (`2.4.x`), `lightningcss` (`1.33.x`) | Runtime transitive dependencies of Vinext/Vite retained inside the `studio-web` runtime image | **MPL-2.0** (upstream source available at `https://github.com/vercel/next.js`, `https://github.com/vercel/satori`, `https://github.com/yisibl/resvg-js`, `https://github.com/parcel-bundler/lightningcss` per MPL-2.0 §3.2(a)) |
| `caniuse-lite` (`1.0.x`) | Runtime transitive browser-compatibility metadata | **CC-BY-4.0** |
| `next` (`16.5.x`) & `sharp` (`0.35.x`) (retained in `studio-web`'s runtime `node_modules` after `npm prune --omit=dev`); optional prebuilt native `@img/sharp-libvips-*` (`dev: true, optional: true`, omitted from the production `studio-web` container image) | Transitive framework / image-optimization packages of Vinext (`/_vinext/image` returns HTTP `501` in the Node container runtime) | `next`: **MIT** (including vendored `@vercel/og` under **MPL-2.0**); `sharp`: **Apache-2.0**; optional prebuilt native `libvips` (`@img/sharp-libvips-*`): **LGPL-3.0-or-later** (`dev: true, optional: true`, omitted from the production `studio-web` container image) |
| TypeScript / ESLint (`devDependencies` — build-time / lint-time only, pruned from `studio-web` runtime) | Static verification (TypeScript / ESLint) | ESLint: **MIT**; TypeScript: **Apache-2.0** |
| `axe-core` (`4.11.x`, transitive `devDependency` of `eslint-plugin-jsx-a11y` via `eslint-config-next` — lint/audit scope only, pruned from `studio-web` runtime) | Static JSX accessibility linting (`eslint-plugin-jsx-a11y`) and automated WCAG 2.1 AA verification in headless Chrome E2E tests | **MPL-2.0** (upstream source available at `https://github.com/dequelabs/axe-core`) |
| `@modelcontextprotocol/sdk` (`1.32.x`) | Read-only MCP server protocol | MIT |
| H2 Database (test scope only) | In-memory integration test database | MPL-2.0 / EPL-1.0 |
| Python portability verification toolchain (`rdflib`, `owlrl`, `pyshacl`, `jsonschema`, `PyYAML`) | External CI/reproducibility verification only (not bundled) | BSD-3-Clause / W3C / Apache-2.0 / MIT |
| W3C PROV-O / W3C-OGC SOSA & SSN (`examples/benchmarks/`) | Offline standard benchmark ontologies | W3C Software and Document License (embedded 2015 URI `https://www.w3.org/Consortium/Legal/2015/copyright-software-and-document`, current 2023 URI `https://www.w3.org/copyright/software-license-2023/`) & OGC Software License (`https://www.ogc.org/ogc/Software`) |
| Manchester University Pizza Ontology (`examples/benchmarks/pizza.owl`) | Offline OWL 2 DL benchmark ontology | CC BY 3.0 (`https://creativecommons.org/licenses/by/3.0/`) — University of Manchester |
| OBO Foundry Symptom Ontology (`examples/benchmarks/symp.owl`) & Relation Ontology (`examples/benchmarks/ro.owl`) | Offline OWL 2 EL (`COHERENT_COMPLETE`) & medium-scale biomedical benchmark ontologies | CC0 1.0 Universal Public Domain Dedication (`https://creativecommons.org/publicdomain/zero/1.0/`) — OBO Foundry Contributors |
| Official W3C SHACL Core Test Suite (`examples/benchmarks/w3c-shacl-core/`, commit `1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439`) | Offline 98-test third-party W3C SHACL Core conformance suite | W3C Software and Document License (`https://www.w3.org/Consortium/Legal/copyright-software`; verbatim `LICENSE.md` bundled alongside suite) — © W3C |
